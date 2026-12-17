import json
import secrets
import tempfile
import unittest
from pathlib import Path

from run_backend import (
    CONFIG, MODE, NATIVE_FILE, NATIVE_KEYS, NATIVE_ORIGINS, NATIVE_RESOURCE, SANDBOX_KEYS,
    SESSION_NODE, SCRIPTS, SCRIPT_CALLER_KEY, environment,
)


class ProfilesTest(unittest.TestCase):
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

    def test_evaluation_has_one_service_and_no_embedded_database_default(self):
        root = Path(__file__).resolve().parents[1]
        self.assertEqual(CONFIG["eval"], "studio-eval-java/config")
        self.assertTrue((root / "studio-eval-java/pom.xml").is_file())
        self.assertFalse((root / "studio-eval/pom.xml").exists())
        for profile in ("development", "test", "production"):
            with self.subTest(profile=profile):
                settings = environment("eval", profile, None, {})
                self.assertNotIn("STUDIO_EVAL_DB_URL", settings)

    def test_evaluation_needs_a_separate_production_database(self):
        settings = environment("eval", "production", None, {})
        self.assertEqual(settings["STUDIO_EVAL_DB_AUTO_INIT"], "false")
        self.assertNotIn("STUDIO_EVAL_DB_PASSWORD", settings)
        self.assertNotIn("STUDIO_EVAL_DB_URL", settings)
        self.assertFalse(any(k.startswith(("STUDIO_PLATFORM_DB_", "STUDIO_MYSQL_")) for k in settings))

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

    def test_only_execution_platform_receives_the_optional_managed_service(self):
        settings, native = self.native_settings()
        platform = environment("platform", "production", None, settings)
        self.assertEqual({key: platform[key] for key in NATIVE_KEYS}, {key: settings[key] for key in NATIVE_KEYS})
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

    def test_native_loopback_needs_no_remote_pins_and_cannot_alias_gateway(self):
        settings, native = self.native_settings()
        path = Path(settings[NATIVE_FILE])
        local = native | {"baseUrl": "http://127.0.0.1:18104", "runtimeBaseUrl": "http://127.0.0.1:18102", "scopes": []}
        path.write_text(json.dumps(local))
        unpinned = {k: v for k, v in settings.items() if k not in NATIVE_ORIGINS.values()}
        self.assertEqual(environment("platform", "test", None, unpinned)[NATIVE_FILE], str(path))
        for key, pin in NATIVE_ORIGINS.items():
            with self.subTest(field=key), self.assertRaises(ValueError):
                environment("platform", "production", None, unpinned | {pin: native[key]})
            for endpoint in (self.gateway, self.gateway + ":443/", self.gateway.upper(), "http://untrusted.invalid"):
                path.write_text(json.dumps(local | {key: endpoint}))
                with self.subTest(field=key, origin=endpoint), self.assertRaises(ValueError):
                    environment("platform", "test", None, unpinned | {pin: endpoint})
            path.write_text(json.dumps(local))

    def test_invalid_native_connection_does_not_use_the_gateway_as_fallback(self):
        settings, native = self.native_settings()
        path = Path(settings[NATIVE_FILE])
        for key in NATIVE_KEYS:
            with self.subTest(missing=key), self.assertRaises(ValueError):
                environment("platform", "production", None, {k: v for k, v in settings.items() if k != key})
        for key in native:
            path.write_text(json.dumps({k: v for k, v in native.items() if k != key}))
            with self.subTest(missing=key), self.assertRaises(ValueError):
                environment("platform", "production", None, settings)
        for invalid in ({"scopes": None}, {"scopes": [{}]}, {"resources": {}}, {"dynamicScopes": False},
                        {"token": native["internalToken"]}, {"token": self.integration["internalToken"]},
                        {"internalToken": settings["STUDIO_PLATFORM_RESOURCE_TOKEN"]},
                        {"token": settings[NATIVE_RESOURCE]}, {"token": settings[SCRIPT_CALLER_KEY]},
                        {"internalToken": settings["SKILL_SANDBOX_AUTH_KEY"]}, {"token": "x" * 31},
                        {"token": "x" * 4097}, {"token": " " * 32}):
            path.write_text(json.dumps(native | invalid))
            with self.subTest(field=list(invalid)), self.assertRaises(ValueError) as error:
                environment("platform", "production", None, settings)
            self.assertNotIn(native["token"], str(error.exception))
        for content in ('{"scopes":[],"scopes":[],' + json.dumps(native)[1:], json.dumps(native) + " " * 65536):
            path.write_text(content)
            with self.assertRaises(ValueError):
                environment("platform", "production", None, settings)

    def test_runtime_profile_is_distinct_from_the_official_gateway(self):
        runtime = environment("runtime", "test", None, {MODE: "off"})
        self.assertEqual(runtime["STUDIO_AGENT_RUNTIME_PORT"], "18108")
        self.assertEqual(runtime["STUDIO_AGENT_ENABLED_RUNTIMES"], "agentscope,pi,google-adk")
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
