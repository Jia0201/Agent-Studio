"""Check archive integrity without reading local credentials or running archived files."""

import csv
import hashlib
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1]
ARCHIVE = ROOT / "output/archive/2026-12-12"


class RepositoryLayoutTest(unittest.TestCase):
    def test_shared_archive_matches_original_bytes(self):
        with (ARCHIVE / "manifest.tsv").open(encoding="utf-8") as stream:
            rows = list(csv.DictReader(stream, delimiter="\t"))
        self.assertTrue(rows)
        self.assertEqual(len(rows), len({row["original_path"] for row in rows}))
        targets = set()
        for row in rows:
            path = (ROOT / row["archive_path"]).resolve()
            with self.subTest(path=row["archive_path"]):
                self.assertTrue(
                    path.is_relative_to(ARCHIVE)
                    or path.is_relative_to(ROOT / "docs/history/2026-11")
                )
                if row["type"] == "retired-probe":
                    self.assertEqual(path.suffix, ".disabled")
                with path.open("rb") as file:
                    self.assertEqual(hashlib.file_digest(file, "sha256").hexdigest(), row["sha256"])
                targets.add(path)
        self.assertEqual(len(rows), len(targets))
        self.assertEqual(
            {p for p in ARCHIVE.rglob("*") if p.is_file()},
            {p for p in targets if p.is_relative_to(ARCHIVE)} | {ARCHIVE / "manifest.tsv"},
        )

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
