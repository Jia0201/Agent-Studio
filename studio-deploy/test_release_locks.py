"""Exercise both guest layouts without invoking package managers or building images."""
import csv
import io
import json
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import release_locks as locks

SRI = "sha512-" + "A" * 86 + "=="
PNPM = f"""lockfileVersion: '9.0'
packages:
  '@example/core@1.0.0':
    resolution: {{integrity: {SRI}}}
snapshots:
  '@example/core@1.0.0(peer@2.0.0)': {{}}
"""
NPM = json.dumps({"lockfileVersion": 3, "packages": {
    "": {"dependencies": {"app": "1.2.3"}},
    "node_modules/app": {"version": "1.2.3", "integrity": SRI},
    "node_modules/app/node_modules/@example/core": {"version": "1.0.0", "integrity": SRI},
    "node_modules/alias": {"name": "app", "version": "2.0.0", "integrity": SRI},
}})
UV = f"""version = 1
[[package]]
name = "demo-lib"
version = "1.2"
source = {{registry = "https://example.invalid/"}}
wheels = [
  {{url = "https://example.invalid/a.whl", hash = "sha256:{'a' * 64}"}},
  {{url = "https://example.invalid/b.whl", hash = "sha256:{'b' * 64}"}},
]
"""


class ReleaseLocksTest(unittest.TestCase):
    def setUp(self) -> None:
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.write("studio-web/pnpm-lock.yaml", PNPM)
        self.write("studio-mobile/pnpm-lock.yaml", PNPM)
        self.write("studio-contracts/package-lock.json", NPM)
        self.write("studio-agent-java/pi-native/package-lock.json", NPM)
        self.write("studio-sandbox/uv.lock", UV)
        self.write(f"{locks.GUEST}/requirements.txt", "Demo_Lib==1.2\n")
        self.write(locks.DOCKERFILE, "RUN npm install --omit=dev @demo/tool@3.2.1\n")

    def write(self, path: str, text: str) -> None:
        target = self.root / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")

    def add_guest_locks(self) -> None:
        self.write(f"{locks.GUEST}/package-lock.json", NPM)
        self.write(f"{locks.GUEST}/requirements.lock",
                   "demo-lib==1.2 \\\n    --hash=sha256:" + "a" * 64 + "\n"
                   "extra==2.0 --hash=sha256:" + "c" * 64 + "\n")

    def test_real_checkout(self) -> None:
        packages = locks.collect(locks.ROOT)
        sources = {path for paths in packages.values() for path in paths}
        self.assertTrue({"studio-web/pnpm-lock.yaml", "studio-mobile/pnpm-lock.yaml",
                         "studio-contracts/package-lock.json", "studio-agent-java/pi-native/package-lock.json",
                         "studio-sandbox/uv.lock"} <= sources)
        self.assertFalse(any(name in {"@agent-studio/contracts", "agent-studio-sandbox"}
                             for _, name, _ in packages))
        self.assertTrue(any(name == "exceljs" for _, name, _ in packages))
        self.assertTrue(any(name == "requests" for _, name, _ in packages))

    def test_legacy_direct_only(self) -> None:
        report = self.root / "output/locks.tsv"
        with patch.object(locks, "ROOT", self.root), patch("sys.argv", ["locks", str(report)]), \
                redirect_stdout(io.StringIO()) as stdout, redirect_stderr(io.StringIO()) as stderr:
            self.assertEqual(locks.main(), 0)
        self.assertIn("not build artifacts", stdout.getvalue())
        self.assertIn("direct pins only", stderr.getvalue())
        with report.open(encoding="utf-8", newline="") as stream:
            rows = {row["name"]: row for row in csv.DictReader(stream, delimiter="\t")}
        self.assertEqual(rows["@demo/tool"]["coverage"], "direct-only")
        self.assertEqual(rows["@demo/tool"]["modules"], locks.GUEST)
        self.assertEqual(rows["demo-lib"]["coverage"], "direct-only,lock")

    def test_locked_inputs_merge_nested_aliases_and_keep_versions(self) -> None:
        self.add_guest_locks()
        inventory = locks.collect(self.root)
        self.assertEqual(len(inventory[("npm", "@example/core", "1.0.0")]), 5)
        self.assertEqual(len(inventory[("PyPI", "demo-lib", "1.2")]), 2)
        self.assertIn(("PyPI", "extra", "2.0"), inventory)
        self.assertEqual({version for _, name, version in inventory if name == "app"}, {"1.2.3", "2.0.0"})
        self.assertFalse(any(paths & locks.DIRECT for paths in inventory.values()))

    def test_partial_guest_locks_or_missing_pin_fail(self) -> None:
        self.write(f"{locks.GUEST}/package-lock.json", NPM)
        with self.assertRaisesRegex(ValueError, "requirements.lock"):
            locks.collect(self.root)
        self.add_guest_locks()
        self.write(f"{locks.GUEST}/requirements.txt", "Demo_Lib==9.9")
        with self.assertRaisesRegex(ValueError, "missing from lock"):
            locks.collect(self.root)

    def test_missing_package_or_unsupported_resolution_fails(self) -> None:
        for bad in ("", PNPM.replace("packages:", "packages: {}"), PNPM.replace("integrity:", "url:"),
                    PNPM.replace("@1.0.0(", "@2.0.0(")):
            self.write("studio-web/pnpm-lock.yaml", bad)
            with self.assertRaisesRegex(ValueError, "studio-web/pnpm-lock.yaml"):
                locks.collect(self.root)

    def test_conflict_preserves_existing_report(self) -> None:
        self.write("studio-contracts/package-lock.json", NPM.replace(SRI, SRI.replace("A", "B", 1)))
        self.write("output/locks.tsv", "previous")
        report = self.root / "output/locks.tsv"
        with patch.object(locks, "ROOT", self.root), patch("sys.argv", ["locks", str(report)]), \
                redirect_stderr(io.StringIO()) as stderr:
            self.assertEqual(locks.main(), 1)
        self.assertIn("integrity conflict: @example/core@1.0.0", stderr.getvalue())
        self.assertEqual(report.read_text(encoding="utf-8"), "previous")

    def test_only_same_wheel_name_conflicts(self) -> None:
        self.write("studio-sandbox/uv.lock", UV.replace("b.whl", "a.whl"))
        with self.assertRaisesRegex(ValueError, "integrity conflict"):
            locks.collect(self.root)

    def test_unsupported_legacy_command_rejected(self) -> None:
        self.write(locks.DOCKERFILE, "RUN npm install demo@1.0.0 && another-command")
        with self.assertRaisesRegex(ValueError, "Dockerfile.program"):
            locks.collect(self.root)
