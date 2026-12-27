"""Isolated preview tests using only synthetic identities and temporary state."""

from concurrent.futures import ThreadPoolExecutor
import json
from pathlib import Path
import secrets
import stat
import tempfile
import unittest

from local_stack import check_runtime_settings, model_gateway_environment
from preview_environment import component_environment
from preview_runtime import IDENTITY_FILE, read_runtime_identity, runtime_environment
from run_backend import NATIVE_FILE, NATIVE_KEYS, NATIVE_ORIGINS, NATIVE_RESOURCE


class RuntimePreviewTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.state = Path(directory.name)
        self.file = self.state / IDENTITY_FILE
        self.identity = {
            key: key.ljust(64, "_")
            for key in ("internal", "modelResourceToken", "platformToken", "bootstrapPassword", "vault", "jwt")
        }
        self.ignored = {
            key: secrets.token_urlsafe(48)
            for key in ("STUDIO_AGENT_RUNTIME_TOKEN", "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN",
                        "STUDIO_AGENT_AGENTSCOPE_TOKEN", "BUILDER_INTERNAL_TOKEN")
        }

    def environment(self, **overrides):
        return runtime_environment(
            {
                **self.ignored,
                "STUDIO_AGENT_RUNTIME_HOST": "0.0.0.0",
                "STUDIO_PLATFORM_RESOURCE_URL": "https://invalid.example",
                "JAVA_TOOL_OPTIONS": "not-inherited",
                "STUDIO_ENV": "production",
                "PATH": "/bin",
                **overrides,
            },
            root=self.state,
            state=self.state,
            identity=self.identity,
            java_home="/jdk",
        )

    def test_runtime_and_model_gateway_share_only_approved_local_endpoints(self):
        key = "STUDIO_MODEL_ALLOWED_ENDPOINTS"
        inherited = {key: "https://unapproved.invalid"}
        responses = "https://api.openai.com/v1/responses"
        (self.state / "openai-responses.endpoint").write_text(responses + "\n")
        prior = "http://127.0.0.1:18107/v1," + responses
        chat = "https://api.deepseek.com/chat/completions"
        approval = self.state / "deepseek-chat.endpoint"
        for expected in (prior, prior + "," + chat, prior):
            if chat in expected:
                approval.write_text(chat + "\n")
                approval.chmod(0o600)
            else:
                approval.unlink(missing_ok=True)
            self.assertEqual(self.environment(**inherited)[key], expected)
            self.assertEqual(model_gateway_environment("platform", self.state, inherited)[key], expected)
            for role in ("data", "mcp", "eval", "observability", "web", "mobile", "gateway", "scheduler"):
                self.assertNotIn(key, set(model_gateway_environment(role, self.state, inherited)))

    def test_qwen_vector_endpoints_are_independent_platform_only_opt_ins(self):
        key = "STUDIO_MODEL_ALLOWED_ENDPOINTS"
        endpoint = "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings"
        path = self.state / "qwen-public-cn-embedding.endpoint"
        prior = model_gateway_environment("platform", self.state, {})[key]
        self.assertNotIn(endpoint, prior)
        path.write_text(endpoint)
        path.chmod(0o600)
        self.assertEqual(model_gateway_environment("platform", self.state, {})[key], prior + "," + endpoint)
        self.assertNotIn(endpoint, self.environment()[key])
        path.write_text("https://dashscope.aliyuncs.com")
        with self.assertRaises(ValueError):
            model_gateway_environment("platform", self.state, {})

    def test_qwen_directory_is_opt_in_and_platform_only(self):
        key = "STUDIO_MODEL_ALLOWED_ENDPOINTS"
        directory = "https://dashscope.aliyuncs.com/compatible-mode/v1/models"
        approval = self.state / "qwen-public-cn-models.endpoint"

        def platform():
            return model_gateway_environment("platform", self.state, {key: directory})[key].split(",")

        original = platform()
        self.assertNotIn(directory, original)
        approval.write_text(directory + "\n")
        approval.chmod(0o600)
        self.assertEqual(platform(), original + [directory])
        self.assertNotIn(directory, self.environment()[key])
        approval.chmod(0o644)
        with self.assertRaises(ValueError):
            platform()
        approval.chmod(0o600)
        for invalid in ("https://dashscope.aliyuncs.com", directory + "/other", directory + "?extra",
                        "https://example.com/compatible-mode/v1/models", directory + ",http://localhost"):
            approval.write_text(invalid)
            with self.assertRaises(ValueError):
                platform()
        approval.unlink()
        self.assertEqual(platform(), original)

    def test_deepseek_chat_requires_exact_private_approval_for_both_gateways(self):
        chat = "https://api.deepseek.com/chat/completions"
        approval = self.state / "deepseek-chat.endpoint"

        def rejected() -> None:
            with self.assertRaises(ValueError):
                self.environment()
            with self.assertRaises(ValueError):
                model_gateway_environment("platform", self.state, {})

        approval.write_text(chat + "\n")
        approval.chmod(0o644)
        rejected()
        approval.chmod(0o600)
        alias = self.state / "alias"
        alias.hardlink_to(approval)
        rejected()
        alias.unlink()
        for invalid in (chat + "/other", chat + ",http://localhost", "https://example.com/chat/completions",
                        "https://api.deepseek.com", chat + "?other", chat + " " * 128):
            approval.write_text(invalid)
            rejected()
        approval.unlink()
        approval.symlink_to(alias)
        rejected()
        alias.write_text(chat)
        alias.chmod(0o600)
        rejected()
        approval.unlink()
        approval.mkdir(mode=0o700)
        rejected()

    def test_gateway_persistence_config_is_role_and_mode_scoped(self):
        env = self.environment(STUDIO_PLATFORM_REDIS_FILE="/ignored", STUDIO_RUNTIME_STORAGE_FILE="/ignored")
        self.assertNotIn("STUDIO_PLATFORM_REDIS_FILE", env)
        self.assertEqual(env["STUDIO_RUNTIME_STORAGE_FILE"], str(self.state / "runtime-storage.json"))
        self.assertEqual(env["STUDIO_RUNTIME_REDIS_FILE"], str(self.state / "redis-runtime.json"))
        off = self.environment(STUDIO_SESSION_SANDBOX_MODE="off")
        self.assertNotIn("STUDIO_RUNTIME_STORAGE_FILE", off)
        self.assertNotIn("STUDIO_RUNTIME_REDIS_FILE", off)

    def test_separate_private_credentials_survive_restart(self):
        with self.assertRaises(FileNotFoundError):
            read_runtime_identity(self.state)
        env = self.environment()
        self.assertEqual(stat.S_IMODE(self.file.stat().st_mode), 0o600)
        pair = read_runtime_identity(self.state)
        self.assertEqual(set(pair), {"token", "internalToken"})
        self.assertNotEqual(pair["token"], pair["internalToken"])
        self.assertEqual(pair["token"], env["STUDIO_AGENT_RUNTIME_TOKEN"])
        self.assertEqual(pair["internalToken"], env["STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN"])
        self.assertEqual(env, self.environment())
        self.assertFalse(set(pair.values()).intersection(self.identity.values()))

    def test_runtime_does_not_inherit_shell_or_official_admin_identity(self):
        (self.state / "official-integration.json").write_text("must not be loaded")
        env = self.environment()
        self.assertNotIn("not-inherited", env.values())
        self.assertTrue(set(env.values()).isdisjoint(self.ignored.values()))
        self.assertNotIn("STUDIO_AGENT_AGENTSCOPE_TOKEN", env)
        self.assertNotIn("BUILDER_INTERNAL_TOKEN", env)
        self.assertEqual(set(env.values()).intersection(self.identity.values()), {self.identity["modelResourceToken"]})
        self.assertEqual(env["STUDIO_PLATFORM_RESOURCE_TOKEN"], self.identity["modelResourceToken"])
        self.assertEqual(env["STUDIO_PLATFORM_RESOURCE_URL"], "http://127.0.0.1:18100")
        self.assertEqual(env["STUDIO_AGENT_RUNTIME_HOST"], "127.0.0.1")
        self.assertEqual(env["STUDIO_ENV"], "test")
        self.assertEqual(env["JAVA_HOME"], "/jdk")
        self.assertEqual(env["PATH"], "/bin")

    def test_gateway_port_is_pinned_across_both_platform_routes(self):
        runtime = self.environment(STUDIO_AGENT_RUNTIME_PORT="28108")
        self.assertEqual(runtime["STUDIO_AGENT_RUNTIME_PORT"], "28108")
        for port in ("0", "65536", "1:2"):
            with self.assertRaisesRegex(ValueError, "STUDIO_AGENT_RUNTIME_PORT"):
                self.environment(STUDIO_AGENT_RUNTIME_PORT=port)

    def test_isolated_preview_pins_both_routes_and_keeps_the_old_integration(self):
        old = self.state / "official-integration.json"
        old.write_text("must not be loaded")
        self.identity["runtimeAgentScopeToken"] = secrets.token_urlsafe(48)
        self.identity["mcpPlatformToken"] = secrets.token_urlsafe(48)
        db = {"mysqlUrl": "jdbc:mysql://localhost/agent_studio_test",
              "postgresUrl": "jdbc:postgresql://localhost/agent_studio_v2_test",
              "mysqlUser": "fixture", "mysqlPassword": secrets.token_urlsafe(32)}
        settings = {
            "STUDIO_SESSION_SANDBOX_MODE": "required",
            "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER": "true",
            "STUDIO_SESSION_SANDBOX_URL": "http://127.0.0.1:8092",
            "STUDIO_SESSION_SANDBOX_TOKEN": secrets.token_urlsafe(48),
            "STUDIO_SKILL_SANDBOX_ENABLED": "true",
            "STUDIO_SKILL_EXECUTION_TOKEN": secrets.token_urlsafe(48),
            "STUDIO_SKILL_SANDBOX_POLICY_FILE": str(self.state / "policy.json"),
            "SKILL_SANDBOX_URL": "http://127.0.0.1:8092",
            "SKILL_SANDBOX_AUTH_KEY": secrets.token_urlsafe(48),
        }
        config = self.state / "preview-sandbox.env"
        config.write_text("".join(f"{k}={v}\n" for k, v in settings.items()))
        config.chmod(0o644)
        with self.assertRaises(ValueError):
            self.environment()
        config.chmod(0o600)
        runtime = self.environment()
        platform = component_environment(
            "platform", {}, root=self.state, state=self.state, identity=self.identity, db=db, java_home="/jdk"
        )
        check_runtime_settings(platform, runtime)
        with self.assertRaisesRegex(ValueError, "gateway ports"):
            check_runtime_settings(platform, runtime | {"STUDIO_AGENT_RUNTIME_PORT": "28108"})
        with self.assertRaises(ValueError):
            check_runtime_settings(platform, runtime | {"STUDIO_SKILL_EXECUTION_TOKEN": secrets.token_urlsafe(48)})
        self.assertNotIn("BUILDER_INTERNAL_TOKEN", runtime)
        self.assertNotIn("STUDIO_AGENT_AGENTSCOPE_TOKEN", runtime)
        self.assertNotIn("STUDIO_SESSION_SANDBOX_TOKEN", platform)
        self.assertNotIn("SKILL_SANDBOX_AUTH_KEY", runtime)
        self.assertTrue(NATIVE_KEYS.isdisjoint(platform))
        document = Path(platform["STUDIO_OFFICIAL_INTEGRATION_FILE"])
        self.assertEqual(stat.S_IMODE(document.stat().st_mode), 0o600)
        self.assertEqual(old.read_text(), "must not be loaded")
        integration = json.loads(document.read_text())
        self.assertEqual(integration["token"], runtime["STUDIO_AGENT_RUNTIME_TOKEN"])
        self.assertEqual(integration["internalToken"], runtime["STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN"])
        for field in ("baseUrl", "runtimeBaseUrl"):
            self.assertEqual(integration[field], "http://127.0.0.1:18108")
        for field in ("STUDIO_TRUSTED_GATEWAY_ORIGIN", "STUDIO_TRUSTED_DATAPLANE_ORIGIN"):
            self.assertEqual(platform[field], integration["baseUrl"])
        config.unlink()
        normal = component_environment(
            "platform", {"STUDIO_SESSION_SANDBOX_MODE": "off"}, root=self.state,
            state=self.state, identity=self.identity, db=db, java_home="/jdk"
        )
        self.assertEqual(Path(normal["STUDIO_OFFICIAL_INTEGRATION_FILE"]), old)

    def test_execution_uses_only_the_private_gateway_even_if_native_credentials_exist(self):
        old = self.state / "official-integration.json"
        old.write_text("do not load")
        self.identity["runtimeAgentScopeToken"] = secrets.token_urlsafe(48)
        self.identity["mcpPlatformToken"] = secrets.token_urlsafe(48)
        db = {"mysqlUrl": "jdbc:mysql://localhost/agent_studio_test",
              "postgresUrl": "jdbc:postgresql://localhost/agent_studio_v2_test",
              "mysqlUser": "fixture", "mysqlPassword": secrets.token_urlsafe(32)}
        platform = component_environment(
            "platform", {}, root=self.state, state=self.state, identity=self.identity, db=db, java_home="/jdk"
        )
        runtime = self.environment()
        check_runtime_settings(platform, runtime)
        with self.assertRaises(ValueError):
            check_runtime_settings(platform, runtime | {"STUDIO_SESSION_SANDBOX_MODE": "required"})
        for env in (platform, runtime):
            self.assertEqual(env["STUDIO_SESSION_SANDBOX_MODE"], "execution")
            self.assertTrue(NATIVE_KEYS.isdisjoint(env))
            for name in ("STUDIO_SESSION_SANDBOX_TOKEN", "STUDIO_SESSION_SANDBOX_URL",
                         "STUDIO_AGENT_AGENTSCOPE_TOKEN", "BUILDER_INTERNAL_TOKEN", "SKILL_SANDBOX_AUTH_KEY"):
                self.assertNotIn(name, env)
        document = Path(platform["STUDIO_OFFICIAL_INTEGRATION_FILE"])
        self.assertEqual(stat.S_IMODE(document.stat().st_mode), 0o600)
        integration = json.loads(document.read_text())
        self.assertEqual(integration["token"], runtime["STUDIO_AGENT_RUNTIME_TOKEN"])
        self.assertEqual(integration["internalToken"], runtime["STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN"])
        self.assertEqual(integration["baseUrl"], "http://127.0.0.1:18108")
        self.assertEqual(integration["runtimeBaseUrl"], integration["baseUrl"])
        self.assertEqual(old.read_text(), "do not load")

    def native_component(self, name, **inherited):
        db = {"mysqlUrl": "jdbc:mysql://localhost/agent_studio_test",
              "postgresUrl": "jdbc:postgresql://localhost/agent_studio_v2_test",
              "mysqlUser": "fixture", "mysqlPassword": secrets.token_urlsafe(32),
              "postgresUser": "fixture", "postgresPassword": secrets.token_urlsafe(32)}
        self.identity.setdefault("mcpPlatformToken", secrets.token_urlsafe(48))
        return component_environment(
            name, inherited, root=self.state, state=self.state, identity=self.identity, db=db, java_home="/jdk"
        )

    def test_execution_preview_ignores_retired_service_file(self):
        old = self.state / "official-integration.json"
        old.write_text("never consult an admin integration")
        self.identity.update(runtimeAgentScopeToken=secrets.token_urlsafe(48), nativeResourceToken=secrets.token_urlsafe(48))
        target = self.state / "preview-native-integration.json"
        settings = self.state / "preview-sandbox.env"
        settings.write_text(f"{NATIVE_FILE}={target}\n")
        settings.chmod(0o600)
        runtime = self.environment()
        data = self.native_component("data")
        self.assertFalse(target.exists())
        platform = self.native_component("platform")
        self.assertFalse(target.exists())
        self.assertNotIn("STUDIO_PLATFORM_RESOURCE_TOKEN", data)
        for env in (platform, data, runtime):
            self.assertTrue(NATIVE_KEYS.isdisjoint(env))
            self.assertNotIn(self.identity["nativeResourceToken"], env.values())

    def test_idle_data_never_receives_runtime_model_or_file_credentials_in_execution(self):
        self.identity.update(runtimeAgentScopeToken=secrets.token_urlsafe(48), nativeResourceToken=secrets.token_urlsafe(48))
        data = self.native_component("data")
        self.assertNotIn("STUDIO_PLATFORM_RESOURCE_TOKEN", data)
        self.assertNotIn(self.identity["modelResourceToken"], data.values())
        self.assertNotIn(self.identity["nativeResourceToken"], data.values())
        for mode in ("off", "required"):
            data = self.native_component("data", STUDIO_SESSION_SANDBOX_MODE=mode)
            self.assertEqual(data["STUDIO_PLATFORM_RESOURCE_TOKEN"], self.identity["modelResourceToken"])

    def test_preview_never_overwrites_a_retired_integration(self):
        old = self.state / "official-integration.json"
        old.write_text("never consult an admin integration")
        platform = self.native_component("platform", **{NATIVE_FILE: str(old)})
        self.assertTrue(NATIVE_KEYS.isdisjoint(platform))
        self.assertEqual(old.read_text(), "never consult an admin integration")

    def test_sandbox_settings_reject_unknown_settings(self):
        config = self.state / "preview-sandbox.env"
        config.write_text("STUDIO_SESSION_SANDBOX_MOD=required\n")
        config.chmod(0o600)
        with self.assertRaises(ValueError):
            self.environment()
        config.unlink()
        with self.assertRaises(ValueError):
            self.environment(STUDIO_SESSION_SANDBOX_MODE="required")
        self.assertNotIn("STUDIO_SESSION_SANDBOX_TOKEN", self.environment(
            STUDIO_SESSION_SANDBOX_TOKEN=secrets.token_urlsafe(48)))

    def test_parallel_starts_publish_one_complete_pair(self):
        with ThreadPoolExecutor(max_workers=8) as executor:
            results = list(executor.map(lambda _: self.environment(), range(16)))
        self.assertTrue(all(item == results[0] for item in results))
        self.assertEqual(list(self.state.iterdir()), [self.file])

    def test_explicit_official_delegation_does_not_reuse_inbound_tokens(self):
        self.identity["runtimeAgentScopeToken"] = "dedicated".ljust(64, "_")
        env = self.environment(STUDIO_SESSION_SANDBOX_MODE="off")
        self.assertEqual(env["STUDIO_AGENT_AGENTSCOPE_TOKEN"], self.identity["runtimeAgentScopeToken"])
        self.assertEqual(env["BUILDER_INTERNAL_TOKEN"], self.identity["internal"])
        self.assertEqual(len(set(env.values()).intersection(self.identity.values())), 3)
        for value in ("", self.identity["jwt"], env["STUDIO_AGENT_RUNTIME_TOKEN"]):
            with self.subTest(reused=bool(value)), self.assertRaises(ValueError):
                self.identity["runtimeAgentScopeToken"] = value
                self.environment(STUDIO_SESSION_SANDBOX_MODE="off")

    def test_missing_upstream_identity_fails_before_writing(self):
        del self.identity["modelResourceToken"]
        with self.assertRaises(ValueError):
            self.environment()
        self.assertFalse(self.file.exists())

    def test_bad_existing_pair_is_never_replaced_or_disclosed(self):
        token = "a" * 64
        for bad in [
            "",
            "null",
            "{",
            "x" * 513,
            json.dumps({"token": token}),
            json.dumps({"token": token, "internalToken": token}),
            json.dumps({"token": token, "internalToken": "bad\nvalue"}),
            json.dumps({"token": token, "internalToken": "b" * 64, "unexpected": True}),
            '{"token":"a","token":"' + token + '","internalToken":"' + "b" * 64 + '"}',
        ]:
            self.file.write_text(bad)
            self.file.chmod(0o600)
            with self.assertRaises(ValueError) as error:
                self.environment()
            self.assertNotIn(token, str(error.exception))
            self.assertEqual(self.file.read_text(), bad)

    def test_unsafe_permissions_and_links_are_rejected(self):
        self.environment()
        self.file.chmod(0o644)
        with self.assertRaises(ValueError):
            self.environment()
        self.file.chmod(0o600)
        target = self.file.rename(self.state / "other")
        self.file.symlink_to(target)
        with self.assertRaises(ValueError):
            self.environment()
        self.file.unlink()
        self.file.hardlink_to(target)
        with self.assertRaises(ValueError):
            self.environment()
        self.file.unlink()
        self.state.chmod(0o777)
        with self.assertRaises(ValueError):
            self.environment()
        self.assertFalse(self.file.exists())


if __name__ == "__main__":
    unittest.main()
