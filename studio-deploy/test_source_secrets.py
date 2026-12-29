from contextlib import redirect_stdout
import io
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from check_source_secrets import findings, private_file, scan, staged_paths
from preview_environment import database_settings


class PublicationGuardTest(unittest.TestCase):
    def test_staged_scan_checks_the_index_and_never_prints_the_secret(self):
        # Git hooks can export an index and work tree belonging to the caller.
        environment = {k: v for k, v in os.environ.items() if not k.startswith("GIT_")}
        with TemporaryDirectory() as temp, patch.dict(os.environ, environment, clear=True):
            root = Path(temp)
            marker = "sk-" + "N" * 32
            path = root / "example config.txt"
            subprocess.run(["git", "init", "-q"], cwd=root, check=True)
            path.write_text(marker)
            subprocess.run(["git", "add", "--", path.name], cwd=root, check=True)
            path.write_text("sanitized working copy")
            output = io.StringIO()
            with redirect_stdout(output):
                self.assertEqual(1, scan(root, staged_paths(root), staged=True))
                self.assertEqual(0, scan(root, [Path(path.name)]))
            self.assertIn("example config.txt:1 provider-token", output.getvalue())
            self.assertNotIn(marker, output.getvalue())

    def test_private_names_are_reported_without_reading_the_file(self):
        for name in ("credentials.KEY", "test.env.private", ".env.local", "principals.json", "id_ed25519",
                     "preview-sandbox.env", "preview-runtime-identity.json", "preview-isolated-integration.json",
                     "preview-native-integration.json"):
            self.assertTrue(private_file(Path(name)))
        for name in ("production.env", ".env.example", "src/example.ts"):
            self.assertFalse(private_file(Path(name)))

    def test_environment_values_and_agent_keys(self):
        value = b"export MODEL_API_KEY = '" + b"A!%q" * 8 + b"' # comment\r\n"
        self.assertIn(("inline-env-secret", 1), list(findings(value)))
        self.assertEqual([], list(findings(b'MODEL_API_KEY="$INJECTED_ENV"')))
        self.assertIn(("studio-access-token", 1), list(findings(b"asv2_" + b"x" * 43)))

    def test_reports_only_locations(self):
        marker = b"sk-" + b"Q" * 32
        fixture = b'{}\n{"apiKey":"' + marker + b'"}'
        result = list(findings(fixture, "tests/new.py"))
        self.assertIn(("provider-token", 2), result)
        self.assertIn(("literal-credential", 2), result)
        self.assertNotIn(marker.decode(), str(result))
        self.assertIn(("private-key", 1), list(findings(b"-----BEGIN " + b"PRIVATE KEY-----")))
        self.assertEqual([], list(findings(b'{"credentialRef":"platform-version"}')))

    def test_database_settings_do_not_require_a_password_file(self):
        path = "/agent_studio_v2_test"
        meta = {"mysqlUrl": "jdbc:mysql://localhost/agent_studio_test",
                "postgresUrl": "jdbc:postgresql://localhost" + path}
        with self.assertRaises(ValueError):
            database_settings(meta, {}, {"platform"})
        env = {"STUDIO_TEST_MYSQL_USER": "fixture",
               "STUDIO_TEST_MYSQL_PASSWORD": "temporary",
               "STUDIO_TEST_POSTGRES_PASSWORD": "unused"}
        db = database_settings(meta, env, {"platform"})
        self.assertEqual(db["mysqlPassword"], "temporary")
        self.assertNotIn("mysqlPassword", meta)
        self.assertNotIn("postgresPassword", db)
        with self.assertRaises(ValueError):
            database_settings(dict(meta, mysqlUrl="jdbc:mysql://localhost/other"), env, {"platform"})
