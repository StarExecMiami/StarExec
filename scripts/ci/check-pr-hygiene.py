#!/usr/bin/env python3
"""Pull request hygiene gate for StarExec.

Enforces two repository invariants:
1. Branch names must not carry internal/agent prefixes (e.g. ``agent/``).
2. Pull requests must not mix bulk Spotless formatting with logic changes in
   the same PR (which breaks CodeQL diff-matching and reviewability), unless
   explicitly exempted with the ``format-only`` or ``large-refactor`` label.
"""

from __future__ import annotations

import argparse
import os
import subprocess
import sys
from dataclasses import dataclass
from typing import Iterable, Sequence

FORBIDDEN_BRANCH_PREFIXES = (
    "agent/",
    "claude/",
    "codex/",
    "opencode/",
    "antigravity/",
    "pi/",
    "handoff/",
    "tmp/",
)

EXEMPTION_LABELS = frozenset({"format-only", "large-refactor"})

# Thresholds calibrated to catch bulk Spotless reformats (e.g. PR #539) while
# allowing normal feature/fix PRs without false positives.
MAX_MIXED_TOTAL_LINES = 1500
MIN_WHITESPACE_CHURN_LINES = 1000
FORMAT_ONLY_MIN_LINES = 20
REWRAP_MIN_LINES = 100
REWRAP_MAX_DELTA_RATIO = 0.05
REWRAP_MIN_WHITESPACE_RATIO = 0.60


@dataclass(frozen=True)
class FileDiffStat:
    path: str
    added: int
    deleted: int
    non_ws_added: int
    non_ws_deleted: int

    @property
    def total_lines(self) -> int:
        return self.added + self.deleted

    @property
    def non_ws_lines(self) -> int:
        return self.non_ws_added + self.non_ws_deleted

    @property
    def whitespace_only_lines(self) -> int:
        return max(0, self.total_lines - self.non_ws_lines)

    @property
    def is_format_only(self) -> bool:
        if self.total_lines < FORMAT_ONLY_MIN_LINES:
            return False
        if self.non_ws_lines == 0:
            return True
        # Spotless re-wraps long lines and sorts imports, which still appear
        # under `git diff -w`, but leaves net line count nearly balanced while
        # producing mostly whitespace-only churn.
        if self.total_lines >= REWRAP_MIN_LINES:
            delta_ratio = abs(self.added - self.deleted) / self.total_lines
            ws_ratio = self.whitespace_only_lines / self.total_lines
            if delta_ratio <= REWRAP_MAX_DELTA_RATIO and ws_ratio >= REWRAP_MIN_WHITESPACE_RATIO:
                return True
        return False


def check_branch_name(branch: str) -> list[str]:
    if not branch:
        return []
    lowered = branch.strip().lower()
    for prefix in FORBIDDEN_BRANCH_PREFIXES:
        if lowered.startswith(prefix):
            return [
                f"Branch '{branch}' uses forbidden internal prefix '{prefix}'. "
                "Use '<type>/<concise-semantic-slug>' (e.g. 'fix/codeql-hardening')."
            ]
    return []


def check_diff_stats(
    stats: Sequence[FileDiffStat],
    labels: Iterable[str],
) -> tuple[list[str], list[str]]:
    """Return ``(errors, notes)`` for the given file diff stats and PR labels."""
    normalized_labels = {lbl.strip().lower() for lbl in labels if lbl.strip()}
    matched_exemptions = sorted(normalized_labels & EXEMPTION_LABELS)
    if matched_exemptions:
        return (
            [],
            [f"Formatting-churn gate bypassed via PR label(s): {', '.join(matched_exemptions)}."],
        )

    total_lines = sum(s.total_lines for s in stats)
    non_ws_lines = sum(s.non_ws_lines for s in stats)
    ws_churn = sum(s.whitespace_only_lines for s in stats)
    format_only_files = [s.path for s in stats if s.is_format_only]
    semantic_files = [s.path for s in stats if s.non_ws_lines > 0 and not s.is_format_only]

    errors: list[str] = []
    notes = [
        f"Diff summary: {len(stats)} file(s), {total_lines} changed line(s), "
        f"{non_ws_lines} non-whitespace line(s), {ws_churn} whitespace-only line(s), "
        f"{len(format_only_files)} format-only file(s)."
    ]

    if total_lines > MAX_MIXED_TOTAL_LINES and ws_churn > MIN_WHITESPACE_CHURN_LINES and non_ws_lines > 0:
        errors.append(
            f"PR mixes bulk formatting ({ws_churn} whitespace-only lines out of {total_lines} total) "
            f"with logic changes ({non_ws_lines} non-whitespace lines). Split formatting into a "
            f"dedicated PR or apply the 'format-only' / 'large-refactor' label if justified."
        )
    elif total_lines > MAX_MIXED_TOTAL_LINES and format_only_files and semantic_files:
        sample = ", ".join(format_only_files[:5])
        errors.append(
            f"PR exceeds {MAX_MIXED_TOTAL_LINES} changed lines ({total_lines}) and mixes "
            f"{len(format_only_files)} format-only file(s) ({sample}) with {len(semantic_files)} "
            f"semantic file(s). Separate formatting from logic or add 'large-refactor' / 'format-only'."
        )

    return errors, notes


def _parse_numstat(output: str) -> dict[str, tuple[int, int]]:
    result: dict[str, tuple[int, int]] = {}
    for line in output.splitlines():
        parts = line.split("\t", 2)
        if len(parts) != 3:
            continue
        add_s, del_s, path = parts
        if add_s == "-" or del_s == "-":
            continue
        result[path] = (int(add_s), int(del_s))
    return result


def collect_git_diff_stats(base: str, head: str) -> list[FileDiffStat]:
    diff_range = f"{base}...{head}"
    raw_out = subprocess.check_output(["git", "diff", "--numstat", diff_range], text=True)
    ws_out = subprocess.check_output(
        ["git", "diff", "-w", "--ignore-blank-lines", "--numstat", diff_range],
        text=True,
    )
    raw = _parse_numstat(raw_out)
    non_ws = _parse_numstat(ws_out)
    stats: list[FileDiffStat] = []
    for path, (add, dele) in sorted(raw.items()):
        nw_add, nw_del = non_ws.get(path, (0, 0))
        stats.append(FileDiffStat(path, add, dele, nw_add, nw_del))
    return stats


def main(argv: Sequence[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Validate PR branch naming and formatting-churn hygiene.")
    parser.add_argument("--base", required=True, help="Base git ref or commit SHA")
    parser.add_argument("--head", required=True, help="Head git ref or commit SHA")
    parser.add_argument("--branch", default=os.environ.get("PR_HEAD_REF", ""), help="PR head branch name")
    parser.add_argument(
        "--labels",
        default=os.environ.get("PR_LABELS", ""),
        help="Comma-separated PR label names",
    )
    args = parser.parse_args(argv)

    labels = [lbl for lbl in args.labels.split(",") if lbl.strip()]
    errors = check_branch_name(args.branch)
    stats = collect_git_diff_stats(args.base, args.head)
    diff_errors, notes = check_diff_stats(stats, labels)
    errors.extend(diff_errors)

    for note in notes:
        print(f"[pr-hygiene] {note}")

    if errors:
        for err in errors:
            print(f"[pr-hygiene][FAIL] {err}", file=sys.stderr)
        return 1

    print("[pr-hygiene] PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
