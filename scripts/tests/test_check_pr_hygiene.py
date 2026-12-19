import importlib.util
from pathlib import Path
import sys
import unittest

SCRIPT_PATH = Path(__file__).resolve().parents[1] / "ci" / "check-pr-hygiene.py"
SPEC = importlib.util.spec_from_file_location("check_pr_hygiene", SCRIPT_PATH)
assert SPEC is not None and SPEC.loader is not None
hygiene = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = hygiene
SPEC.loader.exec_module(hygiene)


class CheckPrHygieneTest(unittest.TestCase):
    def test_normal_pr_passes(self) -> None:
        self.assertEqual(hygiene.check_branch_name("fix/codeql-hardening"), [])
        stats = [
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/backend/OARBackend.java", 12, 8, 12, 8),
            hygiene.FileDiffStat("starexec-app/src/test/java/org/starexec/backend/OARBackendCommandTest.java", 60, 0, 60, 0),
        ]
        errors, _ = hygiene.check_diff_stats(stats, labels=[])
        self.assertEqual(errors, [])

    def test_simulated_pr539_spotless_mixed_with_logic_fails(self) -> None:
        # Mirrors PR #539: bulk Spotless reformat across huge files (including format-only Solvers.java)
        # combined with a small semantic fix in RESTServices.java.
        stats = [
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/data/database/Solvers.java", 2975, 2928, 120, 117),
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/app/RESTServices.java", 8528, 8246, 700, 650),
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/backend/OARBackend.java", 9, 7, 9, 7),
        ]
        errors, _ = hygiene.check_diff_stats(stats, labels=[])
        self.assertTrue(errors, "Expected mixed bulk-formatting + logic PR to fail")

    def test_format_only_label_exempts_bulk_formatting(self) -> None:
        stats = [
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/data/database/Solvers.java", 2975, 2928, 120, 117),
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/app/RESTServices.java", 8528, 8246, 700, 650),
        ]
        errors, notes = hygiene.check_diff_stats(stats, labels=["format-only"])
        self.assertEqual(errors, [])
        self.assertTrue(any("format-only" in n for n in notes))

    def test_large_refactor_label_exempts_jakarta_migration(self) -> None:
        stats = [
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/app/RESTServices.java", 8528, 8246, 700, 650),
            hygiene.FileDiffStat("starexec-app/src/main/java/org/starexec/servlets/Download.java", 1445, 1405, 120, 107),
        ]
        errors, notes = hygiene.check_diff_stats(stats, labels=["enhancement", "large-refactor"])
        self.assertEqual(errors, [])
        self.assertTrue(any("large-refactor" in n for n in notes))

    def test_forbidden_agent_branch_prefix_fails(self) -> None:
        errors = hygiene.check_branch_name("agent/codeql-hardening")
        self.assertEqual(len(errors), 1)
        self.assertIn("agent/", errors[0])

        errors_claude = hygiene.check_branch_name("claude/fix-tests")
        self.assertEqual(len(errors_claude), 1)


if __name__ == "__main__":
    unittest.main()
