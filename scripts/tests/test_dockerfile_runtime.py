#!/usr/bin/env python3
"""Contract tests for the StarExec runtime Dockerfile."""

import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DOCKERFILE = ROOT / "Dockerfile"
JOB_RUNNER_DOCKERFILE = ROOT / "docker" / "job-runner.Dockerfile"


class DockerfileRuntimeTests(unittest.TestCase):
    def test_runtime_stage_uses_glibc_jre_for_secure_directory_stream(self):
        content = DOCKERFILE.read_text(encoding="utf-8")
        from_lines = re.findall(r"^FROM\s+(\S+)(?:\s+AS\s+(\S+))?", content, re.MULTILINE)
        self.assertGreaterEqual(len(from_lines), 5)
        runtime_image, runtime_alias = from_lines[-1]
        self.assertEqual(runtime_alias, "")
        self.assertNotIn("alpine", runtime_image.lower())
        self.assertIn("eclipse-temurin:17-jre-noble", runtime_image)
        self.assertIn('ENTRYPOINT ["/usr/bin/tini", "--"]', content)
        self.assertIn("groupadd -g 1000 starexec", content)

    def test_runsolver_builder_matches_job_runner_alpine_base(self):
        app_df = DOCKERFILE.read_text(encoding="utf-8")
        runner_df = JOB_RUNNER_DOCKERFILE.read_text(encoding="utf-8")
        app_match = re.search(r"^FROM\s+(\S+)\s+AS\s+runsolver-builder", app_df, re.MULTILINE)
        runner_match = re.search(r"^FROM\s+(\S+)\s+AS\s+runsolver-builder", runner_df, re.MULTILINE)
        self.assertIsNotNone(app_match)
        self.assertIsNotNone(runner_match)
        self.assertEqual(app_match.group(1), runner_match.group(1))

    def test_tomcat_connector_hardens_large_upload_timeouts_and_swallow_size(self):
        content = DOCKERFILE.read_text(encoding="utf-8")
        self.assertIn('disableUploadTimeout="false"', content)
        self.assertIn('connectionUploadTimeout="600000"', content)
        self.assertIn('maxSwallowSize="52428800"', content)

    def test_tomcat_access_and_juli_logs_have_bounded_retention(self):
        content = DOCKERFILE.read_text(encoding="utf-8")
        self.assertIn('AccessLogValve" directory="logs" maxDays="14"', content)
        self.assertIn('.maxDays = 30', content)

    def test_job_runner_runtime_stage_upgrades_base_alpine_packages(self):
        content = JOB_RUNNER_DOCKERFILE.read_text(encoding="utf-8")
        stages = re.split(r"(?m)^FROM\s+", content)
        self.assertGreaterEqual(len(stages), 4)
        runtime_stage = stages[-1]
        self.assertRegex(
            runtime_stage,
            r"(?s)RUN\s+apk\s+upgrade\s+--no-cache\s*&&\s*\\\s*apk\s+add\s+--no-cache",
        )

    def test_job_runner_installs_and_verifies_headless_jre21(self):
        content = JOB_RUNNER_DOCKERFILE.read_text(encoding="utf-8")
        self.assertIn("openjdk21-jre-headless", content)
        self.assertIn("JAVA_HOME=/usr/lib/jvm/java-21-openjdk", content)
        self.assertIn("ln -sf \"${JAVA_HOME}/bin/java\" /usr/local/bin/java", content)
        self.assertIn("java -version", content)
        self.assertIn("su -s /bin/sh starexec_user -c 'command -v java && java -version'", content)

    def test_job_runner_installs_and_verifies_solver_shared_libraries(self):
        content = JOB_RUNNER_DOCKERFILE.read_text(encoding="utf-8")
        for pkg in ("libcurl", "gmp", "libgomp"):
            self.assertRegex(content, rf"(?m)^\s*{re.escape(pkg)}\s*\\$")
        for soname in (
            "/usr/lib/libcurl.so.4",
            "/usr/lib/libgmp.so.10",
            "/usr/lib/libgomp.so.1",
        ):
            self.assertIn(soname, content)
        for symbol in ("curl_global_init", "curl_mime_addpart", "curl_easy_perform"):
            self.assertIn(symbol, content)
        self.assertIn("runsolver --version", content)
        self.assertIn("GetComputerInfo --help", content)

    def test_job_runner_builds_pinned_swipl_from_source_without_edge_testing(self):
        content = JOB_RUNNER_DOCKERFILE.read_text(encoding="utf-8")
        runsolver_match = re.search(r"^FROM\s+(\S+)\s+AS\s+runsolver-builder", content, re.MULTILINE)
        swipl_match = re.search(r"^FROM\s+(\S+)\s+AS\s+swipl-builder", content, re.MULTILINE)
        self.assertIsNotNone(runsolver_match)
        self.assertIsNotNone(swipl_match)
        self.assertEqual(runsolver_match.group(1), swipl_match.group(1))
        instructions = "\n".join(
            line for line in content.splitlines() if not line.lstrip().startswith("#")
        )
        self.assertNotIn("edge/testing", instructions)
        self.assertNotIn("@testing", instructions)
        self.assertRegex(content, r"(?m)^ARG SWIPL_VERSION=\d+\.\d+\.\d+$")
        self.assertRegex(content, r"(?m)^ARG SWIPL_SHA256=[0-9a-f]{64}$")
        self.assertIn("sha256sum -c -", content)
        for flag in (
            "-DINSTALL_DOCUMENTATION=OFF",
            "-DINSTALL_TESTS=OFF",
            "-DSWIPL_PACKAGES_GUI=OFF",
            "-DSWIPL_PACKAGES_X=OFF",
            "-DSWIPL_PACKAGES_QT=OFF",
            "-DSWIPL_PACKAGES_JAVA=OFF",
            "-DSWIPL_PACKAGES_ODBC=OFF",
            "-DSWIPL_PACKAGES_BDB=OFF",
            "-DSWIPL_PACKAGES_PYTHON=OFF",
            "-DSWIPL_PACKAGES_TIPC=OFF",
        ):
            self.assertIn(flag, content)
        self.assertIn("COPY --from=swipl-builder /tmp/swipl-root/usr/local/ /usr/local/", content)

    def test_job_runner_installs_and_verifies_perl_python3_swipl_and_legacy_symlinks(self):
        content = JOB_RUNNER_DOCKERFILE.read_text(encoding="utf-8")
        for pkg in ("perl", "python3", "libarchive", "ossp-uuid-libs", "pcre2", "utf8proc", "yaml"):
            self.assertRegex(content, rf"(?m)^\s*{re.escape(pkg)}\s*\\$")
        self.assertIn("PYTHONDONTWRITEBYTECODE=1", content)
        self.assertIn("ln -sf /usr/bin/python3 /usr/local/bin/python", content)
        self.assertIn("ln -sf /usr/local/bin/swipl /cluster/apps/swipl/bin/swipl", content)
        self.assertIn("ln -sf /usr/local/bin/GetComputerInfo /home/starexec/bin/GetComputerInfo", content)
        # Non-root smoke-test assertions for each runtime and compatibility symlink
        for check in (
            "command -v perl && perl --version",
            "command -v python3 && python3 --version",
            "test -L /usr/local/bin/python",
            "command -v python && python --version",
            "import json, math, re, sqlite3, ssl, urllib.request, xml.etree.ElementTree",
            "command -v swipl && swipl --version",
            "test -L /cluster/apps/swipl/bin/swipl",
            "/cluster/apps/swipl/bin/swipl --version",
            "use_module(library(lists)), use_module(library(clpfd)), use_module(library(readutil)), use_module(library(http/json)), use_module(library(ssl)), use_module(library(archive)), use_module(library(pcre)), use_module(library(yaml)), use_module(library(uuid))",
            "test -L /home/starexec/bin/GetComputerInfo",
            "/home/starexec/bin/GetComputerInfo --help",
            "/usr/local/bin/swipl /usr/local/lib/swipl/lib/*/libswipl.so*",
            "LD_PRELOAD=\"$libswipl\" ldd \"$mod\"",
        ):
            self.assertIn(check, content)


if __name__ == "__main__":
    unittest.main()
