"""Synthetic inputs only. No developer credentials, database or running service required."""

import hashlib
import json
import secrets
import tempfile
import unittest
from pathlib import Path

from local_stack import write_web_identity
from preview_environment import check_persistent_identities, component_environment, persistent_preview_environment
from run_backend import service_environment


class PersistentPreviewTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.state = Path(directory.name)
        self.values = {
            "STUDIO_OBS_DB_URL": "jdbc:mysql://localhost/studio_obs_test?sslMode=VERIFY_IDENTITY",
            "STUDIO_OBS_DB_USER": "observer",
            "STUDIO_OBS_DB_PASSWORD": "fixture",
            "STUDIO_OBS_NODE_ID": "201",
            "STUDIO_EVAL_DB_URL": "jdbc:mysql://localhost:3306/studio_eval_test?sslMode=REQUIRED",
            "STUDIO_EVAL_DB_USER": "evaluator",
            "STUDIO_EVAL_DB_PASSWORD": "fixture",
            "STUDIO_SNOWFLAKE_NODE": "202",
        }

    def env(self, name, values):
        return persistent_preview_environment(name, values, state=self.state, java_home="/jdk")

    def test_never_auto_init_or_forward_another_database(self):
        obs = self.env("observability", self.values | {"STUDIO_OBS_AUTO_INIT_SCHEMA": "true"})
        evaluation = self.env("eval", self.values | {"STUDIO_EVAL_DB_AUTO_INIT": "true"})
        self.assertEqual(obs["STUDIO_OBS_DB_URL"], self.values["STUDIO_OBS_DB_URL"])
        self.assertEqual(evaluation["STUDIO_EVAL_DB_URL"], self.values["STUDIO_EVAL_DB_URL"])
        self.assertEqual(obs["STUDIO_OBS_AUTO_INIT_SCHEMA"], "false")
        self.assertEqual(obs["STUDIO_OBS_VERIFY_SCHEMA"], "true")
        self.assertNotIn("STUDIO_EVAL_DB_AUTO_INIT", evaluation)
        self.assertNotIn("STUDIO_OBS_DB_PASSWORD", evaluation)
        self.assertNotIn("STUDIO_EVAL_DB_PASSWORD", obs)

    def test_eval_port_override_and_validation(self):
        self.assertEqual(self.env("eval", self.values | {"STUDIO_EVAL_PORT": "29988"})["STUDIO_EVAL_PORT"], "29988")
        for invalid in ("-1", "0", "65536", "123/another", "01"):
            with self.assertRaisesRegex(ValueError, "STUDIO_EVAL_PORT"):
                self.env("eval", self.values | {"STUDIO_EVAL_PORT": invalid})

    def test_workspace_turn_key_is_separate_and_never_given_to_eval(self):
        key = "STUDIO_OBS_TURN_SECRET"
        proxy, turn = secrets.token_urlsafe(40), secrets.token_urlsafe(40)
        settings = self.values | {"STUDIO_OBS_PROXY_SECRET": proxy}
        self.assertNotIn(key, self.env("observability", settings))
        path = self.state / "preview-obs-turn.env"
        path.write_text(f"{key}={turn}\n")
        path.chmod(0o600)
        obs = self.env("observability", settings)
        self.assertEqual(obs[key], turn)
        self.assertEqual(obs["STUDIO_OBS_CAPTURE_CONTENT"], "false")
        self.assertNotIn(key, self.env("eval", settings | {key: turn}))
        self.assertNotIn(key, service_environment("eval", settings | {key: turn}))
        with self.assertRaises(ValueError):
            check_persistent_identities({"observability": obs, "platform": {key: proxy}})
        path.write_text(f"{key}={proxy}\n")
        with self.assertRaises(ValueError):
            self.env("observability", settings)
        path.chmod(0o644)
        with self.assertRaises(ValueError):
            self.env("observability", settings)

    def test_missing_or_misrouted_credentials_do_not_fall_back(self):
        for name in ("observability", "eval"):
            with self.assertRaises(ValueError):
                self.env(name, {})
        for invalid in ("jdbc:h2:mem:test", self.values["STUDIO_EVAL_DB_URL"],
                        "jdbc:mysql://localhost/agent_studio_test?sslMode=REQUIRED",
                        "jdbc:mysql://localhost/studio_obs_test?sslMode=DISABLED"):
            with self.assertRaises(ValueError):
                self.env("observability", self.values | {"STUDIO_OBS_DB_URL": invalid})
        with self.assertRaises(ValueError):
            self.env("eval", self.values | {"STUDIO_SNOWFLAKE_NODE": "0"})

    def test_private_file_permissions_and_role_filtering(self):
        path = self.state / "preview-eval.env"
        path.write_text("".join(f"{k}={v}\n" for k, v in self.values.items()))
        path.chmod(0o644)
        with self.assertRaises(ValueError):
            self.env("eval", {})
        path.chmod(0o600)
        env = self.env("eval", {})
        self.assertEqual(env["STUDIO_EVAL_DB_USER"], "evaluator")
        self.assertNotIn("STUDIO_OBS_DB_PASSWORD", env)

    def test_signed_trace_reads_and_evaluation_trust_are_checked_before_launch(self):
        secret = secrets.token_urlsafe(40)
        token = secrets.token_urlsafe(40)
        digest = hashlib.sha256(token.encode()).hexdigest()
        settings = self.values | {"STUDIO_OBS_PROXY_SECRET": secret, "STUDIO_EVAL_AUTH_TOKEN_SHA256": digest}
        services = {role: self.env(role, settings) for role in ("observability", "eval")}
        self.assertEqual(services["eval"]["STUDIO_OBS_PROXY_SECRET"], secret)
        self.assertNotIn("STUDIO_EVAL_AUTH_TOKEN_SHA256", services["observability"])
        services["platform"] = {"STUDIO_EVAL_SERVICE_TOKEN": token, "STUDIO_OBS_PROXY_SECRET": secret}
        check_persistent_identities(services)
        for key in ("STUDIO_OBS_PROXY_SECRET", "STUDIO_EVAL_SERVICE_TOKEN"):
            invalid = services["platform"] | {key: secrets.token_urlsafe(40)}
            with self.assertRaises(ValueError):
                check_persistent_identities(services | {"platform": invalid})

    def test_service_accounts_and_nodes_are_distinct(self):
        for name, key in (("eval", "STUDIO_EVAL_DB_USER"), ("observability", "STUDIO_OBS_DB_USER")):
            for invalid in ("ROOT", "sa", "user@other"):
                with self.assertRaises(ValueError):
                    self.env(name, self.values | {key: invalid})
        pair = {n: self.env(n, self.values) for n in ("observability", "eval")}
        check_persistent_identities(pair)
        with self.assertRaises(ValueError):
            check_persistent_identities(pair | {"platform": {"STUDIO_SNOWFLAKE_NODE": "202"}})
        for key, val in (("STUDIO_EVAL_DB_USER", "observer"), ("STUDIO_SNOWFLAKE_NODE", "201")):
            with self.assertRaises(ValueError):
                check_persistent_identities(pair | {"eval": pair["eval"] | {key: val}})


class PreviewEnvironmentTest(unittest.TestCase):
    def setUp(self):
        workspace = tempfile.TemporaryDirectory()
        self.addCleanup(workspace.cleanup)
        self.state = Path(workspace.name)
        self.identity = {
            key: secrets.token_urlsafe(48)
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

    def component(self, name, initialize=False, *, mysql_interface="en0", mysql_compression=None, overrides=None):
        inherited = {
            "PATH": "/bin",
            "UNRELATED_TOKEN": "ignored",
            "STUDIO_ENV": "production",
            "STUDIO_FIXED_TEAM_ENABLED": "true",
            "STUDIO_EXECUTION_STRATEGIES_ENABLED": "true",
            "STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED": "true",
            "STUDIO_CONFIRM_TEAM_DELEGATION": "true",
            "STUDIO_SNOWFLAKE_NODE": "7",
            "STUDIO_ASSET_OCR_NODE": "/opt/node/bin/node",
            "STUDIO_ASSET_OCR_MODULES": "/opt/studio/node_modules",
            "STUDIO_MYSQL_PASSWORD": "ignored",
            "STUDIO_PLATFORM_BIND_ADDRESS": "0.0.0.0",
            "VITE_STUDIO_H5_URL": "https://untrusted.invalid/",
            "VITE_STUDIO_PARENT_ORIGINS": "https://untrusted.invalid",
            "BUILDER_JPA_DDL_AUTO": "update",
            "STUDIO_TRUSTED_MCP_ORIGIN": "https://unrelated.invalid",
        }
        inherited.update(overrides or {})
        if mysql_interface is not None:
            inherited["STUDIO_MYSQL_NETWORK_INTERFACE"] = mysql_interface
        if mysql_compression is not None:
            inherited["STUDIO_MYSQL_WIRE_COMPRESSION"] = mysql_compression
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

    def test_mysql_interface_is_optional_private_and_overridable_only_for_platform(self):
        key = "STUDIO_MYSQL_NETWORK_INTERFACE"
        self.assertNotIn(key, self.component("platform", mysql_interface=None))
        path = self.state / "preview-platform.env"
        path.write_text(f"{key}=en1\n")
        path.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "Unsafe preview configuration"):
            self.component("platform", mysql_interface=None)
        path.chmod(0o600)
        self.assertEqual(self.component("platform", mysql_interface=None)[key], "en1")
        for name in ("eth0.10", "br-123456789abc"):
            self.assertEqual(self.component("platform", mysql_interface=name)[key], name)
        for name in ("web", "mobile", "mcp", "fixtures", "control", "data", "scheduler", "gateway"):
            self.assertNotIn(key, self.component(name, mysql_interface=None))

    def test_mysql_interface_rejects_invalid_file_and_process_values(self):
        key = "STUDIO_MYSQL_NETWORK_INTERFACE"
        path = self.state / "preview-platform.env"
        path.touch(mode=0o600)
        for value in ("", " en0", "en0 ", "en/0", "../en0", "127.0.0.1", "en0;id", "en０", "a" * 16):
            with self.subTest(value=value):
                path.write_text(f"{key}={value}\n")
                with self.assertRaisesRegex(ValueError, key):
                    self.component("platform", mysql_interface=None)
                path.write_text(f"{key}=en0\n")
                with self.assertRaisesRegex(ValueError, key):
                    self.component("platform", mysql_interface=value)

    def test_mysql_wire_compression_is_private_optional_and_overridable(self):
        key = "STUDIO_MYSQL_WIRE_COMPRESSION"
        self.assertNotIn(key, self.component("platform"))
        self.assertEqual(self.component("platform", mysql_compression="true")[key], "true")
        path = self.state / "preview-platform.env"
        path.write_text(f"{key}=true\nSTUDIO_MYSQL_NETWORK_INTERFACE=en1\n")
        path.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "Unsafe preview configuration"):
            self.component("platform")
        path.chmod(0o600)
        env = self.component("platform", mysql_interface=None)
        self.assertEqual(env[key], "true")
        self.assertEqual(env["STUDIO_MYSQL_NETWORK_INTERFACE"], "en1")
        self.assertEqual(env["STUDIO_MYSQL_URL"], self.db["mysqlUrl"])
        self.assertEqual(self.component("platform", mysql_compression="false")[key], "false")
        for name in ("web", "mobile", "mcp", "fixtures", "control", "data", "scheduler", "gateway"):
            self.assertNotIn(key, self.component(name, mysql_compression="true"))

    def test_mysql_wire_compression_rejects_invalid_file_and_process_values(self):
        key = "STUDIO_MYSQL_WIRE_COMPRESSION"
        path = self.state / "preview-platform.env"
        path.touch(mode=0o600)
        for value in ("", "TRUE", "1", " true", "false "):
            with self.subTest(value=value):
                path.write_text(f"{key}={value}\n")
                with self.assertRaisesRegex(ValueError, key):
                    self.component("platform")
                path.write_text(f"{key}=false\n")
                with self.assertRaisesRegex(ValueError, key):
                    self.component("platform", mysql_compression=value)

    def test_knowledge_peer_and_link_are_disjoint_from_other_services(self):
        url, key = "STUDIO_KNOWLEDGE_ES_URL", "STUDIO_KNOWLEDGE_ES_API_KEY"
        token = "STUDIO_KNOWLEDGE_SERVICE_TOKEN"
        settings = {url: "https://search.invalid", key: secrets.token_urlsafe(40),
                    token: secrets.token_urlsafe(40), "STUDIO_KNOWLEDGE_PORT": "28941"}
        platform = self.component("platform", overrides=settings)
        self.assertTrue({url, key}.isdisjoint(platform))
        self.assertEqual(platform["STUDIO_KNOWLEDGE_URL"], "http://127.0.0.1:28941")
        knowledge = self.component("knowledge", overrides=settings | {
            "STUDIO_PLATFORM_RESOURCE_URL": "https://untrusted.invalid",
            "STUDIO_KNOWLEDGE_BIND": "0.0.0.0",
        })
        self.assertEqual(knowledge["STUDIO_PLATFORM_RESOURCE_URL"], "http://127.0.0.1:18100")
        self.assertEqual(knowledge["STUDIO_KNOWLEDGE_BIND"], "127.0.0.1")
        self.assertTrue(all(knowledge[k] == v for k, v in settings.items()))
        check_persistent_identities({"knowledge": knowledge, "platform": platform})
        with self.assertRaisesRegex(ValueError, "link mismatch"):
            check_persistent_identities({"knowledge": knowledge | {token: secrets.token_urlsafe(40)},
                                         "platform": platform})
        path = self.state / "preview-knowledge.env"
        path.write_text(f"{url}={settings[url]}\n{key}={settings[key]}\n")
        path.chmod(0o600)
        link = self.state / "preview-knowledge-link.env"
        link.write_text(f"{token}={settings[token]}\n")
        link.chmod(0o600)
        self.assertIn(key, set(self.component("knowledge")))
        self.assertNotIn(key, set(self.component("knowledge", overrides={url: "https://other.invalid"})))
        self.assertNotIn(key, set(self.component("platform")))
        for name in ("web", "mobile", "mcp", "fixtures", "control", "data", "scheduler", "gateway"):
            self.assertTrue(settings.keys().isdisjoint(self.component(name, overrides=settings)))
        link.chmod(0o644)
        for name in ("platform", "knowledge"):
            with self.assertRaisesRegex(ValueError, "Unsafe preview configuration"):
                self.component(name)

    def test_knowledge_never_uses_es_from_the_platform_or_invalid_ports(self):
        with self.assertRaisesRegex(ValueError, "Missing knowledge"):
            self.component("knowledge")
        for value in ("0", "65536", "18119/other", "-1"):
            with self.assertRaisesRegex(ValueError, "STUDIO_KNOWLEDGE_PORT"):
                self.component("knowledge", overrides={"STUDIO_KNOWLEDGE_PORT": value,
                               "STUDIO_KNOWLEDGE_SERVICE_TOKEN": secrets.token_urlsafe(40)})
        path = self.state / "preview-platform.env"
        path.write_text("STUDIO_KNOWLEDGE_ES_URL=https://search.invalid\n")
        path.chmod(0o600)
        with self.assertRaisesRegex(ValueError, "Unknown private preview platform link"):
            self.component("platform")

    def test_platform_links_are_private_and_use_fixed_local_destinations(self):
        self.assertEqual(self.component("platform")["STUDIO_OBS_PROXY_ENABLED"], "false")
        path = self.state / "preview-platform.env"
        path.write_text("STUDIO_OBS_PROXY_SECRET=" + secrets.token_urlsafe(40)
                        + "\nSTUDIO_EVAL_SERVICE_TOKEN=" + secrets.token_urlsafe(40) + "\n")
        path.chmod(0o600)
        platform = self.component("platform")
        self.assertEqual(platform["STUDIO_OBS_URL"], "http://127.0.0.1:18116")
        self.assertNotIn("STUDIO_EVAL_URL", platform)
        self.assertTrue(platform["STUDIO_EVAL_PORT"].isdecimal())
        self.assertEqual(platform["STUDIO_EVAL_PROXY_ENABLED"], "true")
        self.assertEqual(platform["STUDIO_OBS_PROXY_ENABLED"], "true")
        self.assertEqual(platform["STUDIO_OBS_RUN_EXPORT_ENABLED"], "false")
        for name in ("web", "mobile", "mcp", "fixtures", "control", "data", "scheduler", "gateway"):
            env = self.component(name)
            self.assertNotIn("STUDIO_EVAL_SERVICE_TOKEN", env)
            self.assertNotIn("STUDIO_OBS_PROXY_SECRET", env)
        with path.open("a") as file:
            file.write("STUDIO_EVAL_URL=https://untrusted.invalid/\n")
        with self.assertRaises(ValueError):
            self.component("platform")

    def test_export_needs_a_private_workspace_binding_file(self):
        links = self.state / "preview-platform.env"
        bindings = self.state / "preview-obs-ingest.json"
        links.write_text("STUDIO_OBS_PROXY_SECRET=" + secrets.token_urlsafe(40)
                         + "\nSTUDIO_OBS_INGEST_FILE=" + str(bindings) + "\n")
        links.chmod(0o600)
        bindings.write_text("[]")
        bindings.chmod(0o644)
        with self.assertRaises(ValueError):
            self.component("platform")
        bindings.chmod(0o600)
        self.assertEqual(self.component("platform")["STUDIO_OBS_RUN_EXPORT_ENABLED"], "true")
        key = "STUDIO_OBS_TURN_SECRET"
        path = self.state / "preview-obs-turn.env"
        turn = secrets.token_urlsafe(40)
        path.write_text(f"{key}={turn}\n")
        path.chmod(0o600)
        self.assertEqual(self.component("platform")[key], turn)
        for service in ("web", "mobile", "mcp", "control", "gateway"):
            self.assertNotIn(key, self.component(service))
        self.assertNotIn("STUDIO_OBS_INGEST_FILE", self.component("web"))
        self.assertNotIn("STUDIO_OBS_INGEST_FILE", self.component("mobile"))

    def test_local_responses_approval_is_optional_and_exact(self):
        key = "STUDIO_MODEL_ALLOWED_ENDPOINTS"
        fixture = "http://127.0.0.1:18107/v1"
        # Only the runtime and platform model gateway may use this proxy DNS exception.
        deepseek = self.state / "deepseek-chat.endpoint"
        deepseek.write_text("https://api.deepseek.com/chat/completions\n")
        deepseek.chmod(0o600)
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
            "STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED": {"platform"},
            "STUDIO_CONFIRM_TEAM_DELEGATION": {"platform"},
            "STUDIO_SNOWFLAKE_NODE": {"platform"},
            "STUDIO_MYSQL_NETWORK_INTERFACE": {"platform"},
            "STUDIO_ASSET_OCR_NODE": {"platform"},
            "STUDIO_ASSET_OCR_MODULES": {"platform"},
            "STUDIO_MCP_PLATFORM_TOKEN": {"platform"},
            "STUDIO_PLATFORM_RESOURCE_TOKEN": {"platform"},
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
