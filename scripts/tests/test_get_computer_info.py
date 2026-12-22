#!/usr/bin/env python3
"""Regression tests for scripts/GetComputerInfo and its job-runner workflow trigger."""

import os
import re
import subprocess
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "scripts" / "GetComputerInfo"
JOB_RUNNER_WORKFLOW = ROOT / ".github" / "workflows" / "job-runner-publish.yml"


def run_gci(*args: str) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        [str(SCRIPT), *args],
        capture_output=True,
        text=True,
        timeout=15,
    )


class GetComputerInfoTests(unittest.TestCase):
    def test_script_is_executable_and_valid_bash(self):
        self.assertTrue(SCRIPT.is_file(), f"missing {SCRIPT}")
        self.assertTrue(os.access(SCRIPT, os.X_OK), f"{SCRIPT} must be executable")
        res = subprocess.run(["bash", "-n", str(SCRIPT)], capture_output=True, text=True)
        self.assertEqual(res.returncode, 0, res.stderr)

    def test_help_exits_zero(self):
        for flag in ("-h", "--help"):
            res = run_gci(flag)
            self.assertEqual(res.returncode, 0, res.stderr)
            self.assertIn("GetComputerInfo Options ComputerName RequiredFields", res.stdout)

    def test_rejects_remote_host_and_missing_fields(self):
        remote = run_gci("--no-lookup", "remote-host.example.invalid", "Model")
        self.assertNotEqual(remote.returncode, 0)
        self.assertIn("only THIS computer is supported", remote.stderr)

        all_host = run_gci("--no-lookup", "ALL", "Model")
        self.assertNotEqual(all_host.returncode, 0)

        missing_fields = run_gci("--no-lookup", "THIS")
        self.assertNotEqual(missing_fields.returncode, 0)
        self.assertIn("At least one field must be specified", missing_fields.stderr)

    def test_rejects_invalid_limit_and_timeout_values(self):
        for bad_args in (
            ("--cpu-limit", "abc", "THIS", "CPULimit"),
            ("--wc-limit", "-1", "THIS", "WCLimit"),
            ("--mem-limit", "notanumber", "THIS", "MemLimit"),
            ("--lookup-timeout", "0", "THIS", "Model"),
        ):
            res = run_gci("--no-lookup", *bad_args)
            self.assertNotEqual(res.returncode, 0, f"expected failure for {bad_args}")

    def test_pretty_print_limits_prefix_timestamp_and_compat_flags(self):
        res = run_gci(
            "--no-lookup",
            "-p",
            "-r",
            "-s",
            "-a",
            "/dev/null",
            "--cpu-limit=300",
            "--wc-limit",
            "600",
            "--mem-limit",
            "2048MB",
            "--timestamp",
            "--prefix",
            "% ",
            "THIS",
            "Model",
            "CPUModel",
            "AllCPUs",
            "RAMPerCPU",
            "TotalRAM",
            "FreeRAM",
            "SwapUsed",
            "FreeSwap",
            "OS",
            "CPULimit",
            "WCLimit",
            "MemLimit",
            "DateTime",
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        lines = res.stdout.splitlines()
        self.assertEqual(len(lines), 14, res.stdout)
        for line in lines:
            self.assertTrue(line.startswith("0.00/0.00\t% "), f"unexpected prefix: {line!r}")

        labels = [line.split("\t% ", 1)[1].split(":", 1)[0].strip() for line in lines]
        self.assertEqual(
            labels,
            [
                "Computer",
                "Model",
                "CPU",
                "AllCPUs",
                "Memory",
                "TotalRAM",
                "FreeRAM",
                "SwapUsed",
                "FreeSwap",
                "OS",
                "CPULimit",
                "WCLimit",
                "MemLimit",
                "DateTime",
            ],
        )
        values = {
            line.split("\t% ", 1)[1].split(":", 1)[0].strip(): line.split(":", 1)[1].strip()
            for line in lines
        }
        self.assertEqual(values["CPULimit"], "300")
        self.assertEqual(values["WCLimit"], "600")
        # 2048 MB (10^6 bytes) = 1953.125 MiB -> rounded to 1953MiB
        self.assertEqual(values["MemLimit"], "1953MiB")
        self.assertRegex(values["AllCPUs"], r"^\d+ CPUs?, \d+ cores? per CPU, hyperthreading (on|off)$")
        for mem_field in ("Memory", "TotalRAM", "FreeRAM", "SwapUsed", "FreeSwap"):
            self.assertRegex(values[mem_field], r"^\d+MiB$")

    def test_mib_limit_and_unknown_field_and_deduplication(self):
        res = run_gci(
            "--no-lookup",
            "-p",
            "--mem-limit=2048MiB",
            "localhost",
            "MemLimit",
            "memlimit",
            "UnknownField",
            "unknownfield",
        )
        self.assertEqual(res.returncode, 0, res.stderr)
        lines = res.stdout.splitlines()
        self.assertEqual(len(lines), 3, res.stdout)
        self.assertTrue(lines[1].endswith(": 2048MiB"), lines[1])
        self.assertTrue(lines[2].endswith(": NO INFORMATION"), lines[2])

    def test_compact_output_and_all_deduplication(self):
        res = run_gci("--no-lookup", "THIS", "Model", "OS", "model")
        self.assertEqual(res.returncode, 0, res.stderr)
        line = res.stdout.rstrip("\n")
        self.assertIn("=> ", line)
        payload = line.split("=> ", 1)[1]
        self.assertTrue(payload.endswith("; "), f"expected trailing '; ': {payload!r}")
        fields = [part for part in payload.split("; ") if part]
        self.assertEqual(len(fields), 2, f"expected deduplicated 2 fields, got {fields!r}")

    def test_job_runner_publish_triggers_on_getcomputerinfo_changes(self):
        content = JOB_RUNNER_WORKFLOW.read_text(encoding="utf-8")
        match = re.search(r"^\s+paths:\n((?:\s+-\s+.+\n)+)", content, re.MULTILINE)
        self.assertIsNotNone(match, "expected push paths section in job-runner-publish.yml")
        self.assertIn("scripts/GetComputerInfo", match.group(1))


if __name__ == "__main__":
    unittest.main()
