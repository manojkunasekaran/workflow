import unittest
import json
from pathlib import Path, PurePosixPath
import subprocess
import sys
from tempfile import TemporaryDirectory

from codeql_summary import summarize, render, release_blockers


class SummaryTest(unittest.TestCase):
    root = PurePosixPath("/home/runner/work/workflow/workflow")

    def payload(self, results, rules=(), extensions=()):
        return {"version": "2.1.0", "runs": [{
            "tool": {"driver": {"rules": list(rules)}, "extensions": list(extensions)},
            "results": list(results),
        }]}

    def finding(self, rule, uri, base=None, **extra):
        artifact = {"uri": uri}
        if base is not None:
            artifact["uriBaseId"] = base
        return {"ruleId": rule, "level": "warning",
                "locations": [{"physicalLocation": {"artifactLocation": artifact}}],
                "message": {"text": "SECRET_PAYLOAD"}, **extra}

    def test_real_records_count_unknown_severity_and_suppression(self):
        rules = [{"id": "java/test", "properties": {"security-severity": "9.1"}},
                 {"id": "java/no-severity"}]
        extensions = [{"rules": [{"id": "js/test", "properties": {"security-severity": "7.0"}}]}]
        results = [self.finding("java/test", "backend/A.java", "%SRCROOT%"),
                   self.finding("java/test", "backend/A.java", "%SRCROOT%",
                                suppressions=[{"justification": "SECRET_SUPPRESSION"}]),
                   self.finding("js/test", "frontend/src/a.ts"),
                   self.finding("java/no-severity", "backend/B.java")]
        summary = summarize(self.payload(results, rules, extensions), self.root)
        total, suppressed, counts, rows = summary
        self.assertEqual((total, suppressed), (4, 1))
        self.assertEqual((counts["critical"], counts["high"], counts["unknown"]), (2, 1, 1))
        self.assertEqual(rows[("critical", "java/test", "warning", "backend/A.java")], 2)
        output = "\n".join(render(summary))
        self.assertNotIn("SECRET_PAYLOAD", output)
        self.assertNotIn("SECRET_SUPPRESSION", output)

    def test_untrusted_location_and_rule_are_not_logged(self):
        invalid = ["file:///etc/private/token", "../../../secret",
                   "https://server.example/raw", "backend/%0a%3a%3aerror%3a%3asecret",
                   "backend/%2e%2e/private"]
        results = [self.finding("java/test", value) for value in invalid]
        results += [self.finding("java/test", "backend/C.java", "OTHERROOT"),
                    self.finding("evil\n::error::", "file:///home/runner/work/workflow/workflow/backend/D.java")]
        summary = summarize(self.payload(results), self.root)
        rows = summary[3]
        self.assertEqual(rows[("unknown", "java/test", "warning", "(no-repo-location)")], 6)
        self.assertEqual(rows[("unknown", "(unknown-rule)", "warning", "backend/D.java")], 1)
        output = "\n".join(render(summary))
        self.assertNotIn("/etc/private", output)
        self.assertNotIn("::error::", output)

    def test_bands_boundaries_and_ambiguous_rules(self):
        specs = [("a", 0), ("b", 0.1), ("c", 4), ("d", 7), ("e", 9),
                 ("f", "NaN"), ("g", 10.1), ("h", True)]
        rules = [{"id": rule, "properties": {"security-severity": val}} for rule, val in specs]
        extensions = [{"rules": [{"id": "e", "properties": {"security-severity": 1}}]}]
        results = [self.finding(rule, "a.java") for rule, _ in specs]
        counts = summarize(self.payload(results, rules, extensions), self.root)[2]
        self.assertEqual([counts[b] for b in ("none", "low", "medium", "high", "critical", "unknown")],
                         [1, 1, 1, 1, 0, 4])

    def test_zero_results_and_invalid_empty_runs(self):
        summary = summarize(self.payload([]), self.root)
        self.assertEqual(summary[0], 0)
        with self.assertRaises(ValueError):
            summarize({"version": "2.1.0", "runs": []}, self.root)

    def test_missing_or_malformed_result_list_never_claims_zero(self):
        for invalid in (None, {}, "", 0):
            data = self.payload([])
            data["runs"][0]["results"] = invalid
            with self.assertRaises(ValueError):
                summarize(data, self.root)
        data = self.payload([])
        del data["runs"][0]["results"]
        with self.assertRaises(ValueError):
            summarize(data, self.root)

    def test_numeric_source_line_only_on_safe_paths(self):
        findings = [self.finding("java/test", "backend/A.java"),
                    self.finding("java/test", "backend/B.java"),
                    self.finding("java/test", "file:///etc/private/token")]
        for finding, line in zip(findings, (73, "secret-line", 5)):
            finding["locations"][0]["physicalLocation"]["region"] = {"startLine": line, "snippet": {"text": "secret-snippet"}}
        summary = summarize(self.payload(findings), self.root)
        output = "\n".join(render(summary))
        self.assertIn("backend/A.java:73", output)
        self.assertIn("backend/B.java", output)
        self.assertNotIn("secret-line", output)
        self.assertNotIn("secret-snippet", output)
        self.assertNotIn("/etc/private", output)

    def test_rows_bounded_totals_complete(self):
        results = [self.finding("java/test", f"backend/{i}.java") for i in range(130)]
        output = "\n".join(render(summarize(self.payload(results), self.root)))
        self.assertIn("result records: 130", output)
        self.assertIn("Truncated 30 distinct rows (30 records)", output)

    def test_release_counts_including_suppressions_and_invalid_rule(self):
        rules = [{"id": "java/critical", "properties": {"security-severity": 9}},
                 {"id": "java/high", "properties": {"security-severity": 7}},
                 {"id": "java/medium", "properties": {"security-severity": 4}},
                 {"id": "invalid\nrule", "properties": {"security-severity": 4}}]
        results = [self.finding("java/critical", "backend/A.java",
                                suppressions=[{"justification": "unverified exemption"}]),
                   self.finding("java/high", "backend/B.java"),
                   self.finding("java/medium", "backend/C.java"),
                   self.finding("missing-rule", "backend/D.java"),
                   self.finding("invalid\nrule", "backend/E.java")]
        self.assertEqual(release_blockers(summarize(self.payload(results, rules), self.root)), 4)

    def test_cli_release_policy_is_not_report_only_and_never_claims_missing_evidence(self):
        script = Path(__file__).with_name("codeql_summary.py")
        with TemporaryDirectory() as directory:
            path = Path(directory) / "scan.sarif"
            command = [sys.executable, str(script), str(path), "--workspace", directory]

            def invoke(data, enforce):
                path.write_text(json.dumps(data), encoding="utf-8")
                return subprocess.run(command + (["--enforce-release-gate"] if enforce else []),
                                      capture_output=True, text=True, check=False)

            high = self.payload([self.finding("java/high", "backend/A.java",
                                              suppressions=[{"justification": "SECRET"}])],
                                [{"id": "java/high", "properties": {"security-severity": "8.0"}}])
            report = invoke(high, False)
            blocked = invoke(high, True)
            self.assertEqual(report.returncode, 0)
            self.assertEqual(blocked.returncode, 2)
            self.assertIn("policy BLOCKED: 1", blocked.stdout)
            self.assertNotIn("SECRET", blocked.stdout)

            unknown = self.payload([self.finding("unknown", "backend/A.java")])
            self.assertEqual(invoke(unknown, True).returncode, 2)
            medium = self.payload([self.finding("java/medium", "backend/A.java")],
                                  [{"id": "java/medium", "properties": {"security-severity": 4}}])
            self.assertEqual(invoke(medium, True).returncode, 0)
            self.assertIn("policy passed", invoke(self.payload([]), True).stdout)
            malformed = invoke({"version": "2.1.0", "runs": []}, True)
            self.assertEqual(malformed.returncode, 1)
            self.assertNotIn("policy passed", malformed.stdout)
            path.unlink()
            missing = subprocess.run(command + ["--enforce-release-gate"], capture_output=True,
                                     text=True, check=False)
            self.assertEqual(missing.returncode, 1)
            self.assertNotIn("policy passed", missing.stdout)
