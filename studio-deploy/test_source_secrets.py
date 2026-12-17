from pathlib import Path
import unittest

from check_source_secrets import findings, private_file
from preview_environment import database_settings


class PublicationGuardTest(unittest.TestCase):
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
