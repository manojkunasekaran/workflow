#!/usr/bin/env python3
"""Summarize actual CodeQL SARIF without printing messages, snippets or external paths."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path, PurePosixPath
import re
import sys
from urllib.parse import unquote, urlsplit

RULE = re.compile(r"[A-Za-z0-9][A-Za-z0-9._/-]{0,119}\Z")
PATH = re.compile(r"[A-Za-z0-9_./@+-]{1,200}\Z")
LEVELS = {"error", "warning", "note", "none"}
MAX_ROWS = 100
MAX_BYTES = 128 * 1024 * 1024
SEVERITIES = ("critical", "high", "medium", "low", "none", "unknown")


def security_band(rule):
    value = rule.get("properties", {}).get("security-severity")
    if isinstance(value, bool) or not isinstance(value, (str, int, float)):
        return "unknown"
    try:
        number = float(value)
    except (ValueError, OverflowError):
        return "unknown"
    if not math.isfinite(number) or not 0 <= number <= 10:
        return "unknown"
    return ("critical" if number >= 9 else "high" if number >= 7 else
            "medium" if number >= 4 else "low" if number > 0 else "none")


def rule_bands(run):
    tool = run["tool"]
    bands = {}
    for component in [tool["driver"], *tool.get("extensions", [])]:
        for rule in component.get("rules", []):
            key = rule["id"]
            band = security_band(rule)
            # Ambiguous scanner metadata is never used to claim a known severity.
            bands[key] = band if key not in bands or bands[key] == band else "unknown"
    return bands


def safe_path(result, root):
    locations = result.get("locations", [])
    if not locations:
        return "(no-repo-location)"
    artifact = locations[0].get("physicalLocation", {}).get("artifactLocation", {})
    uri = artifact.get("uri")
    if not isinstance(uri, str) or len(uri) > 4096:
        return "(no-repo-location)"
    try:
        parsed = urlsplit(uri)
        if parsed.scheme not in ("", "file") or parsed.netloc or parsed.query or parsed.fragment:
            return "(no-repo-location)"
        if artifact.get("uriBaseId") not in (None, "%SRCROOT%"):
            return "(no-repo-location)"
        value = PurePosixPath(unquote(parsed.path))
        if ".." in value.parts:
            return "(no-repo-location)"
        if value.is_absolute():
            value = value.relative_to(root)
        elif parsed.scheme:
            return "(no-repo-location)"
        rel = value.as_posix()
        if rel == "." or not PATH.fullmatch(rel):
            return "(no-repo-location)"
        return rel
    except (ValueError, UnicodeError):
        return "(no-repo-location)"


def safe_location(result, root):
    path = safe_path(result, root)
    if path == "(no-repo-location)":
        return path
    locations = result.get("locations", [])
    region = locations[0].get("physicalLocation", {}).get("region", {}) if locations else {}
    line = region.get("startLine")
    # Only a bounded numeric source coordinate. Never render snippets or messages.
    if type(line) is int and 1 <= line <= 10_000_000:
        return f"{path}:{line}"
    return path


def summarize(sarif, root):
    if sarif.get("version") != "2.1.0" or not isinstance(sarif.get("runs"), list) or not sarif["runs"]:
        raise ValueError("Expected SARIF 2.1.0 with runs")
    severity_counts = Counter()
    row_counts = Counter()
    suppressed = 0
    total = 0
    for run in sarif["runs"]:
        if not isinstance(run.get("results"), list):
            raise ValueError("CodeQL run must contain an explicit result list")
        bands = rule_bands(run)
        for result in run["results"]:
            total += 1
            raw_rule = result.get("ruleId")
            rule = raw_rule if isinstance(raw_rule, str) and RULE.fullmatch(raw_rule) else "(unknown-rule)"
            band = bands.get(raw_rule, "unknown") if rule != "(unknown-rule)" else "unknown"
            level = result.get("level")
            level = level if isinstance(level, str) and level in LEVELS else "unknown"
            if result.get("suppressions"):
                suppressed += 1
            severity_counts[band] += 1
            row_counts[(band, rule, level, safe_location(result, root))] += 1
    return total, suppressed, severity_counts, row_counts


def render(summary):
    total, suppressed, counts, rows = summary
    yield f"CodeQL SARIF result records: {total} (including {suppressed} with suppression metadata)"
    yield "Security severity bands: " + ", ".join(f"{band}={counts[band]}" for band in SEVERITIES)
    yield "Rows: count | security band | scanner rule | SARIF level | repo-relative primary file and line"
    order = {severity: i for i, severity in enumerate(SEVERITIES)}
    ranked = sorted(rows.items(), key=lambda item: (order[item[0][0]], -item[1], item[0]))
    for (band, rule, level, path), count in ranked[:MAX_ROWS]:
        yield f"{count} | {band} | {rule} | {level} | {path}"
    if len(ranked) > MAX_ROWS:
        omitted = ranked[MAX_ROWS:]
        yield f"Truncated {len(omitted)} distinct rows ({sum(n for _, n in omitted)} records); totals remain complete."
    yield "Evidence only: raw result records are not unique open alerts; review suppressions and security findings before release."


def release_blockers(summary):
    """No suppression/waiver or baseline bypass: count all blocking result records."""
    counts = summary[2]
    return sum(counts[band] for band in ("critical", "high", "unknown"))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sarif", type=Path)
    parser.add_argument("--workspace", type=Path, required=True)
    parser.add_argument("--enforce-release-gate", action="store_true",
                        help="Reject high, critical or unknown findings, including suppressed records")
    args = parser.parse_args()
    try:
        if not args.sarif.is_file() or args.sarif.stat().st_size > MAX_BYTES:
            raise ValueError("Missing or oversized SARIF")
        with args.sarif.open(encoding="utf-8") as stream:
            sarif = json.load(stream)
        summary = summarize(sarif, PurePosixPath(args.workspace.resolve().as_posix()))
        for line in render(summary):
            print(line)
        if args.enforce_release_gate:
            blockers = release_blockers(summary)
            if blockers:
                print(f"Release CodeQL policy BLOCKED: {blockers} critical/high/unknown result records.")
                return 2
            print("Release CodeQL policy passed: zero critical/high/unknown result records; other release gates remain.")
    except (OSError, ValueError, TypeError, KeyError, AttributeError, RecursionError):
        print("CodeQL evidence unavailable: expected readable, bounded SARIF 2.1.0; inspect scanner job.", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
