"""Offline regression tests for the default runtime's release inputs."""

import io
import json
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest.mock import patch

MODULE = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(MODULE / "distribution"))
import assemble  # noqa: E402
import source_snapshot  # noqa: E402


class DistributionTest(unittest.TestCase):
    def test_runtime_does_not_build_the_patched_service(self):
        docker = (MODULE / "Dockerfile").read_text(encoding="utf-8")
        inputs = docker.split(" AS studio-inputs\n")[1].split("FROM studio-inputs AS java-build")[0]
        self.assertNotIn("--from=source", inputs)
        self.assertIn("id=studio-runtime-central", inputs)
        self.assertIn("id=studio-legacy-agentscope", docker)
        runtime = docker.split("FROM java-runtime AS runtime\n")[1]
        self.assertNotIn("--from=java-build", runtime)
        self.assertIn("--from=runtime-build", runtime)
        self.assertIn("--from=runtime-notices", runtime)
        self.assertIn("--node-license", docker)
        self.assertIn("COPY LICENSE NOTICE THIRD_PARTY_NOTICES.md ./", docker)

    def test_patches_and_license_materials_match_locks(self):
        manifest = json.loads((MODULE / "components.lock.json").read_text(encoding="utf-8"))
        for item in manifest["patches"]:
            assemble.check_file(MODULE / item["file"], item["sha256"])
        for item in assemble.read_table(MODULE / "distribution/sources.tsv"):
            assemble.check_file(MODULE / "distribution/licenses" / item["file"], item["sha256"])

    def test_pi_fallback_license_matches_the_locked_sdk_release(self):
        lock = json.loads((MODULE / "pi-native/package-lock.json").read_text(encoding="utf-8"))
        versions = {item["version"] for path, item in lock["packages"].items()
                    if "node_modules/@earendil-works/pi-" in path}
        self.assertEqual(1, len(versions))
        license_url, = [row["source"] for row in assemble.read_table(MODULE / "distribution/sources.tsv")
                        if row["file"] == "pi.txt"]
        self.assertEqual(f"https://raw.githubusercontent.com/earendil-works/pi/v{versions.pop()}/LICENSE",
                         license_url)

    def test_reject_changed_extra_and_missing_jars(self):
        with tempfile.TemporaryDirectory() as tmp:
            base = Path(tmp)
            (base / assemble.CONTRACTS).touch()
            jar = base / "example.jar"
            jar.write_bytes(b"official")
            record = {"maven_path": "example.jar", "sha256": assemble.digest(jar),
                      "license": "Apache-2.0"}
            with patch.object(assemble, "read_table", return_value=[record]):
                self.assertEqual(1, assemble.check_java(base, set()))
                extra = base / "old.jar"
                extra.touch()
                with self.assertRaisesRegex(ValueError, "set differs"):
                    assemble.check_java(base, set())
                extra.unlink()
                jar.write_bytes(b"patched")
                with self.assertRaisesRegex(ValueError, "changed"):
                    assemble.check_java(base, set())
                jar.unlink()
                with self.assertRaisesRegex(ValueError, "set differs"):
                    assemble.check_java(base, set())

    def test_pi_rejects_missing_license_or_unlocked_dependency(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = Path(tmp)
            package = sdk / "node_modules/demo"
            package.mkdir(parents=True)
            meta = {"name": "demo", "license": "MIT", "version": "1", "integrity": "fixture"}
            (package / "package.json").write_text(json.dumps(meta))
            lock = {"packages": {"node_modules/demo": meta}}
            (sdk / "package-lock.json").write_text(json.dumps(lock))
            with self.assertRaisesRegex(ValueError, "Missing license"):
                assemble.check_npm(sdk, set())
            (package / "LICENSE").write_text("fixture")
            self.assertEqual(1, len(assemble.check_npm(sdk, set())))
            (package / "package.json").write_text(json.dumps(dict(meta, version="2")))
            with self.assertRaisesRegex(ValueError, "metadata"):
                assemble.check_npm(sdk, set())

    def test_snapshot_rejects_history_or_local_paths(self):
        for name, content, comment in [
            (".git/config", "ignored", b""), ("docs/test.md", "/Users/" + "private/project", b""),
            ("file", "text", b"commit"), ("../escape", "text", b""), ("fixture", b"\0test", b""),
        ]:
            with self.subTest(name=name), zipfile.ZipFile(io.BytesIO(), "w") as archive:
                archive.writestr(name, content)
                archive.comment = comment
                with self.assertRaisesRegex(ValueError, "Unsafe archive|private data|commit comment"):
                    source_snapshot.check_snapshot(archive)

    def test_snapshot_cli_uses_repository_release_checks(self):
        output = Path("output/example.zip")
        with patch.object(source_snapshot.release_source, "export", side_effect=ValueError("dirty")) as check:
            with self.assertRaisesRegex(ValueError, "dirty"):
                source_snapshot.export("HEAD", output)
            check.assert_called_once_with("HEAD", output)


if __name__ == "__main__":
    unittest.main()
