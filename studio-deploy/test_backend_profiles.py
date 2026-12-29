import io
import json
import os
import secrets
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from run_backend import (
    CONFIG, MODE, NATIVE_FILE, NATIVE_KEYS, NATIVE_ORIGINS, NATIVE_RESOURCE, SANDBOX_KEYS,
    SESSION_NODE, SCRIPTS, SCRIPT_CALLER_KEY, environment, main,
)


class ProfilesTest(unittest.TestCase):
    def test_knowledge_peer_is_atomic_and_knowledge_only(self):
        url, key, ca = ("STUDIO_KNOWLEDGE_ES_" + suffix for suffix in ("URL", "API_KEY", "CA_FILE"))
        unknown = "STUDIO_KNOWLEDGE_ES_ADMIN_TOKEN"
        supplied = {url: "https://search.invalid", key: secrets.token_urlsafe(40), ca: "/test/ca.pem"}
        for role in CONFIG:
            with self.subTest(role=role):
                env = environment(role, "test", None, supplied | {MODE: "off", unknown: secrets.token_urlsafe(40)})
                self.assertNotIn(unknown, env)
                self.assertEqual(set(env) & set(supplied), set(supplied) if role == "knowledge" else set())
        with tempfile.TemporaryDirectory() as temp:
            private = Path(temp) / "knowledge.env"
            private.write_text("".join(f"{k}={v}\n" for k, v in supplied.items()))
            for override in ({url: "https://other.invalid"}, {ca: "/test/other.pem"}):
                env = environment("knowledge", "test", private, {MODE: "off"} | override)
                self.assertNotIn(key, env)

    def test_knowledge_link_is_private_and_does_not_grant_other_service_credentials(self):
        shared = {"STUDIO_KNOWLEDGE_PORT", "STUDIO_KNOWLEDGE_SERVICE_TOKEN"}
        platform = {"STUDIO_KNOWLEDGE_BUCKET", "STUDIO_KNOWLEDGE_URL", "STUDIO_KNOWLEDGE_TRUSTED_CALLBACK_ADDRESSES",
                    "STUDIO_KNOWLEDGE_CONNECT_TIMEOUT_MS", "STUDIO_KNOWLEDGE_PROXY_TIMEOUT_MS"}
        knowledge = {"STUDIO_PLATFORM_RESOURCE_URL", "STUDIO_KNOWLEDGE_BIND", "STUDIO_KNOWLEDGE_WORKERS",
                     "STUDIO_KNOWLEDGE_QUEUE", "STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS"}
        foreign = {"STUDIO_MYSQL_PASSWORD", "STUDIO_EVAL_DB_PASSWORD", "STUDIO_MODEL_GATEWAY_TOKEN",
                   "STUDIO_RESOURCE_KEY_FILE", "STUDIO_PLATFORM_RESOURCE_TOKEN", "STUDIO_ASSET_CONFIG_FILE",
                   "STUDIO_KNOWLEDGE_UNRECOGNIZED", "STUDIO_MCP_PLATFORM_TOKEN", "BUILDER_VAULT_MASTER_KEY",
                   "AWS_SECRET_ACCESS_KEY", "STUDIO_RUNTIME_SECRETS_DIR", "HTTP_PROXY"}
        settings = {k: secrets.token_urlsafe(40) for k in shared | knowledge | foreign | platform}
        settings["STUDIO_KNOWLEDGE_PORT"] = "29741"
        for role in CONFIG:
            keys = set(environment(role, "test", None, settings | {MODE: "off"}))
            self.assertEqual(keys & shared, shared if role in {"platform", "knowledge"} else set())
            self.assertEqual(platform & keys, platform if role == "platform" else set())
            if role == "knowledge":
                self.assertEqual(keys & settings.keys(), shared | knowledge)
        for invalid in ("", "short", "!" * 48, settings["STUDIO_PLATFORM_RESOURCE_TOKEN"]):
            with self.assertRaises(ValueError):
                environment("knowledge", "test", None, settings | {"STUDIO_KNOWLEDGE_SERVICE_TOKEN": invalid})

    def test_every_backend_loads_its_selected_profile(self):
        for service in CONFIG:
            for profile in ("development", "test", "production"):
                with self.subTest(service=service, profile=profile):
                    self.assertEqual(environment(service, profile, None, {MODE: "off"})["STUDIO_ENV"], profile)
        with self.assertRaises(ValueError):
            environment("mcp", "../other", None, {})

    def test_deployment_overrides_file_and_file_overrides_profile(self):
        with tempfile.TemporaryDirectory() as temp:
            private = Path(temp) / "config"
            private.write_text("STUDIO_MCP_PORT=22105\nCUSTOM=a=b\n")
            result = environment("mcp", "test", private, {"CUSTOM": "injected"})
            self.assertEqual(result["CUSTOM"], "injected")
            self.assertEqual(result["STUDIO_MCP_PORT"], "22105")
            self.assertEqual(result["STUDIO_MCP_BIND_ADDRESS"], "127.0.0.1")
            self.assertEqual(environment("mcp", "test", private, {})["CUSTOM"], "a=b")

    @unittest.skipUnless(os.name == "posix", "POSIX file permissions")
    def test_production_env_file_requires_owner_only_permissions(self):
        with tempfile.TemporaryDirectory() as temp:
            private = Path(temp) / "private.env"
            private.write_text("UVICORN_PORT=28092\nUVICORN_HOST=127.0.0.1\n")
            for mode in (0o400, 0o600):
                private.chmod(mode)
                settings = environment("sandbox", "production", private, {"UVICORN_PORT": "38092"})
                self.assertEqual(settings["UVICORN_PORT"], "38092")
                self.assertEqual(settings["UVICORN_HOST"], "127.0.0.1")
            with patch("run_backend.os.geteuid", return_value=private.stat().st_uid + 1):
                with self.assertRaisesRegex(ValueError, "production --env-file"):
                    environment("sandbox", "production", private, {})
            for mode in (0o640, 0o644, 0o700):
                private.chmod(mode)
                with self.subTest(mode=mode), self.assertRaisesRegex(ValueError, "production --env-file"):
                    environment("sandbox", "production", private, {})

    @unittest.skipUnless(os.name == "posix", "POSIX links")
    def test_production_env_file_rejects_links(self):
        with tempfile.TemporaryDirectory() as temp:
            private = Path(temp) / "private.env"
            private.write_text("CUSTOM=fixture\n")
            private.chmod(0o600)
            link = Path(temp) / "alias.env"
            link.symlink_to(private)
            with self.assertRaisesRegex(ValueError, "production --env-file"):
                environment("mcp", "production", link, {})
            os.link(private, Path(temp) / "copy.env")
            with self.assertRaisesRegex(ValueError, "production --env-file"):
                environment("mcp", "production", private, {})

    def test_local_profile_files_keep_existing_loading_rules(self):
        with tempfile.TemporaryDirectory() as temp:
            settings = Path(temp) / "local.env"
            settings.write_text("CUSTOM=fixture\n")
            settings.chmod(0o644)
            for profile in ("development", "test"):
                self.assertEqual(environment("mcp", profile, settings, {})["CUSTOM"], "fixture")

    @unittest.skipUnless(os.name == "posix", "POSIX file permissions")
    def test_rejected_production_env_file_stops_before_launch_without_echo(self):
        with tempfile.TemporaryDirectory() as temp:
            private = Path(temp) / "private.env"
            private.write_text("CUSTOM=synthetic-marker\n")
            private.chmod(0o644)
            with patch.dict(os.environ, {"STUDIO_ENV": "production"}, clear=True), \
                    patch("run_backend.os.execvpe") as launch, patch("sys.stderr", new_callable=io.StringIO) as error:
                with self.assertRaises(SystemExit) as failure:
                    main(["mcp", "--env-file", str(private), "--", "synthetic-command"])
                self.assertEqual(failure.exception.code, 1)
                self.assertIn("production --env-file", error.getvalue())
                self.assertNotIn("synthetic-marker", error.getvalue())
                launch.assert_not_called()

    def test_evaluation_has_one_service_and_no_embedded_database_default(self):
        root = Path(__file__).resolve().parents[1]
        self.assertEqual(CONFIG["eval"], "studio-eval-java/src/main/resources/application.yaml")
        self.assertTrue((root / CONFIG["eval"]).is_file())
        self.assertFalse(list((root / "studio-eval-java/config").glob("*.env")))
        self.assertTrue((root / "studio-eval-java/pom.xml").is_file())
        self.assertFalse((root / "studio-eval/pom.xml").exists())
        for profile in ("development", "test", "production"):
            with self.subTest(profile=profile):
                settings = environment("eval", profile, None, {})
                self.assertNotIn("STUDIO_EVAL_DB_URL", settings)

    def test_evaluation_needs_a_separate_production_database(self):
        settings = environment("eval", "production", None, {})
        self.assertNotIn("STUDIO_EVAL_DB_AUTO_INIT", settings)
        self.assertNotIn("STUDIO_EVAL_DB_PASSWORD", settings)
        self.assertNotIn("STUDIO_EVAL_DB_URL", settings)
        self.assertFalse(any(k.startswith(("STUDIO_PLATFORM_DB_", "STUDIO_MYSQL_")) for k in settings))

    def test_unrecognized_evaluation_credentials_are_not_forwarded(self):
        marker = secrets.token_urlsafe(32)
        settings = {MODE: "off", "STUDIO_EVAL_RUNNER_API_KEY": marker,
                    "STUDIO_EVAL_JUDGE_TOKEN": marker, "STUDIO_EVAL_MODEL_GATEWAY_TOKEN": marker}
        for role in ("eval", "platform", "runtime", "observability"):
            self.assertFalse(marker in environment(role, "test", None, settings).values(), role)

    def test_model_gateway_only_passes_required_settings_to_its_callers(self):
        client = {"STUDIO_MODEL_GATEWAY_PORT", "STUDIO_MODEL_GATEWAY_TOKEN_FILE"}
        server = {"STUDIO_MODEL_GATEWAY_THREADS", "STUDIO_MODEL_GATEWAY_QUEUE"}
        supplied = {key: "fixture" for key in client | server | {"STUDIO_MODEL_GATEWAY_UNKNOWN"}}
        for role in CONFIG:
            with self.subTest(role=role):
                env = environment(role, "test", None, supplied | {MODE: "off"})
                expected = client if role in {"runtime", "dataplane"} else set()
                if role == "platform":
                    expected = client | server
                self.assertEqual(set(env) & set(supplied), expected)

    def test_evaluation_secrets_are_scoped_to_their_consumers(self):
        settings = {MODE: "off", "STUDIO_EVAL_PORT": "29876", "STUDIO_EVAL_JUDGE_PROMPT": "judge", "STUDIO_EVAL_REPORT_BATCH_SIZE": "64"}
        for key in ("STUDIO_EVAL_DB_PASSWORD", "STUDIO_MYSQL_PASSWORD", "STUDIO_EVAL_SERVICE_TOKEN",
                    "STUDIO_EVAL_AUTH_TOKEN_SHA256", "STUDIO_EVAL_JUDGE_API_KEY", "STUDIO_MODEL_GATEWAY_TOKEN_FILE"):
            settings[key] = secrets.token_urlsafe(32)
        evaluation = environment("eval", "test", None, settings)
        self.assertEqual(evaluation["STUDIO_EVAL_PORT"], "29876")
        # Compare names only. A failed membership assertion on an environment dict prints its values.
        self.assertEqual(set(evaluation) & set(settings),
                         {"STUDIO_EVAL_PORT", "STUDIO_EVAL_DB_PASSWORD", "STUDIO_EVAL_AUTH_TOKEN_SHA256"})
        for role in ("runtime", "platform", "observability"):
            target = environment(role, "test", None, settings)
            names = set(target)
            self.assertEqual("STUDIO_EVAL_SERVICE_TOKEN" in names, role == "platform")
            self.assertNotIn("STUDIO_EVAL_JUDGE_API_KEY", names)
            self.assertEqual("STUDIO_MODEL_GATEWAY_TOKEN_FILE" in names, role in ("runtime", "platform"))
            if role == "platform":
                self.assertEqual(target["STUDIO_EVAL_JUDGE_PROMPT"], "judge")
                self.assertEqual(target["STUDIO_EVAL_REPORT_BATCH_SIZE"], "64")
            for key in ("STUDIO_EVAL_DB_PASSWORD", "STUDIO_EVAL_AUTH_TOKEN_SHA256"):
                self.assertNotIn(key, names)

    def test_observability_settings_are_scoped_after_merging_sources(self):
        proxy = {"STUDIO_OBS_PROXY_SECRET"}
        turn = {"STUDIO_OBS_TURN_SECRET"}
        roles = {
            "observability": proxy | turn | {
                "STUDIO_OBS_DB_URL", "STUDIO_OBS_DB_USER", "STUDIO_OBS_DB_PASSWORD",
                "STUDIO_OBS_MYSQL_PASSWORD", "STUDIO_OBS_PRINCIPALS_FILE", "STUDIO_OBS_INGEST_TOKEN_SHA256",
                "STUDIO_OBS_INGEST_TOKEN_PERMISSIONS", "STUDIO_OBS_CAPTURE_CONTENT", "STUDIO_OBS_REDACT_PII",
            },
            "platform": proxy | turn | {
                "STUDIO_OBS_INGEST_FILE", "STUDIO_OBS_PROXY_ENABLED", "STUDIO_OBS_RUN_EXPORT_ENABLED",
                "STUDIO_OBS_URL", "STUDIO_OBS_CONNECT_TIMEOUT_MS", "STUDIO_OBS_TIMEOUT_MS",
                "STUDIO_OBS_MAX_RESPONSE_BYTES",
            },
            "eval": proxy | {"STUDIO_OBSERVABILITY_URL", "STUDIO_OBSERVABILITY_TOKEN"},
            "runtime": {"STUDIO_OBS_DEBUG_REDACT_PII"},
        }
        unknown = {"STUDIO_OBS_OTHER_SECRET", "STUDIO_OBSERVABILITY_OTHER_TOKEN", "studio_obs_db_password"}
        keys = unknown.union(*roles.values())
        with tempfile.TemporaryDirectory() as temp:
            private = Path(temp) / "shared.env"
            private.write_text("".join(f"{key}={secrets.token_urlsafe(40)}\n" for key in keys))
            inherited = {key: secrets.token_urlsafe(40) for key in keys}
            for role in CONFIG:
                for source, extra in ((private, {}), (None, inherited)):
                    with self.subTest(role=role, file=source is not None):
                        env = environment(role, "test", source, extra | {MODE: "off"})
                        self.assertEqual(keys.intersection(env), roles.get(role, set()))

    def test_observability_has_no_platform_database_defaults(self):
        settings = environment("observability", "production", None, {})
        self.assertEqual(settings["STUDIO_OBS_BACKEND"], "mysql")
        self.assertEqual(settings["STUDIO_OBS_MYSQL_TLS"], "verify")
        self.assertFalse(any(k.startswith("STUDIO_PLATFORM_") for k in settings))
        self.assertNotIn("STUDIO_OBS_DB_PATH", settings)
        self.assertNotIn("STUDIO_OBS_MYSQL_PASSWORD", settings)


class IsolatedProfilesTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.file = Path(temp.name) / "runtime.json"
        self.gateway = "https://runtime.example.invalid"
        self.platform = "https://platform.example.invalid"
        self.settings = {
            "STUDIO_SESSION_SANDBOX_MODE": "required",
            "STUDIO_SESSION_SANDBOX_URL": "https://session.example.invalid",
            "STUDIO_TRUSTED_GATEWAY_ORIGIN": self.gateway,
            "STUDIO_TRUSTED_DATAPLANE_ORIGIN": self.gateway,
            "STUDIO_OFFICIAL_INTEGRATION_FILE": str(self.file),
            "STUDIO_PLATFORM_RESOURCE_URL": self.platform,
            "STUDIO_TRUSTED_PLATFORM_ORIGIN": self.platform,
            "STUDIO_SKILL_SANDBOX_ENABLED": "true",
            "STUDIO_SKILL_SANDBOX_POLICY_FILE": str(self.file.with_name("policy.json")),
            "SKILL_SANDBOX_URL": "https://script.example.invalid",
        }
        for name in ("STUDIO_AGENT_RUNTIME_TOKEN", "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN",
                     "STUDIO_PLATFORM_RESOURCE_TOKEN", "STUDIO_SESSION_SANDBOX_TOKEN",
                     "STUDIO_SKILL_EXECUTION_TOKEN", "SKILL_SANDBOX_AUTH_KEY"):
            self.settings[name] = secrets.token_urlsafe(48)
        self.integration = {
            "baseUrl": self.gateway,
            "runtimeBaseUrl": self.gateway,
            "token": self.settings["STUDIO_AGENT_RUNTIME_TOKEN"],
            "internalToken": self.settings["STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN"],
        }
        self.file.write_text(json.dumps(self.integration))

    def native_settings(self):
        path = self.file.with_name("native.json")
        native = {
            "baseUrl": "https://official.example.invalid",
            "runtimeBaseUrl": "https://data.example.invalid",
            "token": secrets.token_urlsafe(48),
            "internalToken": secrets.token_urlsafe(48),
        }
        path.write_text(json.dumps(native))
        settings = self.settings | {MODE: "execution", NATIVE_FILE: str(path), NATIVE_RESOURCE: secrets.token_urlsafe(48)}
        settings.update({setting: native[key] for key, setting in NATIVE_ORIGINS.items()})
        return settings, native

    def test_no_component_receives_legacy_service_credentials(self):
        settings, native = self.native_settings()
        platform = environment("platform", "production", None, settings)
        self.assertTrue(NATIVE_KEYS.isdisjoint(platform))
        self.assertEqual(platform["STUDIO_OFFICIAL_INTEGRATION_FILE"], str(self.file))
        self.assertEqual(platform["STUDIO_TRUSTED_GATEWAY_ORIGIN"], self.gateway)
        self.assertNotIn(native["token"], platform.values())
        for role in CONFIG.keys() - {"platform"}:
            with self.subTest(role=role):
                self.assertTrue(NATIVE_KEYS.isdisjoint(environment(role, "production", None, settings)))
        Path(settings[NATIVE_FILE]).write_text("must not be read")
        for mode in ("required", "off"):
            env = environment("platform", "production", None, settings | {MODE: mode, SCRIPTS: "false"})
            self.assertTrue(NATIVE_KEYS.isdisjoint(env))

    def test_gateway_does_not_consult_even_a_broken_legacy_file(self):
        settings, _ = self.native_settings()
        Path(settings[NATIVE_FILE]).write_text("invalid")
        for key in NATIVE_KEYS:
            partial = {k: v for k, v in settings.items() if k != key}
            self.assertTrue(NATIVE_KEYS.isdisjoint(environment("platform", "production", None, partial)))

    def test_runtime_profile_is_distinct_from_the_official_gateway(self):
        runtime = environment("runtime", "test", None, {MODE: "off"})
        self.assertNotIn("STUDIO_AGENT_RUNTIME_PORT", runtime)
        self.assertNotIn("STUDIO_AGENT_ENABLED_RUNTIMES", runtime)
        for name in ("platform", "runtime"):
            env = environment(name, "test", None, {MODE: "off"})
            self.assertEqual(env[MODE], "off")
            self.assertTrue((SANDBOX_KEYS - {MODE}).isdisjoint(env))
        for name in ("control", "dataplane", "scheduler", "gateway", "mcp", "observability", "eval"):
            env = environment(name, "production", None, self.settings)
            self.assertTrue(SANDBOX_KEYS.isdisjoint(env))
            self.assertNotIn("STUDIO_AGENT_RUNTIME_TOKEN", env)

    def test_native_pi_launch_paths_only_reach_execution_runtime(self):
        paths = {"STUDIO_PI_NODE": "/usr/local/bin/node", "STUDIO_PI_SDK_DIR": "/opt/studio/pi-native"}
        settings = {k: v for k, v in self.settings.items() if k not in SANDBOX_KEYS} | paths
        runtime = environment("runtime", "test", None, settings)
        for key, value in paths.items():
            self.assertEqual(runtime[key], value)
        for service in CONFIG:
            env = environment(service, "test", None, settings | {MODE: "off"})
            self.assertTrue(paths.keys().isdisjoint(env))
        self.assertTrue(paths.keys().isdisjoint(environment("platform", "test", None, settings)))

    def test_execution_default_requires_private_gateway_but_no_session_or_script_node(self):
        clean = {k: v for k, v in self.settings.items() if k not in SANDBOX_KEYS}
        for service in ("platform", "runtime"):
            with self.subTest(service=service):
                env = environment(service, "production", None, clean)
                self.assertEqual(env[MODE], "execution")
                self.assertTrue((SANDBOX_KEYS - {MODE}).isdisjoint(env))
                self.assertNotIn("STUDIO_AGENT_AGENTSCOPE_GATEWAY_URL", env)
                self.assertNotIn("STUDIO_AGENT_PI_SESSION_DIR", env)
                self.assertEqual(env, environment(service, "production", None, clean | {MODE: "execution"}))
                with self.assertRaises(ValueError):
                    environment(service, "test", None, {})
                for bad in ("", " ", "optional", "Execution"):
                    with self.assertRaises(ValueError):
                        environment(service, "production", None, clean | {MODE: bad})

    def test_execution_script_channel_is_independent_and_never_uses_session_node(self):
        settings = {k: v for k, v in self.settings.items() if k != MODE and k not in SESSION_NODE}
        for service in ("platform", "runtime"):
            env = environment(service, "production", None, settings)
            self.assertEqual(env[MODE], "execution")
            self.assertEqual(env[SCRIPT_CALLER_KEY], settings[SCRIPT_CALLER_KEY])
            self.assertEqual("SKILL_SANDBOX_AUTH_KEY" in env, service == "platform")
            self.assertTrue(SESSION_NODE.isdisjoint(env))
            stale = settings | {"STUDIO_SESSION_SANDBOX_URL": "ignored", "STUDIO_SESSION_SANDBOX_TOKEN": ""}
            self.assertEqual(env, environment(service, "production", None, stale))
            with self.assertRaises(ValueError):
                environment(service, "production", None, settings | {SCRIPT_CALLER_KEY: self.integration["token"]})
            with self.assertRaises(ValueError):
                environment(service, "production", None, settings | {"STUDIO_SESSION_SANDBOX_LOCAL_DOCKER": "true"})
        for key in ("SKILL_SANDBOX_URL", "SKILL_SANDBOX_AUTH_KEY", "STUDIO_SKILL_SANDBOX_POLICY_FILE"):
            with self.assertRaises(ValueError):
                environment("platform", "production", None, settings | {key: ""})
        with self.assertRaises(ValueError):
            environment("platform", "production", None, settings | {MODE: "off", SCRIPTS: "true"})

    def test_script_only_node_and_loopback_preview_need_no_session_identity(self):
        local = {k: v for k, v in self.settings.items() if k != MODE and k not in SESSION_NODE}
        local.update(STUDIO_SESSION_SANDBOX_LOCAL_DOCKER="true", SKILL_SANDBOX_URL="http://127.0.0.1:8092",
                     SKILL_SANDBOX_APPROVED_IMAGES="sha256:" + "a" * 64)
        node = environment("sandbox", "test", None, local)
        self.assertIn("SKILL_SANDBOX_AUTH_KEY", node)
        self.assertIn("SKILL_SANDBOX_APPROVED_IMAGES", node)
        self.assertNotIn(SCRIPT_CALLER_KEY, node)
        self.assertTrue(SESSION_NODE.isdisjoint(node))
        for role, host in (("runtime", "STUDIO_AGENT_RUNTIME_HOST"), ("platform", "STUDIO_PLATFORM_BIND_ADDRESS")):
            env = environment(role, "test", None, local)
            self.assertEqual("execution", env[MODE])
            self.assertTrue(SESSION_NODE.isdisjoint(env))
            self.assertNotIn("SKILL_SANDBOX_APPROVED_IMAGES", env)
            with self.assertRaises(ValueError):
                environment(role, "test", None, local | {host: "0.0.0.0"})
        with self.assertRaises(ValueError):
            environment("platform", "test", None, local | {"SKILL_SANDBOX_URL": "https://script.example.invalid"})

    def test_strict_roles_do_not_inherit_each_others_broker_credentials(self):
        inherited = self.settings | {key: secrets.token_urlsafe(48) for key in (
            "STUDIO_MYSQL_PASSWORD", "STUDIO_PI_JDBC_PASSWORD", "STUDIO_MCP_PLATFORM_TOKEN",
            "STUDIO_AGENT_AGENTSCOPE_TOKEN", "BUILDER_INTERNAL_TOKEN",
        )}
        runtime = environment("runtime", "production", None, inherited)
        platform = environment("platform", "production", None, inherited)
        sandbox = environment("sandbox", "production", None, inherited)
        self.assertIn("STUDIO_SESSION_SANDBOX_TOKEN", sandbox)
        self.assertIn("SKILL_SANDBOX_AUTH_KEY", sandbox)
        for key in ("STUDIO_AGENT_RUNTIME_TOKEN", "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN",
                    "STUDIO_SKILL_EXECUTION_TOKEN", "STUDIO_MYSQL_PASSWORD", "STUDIO_PLATFORM_RESOURCE_TOKEN",
                    "STUDIO_AGENT_AGENTSCOPE_TOKEN", "STUDIO_OFFICIAL_INTEGRATION_FILE"):
            self.assertNotIn(key, sandbox)
        for service in (runtime, platform):
            self.assertNotIn("BUILDER_INTERNAL_TOKEN", service)
            self.assertNotIn("STUDIO_AGENT_AGENTSCOPE_TOKEN", service)
            self.assertNotIn("STUDIO_PI_JDBC_PASSWORD", service)
            self.assertEqual(service["STUDIO_SESSION_SANDBOX_MODE"], "required")
            self.assertEqual(service["STUDIO_SKILL_EXECUTION_TOKEN"], self.settings["STUDIO_SKILL_EXECUTION_TOKEN"])
        self.assertIn("STUDIO_SESSION_SANDBOX_TOKEN", runtime)
        self.assertNotIn("STUDIO_SESSION_SANDBOX_TOKEN", platform)
        self.assertIn("SKILL_SANDBOX_AUTH_KEY", platform)
        self.assertNotIn("SKILL_SANDBOX_AUTH_KEY", runtime)
        self.assertNotIn("STUDIO_SKILL_SANDBOX_POLICY_FILE", runtime)
        self.assertNotIn("STUDIO_OFFICIAL_INTEGRATION_FILE", runtime)
        self.assertNotIn("STUDIO_PI_STORAGE_BACKEND", runtime)
        self.assertNotIn("STUDIO_MYSQL_PASSWORD", runtime)
        self.assertNotIn("STUDIO_MCP_PLATFORM_TOKEN", runtime)
        self.assertNotIn("STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN", platform)
        for role in ("runtime", "platform"):
            env = environment(role, "production", None, self.settings | {"STUDIO_SKILL_SANDBOX_ENABLED": "false"})
            self.assertNotIn("STUDIO_SKILL_EXECUTION_TOKEN", env)
            self.assertNotIn("SKILL_SANDBOX_AUTH_KEY", env)

    def test_misconfiguration_never_falls_back_or_discloses_tokens(self):
        for role, setting, value in (
            ("platform", "STUDIO_SESSION_SANDBOX_MODE", "off"),
            ("runtime", "STUDIO_SESSION_SANDBOX_MODE", "optional"),
            ("runtime", "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER", "true"),
            ("runtime", "STUDIO_SESSION_SANDBOX_URL", "http://session.example.invalid"),
            ("runtime", "STUDIO_AGENT_RUNTIME_TOKEN", self.integration["internalToken"]),
            ("runtime", "STUDIO_SESSION_SANDBOX_TOKEN", ""),
            ("runtime", "STUDIO_SESSION_SANDBOX_TOKEN", self.settings["SKILL_SANDBOX_AUTH_KEY"]),
            ("runtime", "STUDIO_TRUSTED_PLATFORM_ORIGIN", self.gateway),
            ("platform", "STUDIO_TRUSTED_DATAPLANE_ORIGIN", self.platform),
            ("platform", "STUDIO_SKILL_EXECUTION_TOKEN", self.integration["token"]),
            ("platform", "STUDIO_SKILL_SANDBOX_ENABLED", "yes"),
            ("platform", "STUDIO_SKILL_SANDBOX_POLICY_FILE", ""),
            ("platform", "SKILL_SANDBOX_URL", "http://script.example.invalid"),
        ):
            with self.subTest(role=role, setting=setting), self.assertRaises(ValueError) as error:
                environment(role, "production", None, self.settings | {setting: value})
            self.assertNotIn(self.integration["token"], str(error.exception))
        self.file.write_text(json.dumps(self.integration | {"runtimeBaseUrl": self.platform}))
        with self.assertRaises(ValueError):
            environment("platform", "production", None, self.settings)
