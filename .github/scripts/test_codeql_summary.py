import unittest
from pathlib import PurePosixPath

from codeql_summary import summarize, render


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
