"""Keep private settings and generated artifacts outside the repository."""

from pathlib import Path
import subprocess
import unittest

ROOT = Path(__file__).resolve().parents[1]


class RepositoryLayoutTest(unittest.TestCase):
    @unittest.skipUnless((ROOT / ".git").exists(), "requires a Git checkout")
    def test_local_directories_are_untracked(self):
        tracked = subprocess.check_output(
            [
                "git", "ls-files", "-z", "--", ":(glob)**/output/**", ":(glob)**/.local/**",
                "studio-deploy/evidence/", "studio-agent-java/verification/",
            ],
            cwd=ROOT,
        )
        self.assertEqual(tracked.count(b"\0"), 0, "Local files must not enter the Git index")

    @unittest.skipUnless((ROOT / ".git").exists(), "requires a Git checkout")
    def test_local_directories_have_no_archive_exceptions(self):
        paths = [
            "output/README.md",
            "output/archive/2026-12-12/manifest.tsv",
            "output/runs/test.log",
            "studio-deploy/evidence/report.xml",
            "studio-agent-java/verification/report.json",
            ".local/config.json",
            "studio-platform-java/output/report.xml",
            "studio-platform-java/.local/config.json",
        ]
        ignored = subprocess.check_output(
            ["git", "check-ignore", "--no-index", "--stdin"],
            cwd=ROOT, input="\n".join(paths) + "\n", text=True,
        )
        self.assertCountEqual(ignored.splitlines(), paths)

    def test_live_sources_do_not_depend_on_archived_code(self):
        for module in (
            "studio-agent-java",
            "studio-platform-java",
            "studio-mcp",
            "studio-contracts",
        ):
            self.assertTrue((ROOT / module / "pom.xml").is_file())
            for path in (ROOT / module / "src").rglob("*.java"):
                self.assertNotIn("output/archive/", path.read_text(encoding="utf-8"), str(path))
