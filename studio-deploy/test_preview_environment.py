"""Synthetic inputs only. No developer credentials, database or running service required."""

import json
import tempfile
import unittest
from pathlib import Path

from local_stack import write_web_identity
from preview_environment import component_environment


class PreviewEnvironmentTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.state = Path(workspace.name)
        self.identity = {
            key: f"test-{key}"
            for key in (
                "modelResourceToken",
                "platformToken",
                "mcpPlatformToken",
                "internal",
                "bootstrapPassword",
                "vault",
                "jwt",
            )
        }
        self.db = {
            "postgresUrl": "jdbc:postgresql://localhost/agent_studio_v2_test?sslmode=prefer",
            "postgresUser": "pg",
            "postgresPassword": "pg-example",
            "mysqlUrl": "jdbc:mysql://localhost/agent_studio_test?serverTimezone=UTC",
            "mysqlUser": "mysql",
            "mysqlPassword": "mysql-example",
        }

    def component(self, name, initialize=False):
        inherited = {
            "PATH": "/bin",
            "UNRELATED_TOKEN": "ignored",
            "STUDIO_ENV": "production",
            "STUDIO_FIXED_TEAM_ENABLED": "true",
            "STUDIO_EXECUTION_STRATEGIES_ENABLED": "true",
            "STUDIO_CONFIRM_TEAM_DELEGATION": "true",
            "STUDIO_SNOWFLAKE_NODE": "7",
            "STUDIO_MYSQL_NETWORK_INTERFACE": "en0",
            "STUDIO_MYSQL_PASSWORD": "ignored",
            "STUDIO_PLATFORM_BIND_ADDRESS": "0.0.0.0",
            "VITE_STUDIO_H5_URL": "https://untrusted.invalid/",
            "VITE_STUDIO_PARENT_ORIGINS": "https://untrusted.invalid",
            "BUILDER_JPA_DDL_AUTO": "update",
            "STUDIO_TRUSTED_MCP_ORIGIN": "https://unrelated.invalid",
        }
        return component_environment(
            name,
            inherited,
            root=self.state,
            state=self.state,
            identity=self.identity,
            db=self.db,
            java_home="/jdk",
            initialize_schema=initialize,
        )

    def test_local_responses_approval_is_optional_and_exact(self):
        key = "STUDIO_MODEL_ALLOWED_ENDPOINTS"
        fixture = "http://127.0.0.1:18107/v1"
        self.assertEqual(self.component("data")[key], fixture)
        approval = self.state / "openai-responses.endpoint"
        url = "https://api.openai.com/v1/responses"
        approval.write_text(url + "\n")
        self.assertEqual(self.component("data")[key], fixture + "," + url)
        for role in ("platform", "scheduler", "web", "gateway", "control"):
            self.assertNotIn(key, self.component(role))
        for other in (url + "/other", url + ",http://localhost", "https://example.com/v1/responses"):
            approval.write_text(other)
            with self.assertRaises(ValueError):
                self.component("data")

    def test_secrets_only_reach_consumers(self):
        roles = {
            "platform",
            "control",
            "data",
            "scheduler",
            "gateway",
            "mcp",
            "web",
            "mobile",
            "fixtures",
        }
        assignments = {
            "STUDIO_MYSQL_PASSWORD": {"platform"},
            "STUDIO_FIXED_TEAM_ENABLED": {"platform"},
            "STUDIO_EXECUTION_STRATEGIES_ENABLED": {"platform"},
            "STUDIO_CONFIRM_TEAM_DELEGATION": {"platform"},
            "STUDIO_SNOWFLAKE_NODE": {"platform"},
            "STUDIO_MYSQL_NETWORK_INTERFACE": {"platform"},
            "STUDIO_MCP_PLATFORM_TOKEN": {"platform"},
            "STUDIO_PLATFORM_RESOURCE_TOKEN": {"platform", "data"},
            "STUDIO_MCP_CONFIG_FILE": {"mcp"},
            "STUDIO_LOCAL_IDENTITY_FILE": {"web"},
            "VITE_STUDIO_H5_URL": {"web"},
            "VITE_STUDIO_PARENT_ORIGINS": {"mobile"},
            "BUILDER_DB_PASSWORD": {"data", "scheduler"},
            "BUILDER_VAULT_MASTER_KEY": {"data", "control"},
            "BUILDER_INTERNAL_TOKEN": {"data", "control", "scheduler"},
            "AISTIO_BOOTSTRAP_PASSWORD": {"control"},
            "AISTIO_PRODUCT_DSN": {"control"},
            "UNRELATED_TOKEN": set(),
            "STUDIO_TRUSTED_MCP_ORIGIN": set(),
        }
        for role in roles:
            env = self.component(role)
            with self.subTest(role=role):
                self.assertNotIn("ignored", env.values())
                self.assertEqual(env["PATH"], "/bin")
                for key, owners in assignments.items():
                    self.assertEqual(key in env, role in owners, key)
                if role not in {"web", "mobile", "fixtures"}:
                    self.assertEqual(env["STUDIO_ENV"], "test")
        self.assertEqual(self.component("platform")["STUDIO_PLATFORM_BIND_ADDRESS"], "127.0.0.1")
        self.assertEqual(self.component("data")["STUDIO_PLATFORM_RESOURCE_URL"], "http://127.0.0.1:18100")
        self.assertEqual(self.component("data")["BUILDER_DATA_PORT"], "18102")
        self.assertEqual(self.component("data")["BUILDER_JPA_DDL_AUTO"], "validate")
        self.assertEqual(self.component("data", True)["BUILDER_JPA_DDL_AUTO"], "update")
        self.assertEqual(self.component("scheduler", True)["BUILDER_JPA_DDL_AUTO"], "validate")

    def test_h5_preview_matches_frame_policy_and_platform_audience(self):
        web = self.component("web")
        mobile = self.component("mobile")
        platform = self.component("platform")
        self.assertEqual(web["VITE_STUDIO_H5_URL"], "http://127.0.0.1:5181/")
        self.assertEqual(mobile["VITE_STUDIO_PARENT_ORIGINS"], "http://127.0.0.1:5180")
        origin = web["VITE_STUDIO_H5_URL"].removesuffix("/")
        self.assertEqual(origin, platform["STUDIO_MOBILE_AUDIENCE_ORIGINS"])
        self.assertEqual(origin, platform["STUDIO_MOBILE_PUBLIC_BASE_URL"])

    def test_web_identity_is_minimal_and_replaced_on_rotation(self):
        for value in ["old", "new"]:
            self.identity["platformToken"] = value
            write_web_identity(self.state, self.identity)
            file = Path(self.component("web")["STUDIO_LOCAL_IDENTITY_FILE"])
            self.assertEqual(json.loads(file.read_text()), {"platformToken": value})
            self.assertEqual(file.stat().st_mode & 0o777, 0o600)

    def test_no_fallback_to_other_databases_or_components(self):
        self.db["mysqlUrl"] = "jdbc:mysql://localhost/other?ignored=/agent_studio_test?"
        with self.assertRaises(ValueError):
            self.component("platform")
        with self.assertRaises(ValueError):
            self.component("unsupported")

    def test_archived_mysql_and_model_file_fallback_are_not_launch_options(self):
        for role in ("platform", "data"):
            env = self.component(role)
            self.assertNotIn("STUDIO_MODEL_PIN_DIRECTORY", env)
            self.assertNotIn("STUDIO_MYSQL_SCHEMA", env)
            self.assertNotIn("STUDIO_MYSQL_LOGIN_V1", env)
        self.assertEqual(self.db["mysqlUrl"], self.component("platform")["STUDIO_MYSQL_URL"])
        self.db["mysqlUrl"] = self.db["postgresUrl"].replace("jdbc:postgresql:", "jdbc:mysql:")
        with self.assertRaises(ValueError):
            self.component("platform")
