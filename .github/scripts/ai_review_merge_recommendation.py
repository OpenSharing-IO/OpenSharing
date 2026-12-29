#!/usr/bin/env python3
"""Classify whether an OpenCodeReview result is safe to recommend for merging."""

import argparse
import json
import pathlib
import re
from typing import Any


ALLOWED_SEVERITIES = {"low", "medium", "high", "critical"}
BLOCKING_SEVERITIES = {"medium", "high", "critical"}
CONTROL_CHARACTERS = re.compile(r"[\x00-\x1f\x7f]")
MAX_LISTED_FINDINGS = 20
SENSITIVE_PATH_PATTERNS = (
    re.compile(r"^\.github(?:/|$)", re.IGNORECASE),
    re.compile(r"^\.opencodereview(?:/|$)", re.IGNORECASE),
    re.compile(r"^spec(?:/|$)", re.IGNORECASE),
    re.compile(r"(?:^|/)(?:security\.md|codeowners)$", re.IGNORECASE),
    re.compile(r"(?:auth|security|token|signer)", re.IGNORECASE),
    re.compile(
        r"/io/opensharing/(?:asset|http|protocol)/(?:[^/]+/)*[^/]*(?:Request|Response)\.java$"
    ),
    re.compile(r"/io/opensharing/asset/(?:share/ProtocolShare|table/TableActions)\.java$"),
    re.compile(r"Entity\.java$"),
    re.compile(r"(?:^|/)db/migration/"),
    # Pagination tokens bound what a caller can list.
    re.compile(r"pagination|pagetoken", re.IGNORECASE),
    # Build, dependency and container files decide what code ships and runs.
    re.compile(
        r"(?:^|/)(?:pom\.xml|mvnw(?:\.cmd)?|\.mvn/.*|[^/]*\.gradle(?:\.kts)?|gradle/.*"
        r"|gradlew(?:\.bat)?|[^/]*\.lock|package(?:-lock)?\.json|requirements[^/]*\.txt"
        r"|Dockerfile[^/]*|[^/]*\.dockerfile|docker-compose[^/]*\.ya?ml)$",
        re.IGNORECASE,
    ),
)


def _item_ids(value: Any, field: str, errors: list[str]) -> set[str]:
    if not isinstance(value, list):
        errors.append(f"manifest.coverage.{field} is not an array")
        return set()

    item_ids = set()
    for item in value:
        if not isinstance(item, dict) or not isinstance(item.get("item_id"), str):
            errors.append(f"manifest.coverage.{field} contains an invalid item")
            continue
        item_ids.add(item["item_id"])
    return item_ids


def _item_paths(value: Any, field: str, errors: list[str]) -> set[str]:
    if not isinstance(value, list):
        return set()

    paths = set()
    for item in value:
        path = item.get("path") if isinstance(item, dict) else None
        if not isinstance(path, str) or not path:
            errors.append(f"manifest.coverage.{field} contains an item without a path")
            continue
        paths.add(path)
        # A rename's old path is also part of the change and must be covered.
        old_path = item.get("old_path")
        if isinstance(old_path, str) and old_path:
            paths.add(old_path)
    return paths


def classify(
    result: Any,
    expected_base: str,
    expected_head: str,
    changed_paths: Any,
) -> dict[str, Any]:
    errors: list[str] = []
    reasons: list[str] = []

    if not isinstance(result, dict):
        return _decision("error", ["review result is not a JSON object"])
    if not all(
        isinstance(commit, str) and re.fullmatch(r"[0-9a-fA-F]{40}", commit)
        for commit in (expected_base, expected_head)
    ):
        return _decision("error", ["expected base or head is not a full commit SHA"])
    if not isinstance(changed_paths, list) or not changed_paths or not all(
        isinstance(path, str) and path for path in changed_paths
    ):
        return _decision("error", ["changed paths are missing or invalid"])

    manifest = result.get("manifest")
    if not isinstance(manifest, dict):
        return _decision("error", ["review manifest is missing or invalid"])

    if manifest.get("schema_version") != "ocr.run-manifest/v1":
        errors.append("review manifest has an unsupported schema")
    if manifest.get("operation") != "review":
        errors.append("review manifest has an unexpected operation")
    if result.get("status") != "complete" or manifest.get("terminal_state") != "complete":
        reasons.append("review did not complete")

    manifest_input = manifest.get("input")
    if not isinstance(manifest_input, dict):
        errors.append("manifest.input is missing or invalid")
    else:
        if manifest_input.get("resolved_base") != expected_base:
            reasons.append("reviewed base does not match the pull request's merge base")
        if manifest_input.get("resolved_head") != expected_head:
            reasons.append("reviewed commit does not match the pull request head")

    coverage = manifest.get("coverage")
    covered_paths: set[str] = set()
    if not isinstance(coverage, dict):
        errors.append("manifest.coverage is missing or invalid")
    else:
        selected = _item_ids(coverage.get("selected"), "selected", errors)
        completed = _item_ids(coverage.get("completed"), "completed", errors)
        reused = _item_ids(coverage.get("reused"), "reused", errors)
        failed = _item_ids(coverage.get("failed"), "failed", errors)
        waived = _item_ids(coverage.get("waived"), "waived", errors)
        covered_paths = _item_paths(coverage.get("selected"), "selected", errors)
        if not selected:
            reasons.append("review selected no files")
        if selected - completed - reused:
            reasons.append("review coverage is incomplete")
        if failed:
            reasons.append("review coverage contains failed files")
        if waived:
            reasons.append("review coverage contains waived files")

    tool_calls = result.get("tool_calls")
    if not isinstance(tool_calls, dict):
        errors.append("tool_calls is missing or invalid")
    else:
        failures = tool_calls.get("failure")
        if not isinstance(failures, int) or isinstance(failures, bool):
            errors.append("tool_calls.failure is missing or invalid")
        elif failures:
            reasons.append("review tool calls failed")

    comments = result.get("comments")
    if not isinstance(comments, list):
        errors.append("comments is missing or invalid")
    else:
        severities = []
        for comment in comments:
            severity = comment.get("severity") if isinstance(comment, dict) else None
            if not isinstance(severity, str) or severity.lower() not in ALLOWED_SEVERITIES:
                reasons.append("review contains a finding with unknown severity")
                continue
            severities.append(severity.lower())
        blocking_count = sum(severity in BLOCKING_SEVERITIES for severity in severities)
        if blocking_count:
            reasons.append(f"review contains {blocking_count} medium-or-higher finding(s)")

    sensitive_paths = sorted(
        path
        for path in changed_paths
        if any(pattern.search(path) for pattern in SENSITIVE_PATH_PATTERNS)
    )
    if sensitive_paths:
        reasons.append("protocol, schema, or security-sensitive paths require human review")

    # Sensitive paths are already routed to a human, but every other changed
    # path must be inside the reviewed coverage: OCR can legitimately skip
    # deleted, binary, or ignored files, and there is no way to tell that skip
    # apart from a selection gap, so any such path keeps the human in the loop.
    unreviewed_paths = sorted(set(changed_paths) - set(sensitive_paths) - covered_paths)
    if unreviewed_paths:
        reasons.append(
            f"review did not cover {len(unreviewed_paths)} changed file(s): "
            + ", ".join(unreviewed_paths[:3])
        )

    if errors:
        return _decision("error", errors + reasons)
    if reasons:
        return _decision("failure", reasons)
    return _decision(
        "success",
        [],
        "AI review complete with full coverage and no blocking findings",
    )


def _decision(
    state: str,
    reasons: list[str],
    description: str | None = None,
) -> dict[str, Any]:
    if description is None:
        prefix = (
            "AI review could not recommend merge"
            if state == "failure"
            else "AI review policy error"
        )
        description = f"{prefix}: {reasons[0]}" if reasons else prefix
    return {
        "state": state,
        # Reasons can quote changed file names, which the PR author controls and
        # which may hold newlines; a newline would inject a line into GITHUB_OUTPUT.
        "description": " ".join(CONTROL_CHARACTERS.sub(" ", description).split())[:140],
        "reasons": reasons,
    }


def _code_span(text: str, limit: int) -> str:
    # Findings quote PR content and file names, which the PR author controls. A code span
    # keeps mentions, links and HTML inert; without backticks and angle brackets the text
    # can neither close the span nor forge the summary comment's markers.
    text = " ".join(CONTROL_CHARACTERS.sub(" ", text).split()).replace("`", "'")
    text = text.replace("<", "'").replace(">", "'")
    if len(text) > limit:
        text = text[: limit - 1].rstrip() + "…"
    return f"`{text}`"


def blocking_findings_markdown(result: Any) -> str:
    """Lists the findings that keep the review from recommending merge.

    The publication helper doesn't repeat a finding on lines an earlier bot comment
    already covers, so without this list a blocking finding can be invisible on the PR.
    """
    comments = result.get("comments") if isinstance(result, dict) else None
    if not isinstance(comments, list):
        return ""
    items = []
    for comment in comments:
        if not isinstance(comment, dict):
            continue
        severity = comment.get("severity")
        if not isinstance(severity, str) or severity.lower() not in BLOCKING_SEVERITIES:
            continue
        path = comment.get("path")
        location = path if isinstance(path, str) and path else "(no file)"
        start, end = comment.get("start_line"), comment.get("end_line")
        if isinstance(start, int) and not isinstance(start, bool):
            location += f":{start}"
            if isinstance(end, int) and not isinstance(end, bool) and end > start:
                location += f"-{end}"
        content = comment.get("content")
        summary = content if isinstance(content, str) and content.strip() else "(no description)"
        items.append(
            f"- **{severity.capitalize()}** {_code_span(location, 200)}: "
            f"{_code_span(summary, 300)}"
        )
    if not items:
        return ""
    # GitHub refuses a comment over 65,536 characters, and the summary step would then add no
    # merge recommendation at all.
    listed = items[:MAX_LISTED_FINDINGS]
    if len(items) > len(listed):
        listed.append(
            f"- {len(items) - len(listed)} more, in this run's `ocr-result.json` artifact."
        )
    return (
        f"<details><summary>Blocking findings ({len(items)})</summary>\n\n"
        "A finding on lines that an earlier review comment covers is not posted again, "
        "so some of these may not appear inline.\n\n" + "\n".join(listed) + "\n\n</details>"
    )


def write_github_output(path: pathlib.Path, decision: dict[str, Any]) -> None:
    with path.open("a") as output:
        output.write(f"description={decision['description']}\n")
        # Last, so nothing written before it can override the state.
        output.write(f"state={decision['state']}\n")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--result", required=True, type=pathlib.Path)
    parser.add_argument("--changed-paths", required=True, type=pathlib.Path)
    parser.add_argument("--expected-base", required=True)
    parser.add_argument("--expected-head", required=True)
    parser.add_argument("--github-output", type=pathlib.Path)
    parser.add_argument("--blocking-findings", type=pathlib.Path)
    args = parser.parse_args()

    result = None
    try:
        result = json.loads(args.result.read_text())
        changed_paths = json.loads(args.changed_paths.read_text())
        decision = classify(result, args.expected_base, args.expected_head, changed_paths)
    # ValueError covers both malformed JSON and evidence that isn't UTF-8.
    except (OSError, ValueError) as error:
        decision = _decision("error", [f"could not read review evidence: {error}"])

    print(json.dumps(decision, sort_keys=True))
    if args.github_output:
        write_github_output(args.github_output, decision)
    if args.blocking_findings:
        args.blocking_findings.write_text(blocking_findings_markdown(result))


if __name__ == "__main__":
    main()
