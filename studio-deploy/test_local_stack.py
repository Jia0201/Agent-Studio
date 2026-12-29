"""No services or databases are started by these launcher safety tests."""

import io
import json
import os
import pathlib
import secrets
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch
import zipfile
import xml.etree.ElementTree as ET
import local_stack


class ArtifactTest(unittest.TestCase):
    def test_gateway_identity_is_private_shared_only_with_callers(self):
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            env = local_stack.model_gateway_environment("platform", root, {})
            path = root / "model-gateway-token"
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            for role in ("runtime", "data"):
                self.assertEqual(local_stack.model_gateway_environment(role, root, {})["STUDIO_MODEL_GATEWAY_TOKEN_FILE"],
                                 env["STUDIO_MODEL_GATEWAY_TOKEN_FILE"])
            for role in ("eval", "knowledge", "mcp", "observability", "web", "sandbox", "gateway"):
                self.assertEqual(local_stack.model_gateway_environment(role, root, {}), {})
            path.chmod(0o644)
            with self.assertRaises(ValueError):
                local_stack.model_gateway_environment("runtime", root, {})

    def test_persistent_preview_rejects_old_driver_and_wrong_service(self):
        with tempfile.TemporaryDirectory() as directory:
            jar = pathlib.Path(directory) / "service.jar"
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("BOOT-INF/classes/io/agentstudio/eval/bootstrap/EvalApplication.class", b"")
            with self.assertRaises(SystemExit):
                local_stack.check_persistent_jar("eval", jar)
            with zipfile.ZipFile(jar, "a") as archive:
                archive.writestr("BOOT-INF/lib/mysql-connector-j-9.3.0.jar", b"")
            local_stack.check_persistent_jar("eval", jar)
            with self.assertRaises(SystemExit):
                local_stack.check_persistent_jar("observability", jar)
            with zipfile.ZipFile(jar, "a") as archive:
                archive.writestr("BOOT-INF/lib/h2-2.3.232.jar", b"")
            with self.assertRaises(SystemExit):
                local_stack.check_persistent_jar("eval", jar)

    def test_observation_preview_rejects_mysql_builds_missing_list_routes(self):
        with tempfile.TemporaryDirectory() as directory:
            jar = pathlib.Path(directory) / "service.jar"
            base = "BOOT-INF/classes/io/agentstudio/observability/"
            for routes in (None, b"/v1/traces", b"/v1/agents", b"/v1/calls", b"/v1/agents\0/v1/calls"):
                with self.subTest(routes=routes):
                    with zipfile.ZipFile(jar, "w") as archive:
                        archive.writestr(base + "ObservabilityApplication.class", b"")
                        archive.writestr("BOOT-INF/lib/mysql-connector-j-9.3.0.jar", b"")
                        if routes is not None:
                            archive.writestr(base + "web/TelemetryController.class", routes)
                    if routes == b"/v1/agents\0/v1/calls":
                        local_stack.check_persistent_jar("observability", jar)
                    else:
                        with self.assertRaisesRegex(SystemExit, "missing list routes"):
                            local_stack.check_persistent_jar("observability", jar)

    def test_runtime_image_entrypoint_requires_only_distinct_runtime_identities(self):
        project = local_stack.ROOT / "studio-agent-java"
        image = (project / "Dockerfile").read_text().split("FROM java-runtime AS runtime\n", 1)[1]
        entry = json.loads(next(line.removeprefix("ENTRYPOINT ") for line in image.splitlines()
                                if line.startswith("ENTRYPOINT ")))
        self.assertEqual(entry[:4], ["/entrypoint", "runtime", "java", "-cp"])
        self.assertIn("/opt/studio/runtime-libs/*", entry[4].split(":"))
        self.assertEqual(entry[-1], local_stack.RUNTIME_MAIN)

        def simulate(role, values):
            return subprocess.run(
                ["/bin/sh", str(project / "docker/entrypoint.sh"), role, "/bin/sh", "-c", "exit 0"],
                env=values, capture_output=True, timeout=5,
            ).returncode

        control, events = "STUDIO_AGENT_RUNTIME_TOKEN", "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN"
        pair = {control: secrets.token_urlsafe(48), events: secrets.token_urlsafe(48)}
        self.assertEqual(simulate(entry[1], pair), 0)
        with tempfile.TemporaryDirectory() as directory:
            root = pathlib.Path(directory)
            settings = {"STUDIO_RUNTIME_SECRETS_DIR": directory}
            (root / "runtime-token").write_text(pair[control])
            (root / "runtime-internal-token").write_text(pair[events])
            self.assertNotEqual(simulate(entry[1], settings), 0)
            (root / "platform-resource-token").write_text(secrets.token_urlsafe(48))
            self.assertEqual(simulate(entry[1], settings), 0)
            (root / "runtime-token").write_text(pair[events])
            self.assertNotEqual(simulate(entry[1], settings), 0)
        for bad in ({}, {control: pair[control]}, {events: pair[events]}, pair | {control: pair[events]}):
            self.assertNotEqual(simulate(entry[1], bad), 0)
        self.assertNotEqual(simulate("gateway", pair), 0)

    def test_gateway_must_report_execution_before_platform_starts(self):
        for reported in ("required", "execution"):
            with self.subTest(reported=reported), tempfile.TemporaryDirectory() as tmp:
                root = pathlib.Path(tmp)
                state = root / "state"
                state.mkdir()
                (state / "connections.json").write_text(json.dumps({
                    "mysqlUrl": "jdbc:mysql://localhost/agent_studio_test",
                    "postgresUrl": "jdbc:postgresql://localhost/agent_studio_v2_test",
                    "mysqlUser": "tester", "mysqlPassword": secrets.token_urlsafe(32),
                }))
                platform = root / "studio-platform-java/target/studio-platform-java-0.1.0.jar"
                platform.parent.mkdir(parents=True)
                platform.write_bytes(b"platform")
                runtime = root / "gateway.jar"
                runtime.write_bytes(b"gateway")
                process = Mock(pid=100, poll=Mock(return_value=None))
                def healthy(*args, **kwargs):
                    response = io.BytesIO(json.dumps({"sessionIsolation": reported}).encode())
                    response.status = 200
                    return response

                opener = Mock(open=Mock(side_effect=healthy))
                with (patch.multiple(local_stack, STATE=state, ROOT=root),
                      patch.dict(os.environ, {}, clear=True),
                      patch("sys.argv", ["local_stack.py", "start", "--components", "platform,runtime"]),
                      patch.object(local_stack, "runtime_classpath", return_value=str(runtime)),
                      patch.object(local_stack, "check_platform_jar"),
                      patch.object(local_stack.socket, "socket"),
                      patch.object(local_stack.subprocess, "Popen", return_value=process) as spawn,
                      patch.object(local_stack.urllib.request, "build_opener", return_value=opener),
                      patch("builtins.print")):
                    if reported == "execution":
                        local_stack.main()
                        self.assertEqual(spawn.call_count, 2)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "isolation"):
                            local_stack.main()
                        self.assertEqual(spawn.call_count, 1)
                    self.assertEqual(spawn.call_args_list[0].args[0][-1], local_stack.RUNTIME_MAIN)
                    for call in spawn.call_args_list:
                        self.assertEqual(call.kwargs["env"]["STUDIO_SESSION_SANDBOX_MODE"], "execution")
                        self.assertNotIn("STUDIO_SESSION_SANDBOX_TOKEN", call.kwargs["env"])
                        self.assertNotIn("STUDIO_SESSION_SANDBOX_URL", call.kwargs["env"])

    def test_default_components_and_health_track_the_selected_mode(self):
        native = local_stack.default_components("start", {"STUDIO_SESSION_SANDBOX_MODE": "off"})
        for action in ("start", "stop", "status"):
            self.assertTrue({"observability", "eval", "knowledge"} <= local_stack.default_components(action, {}))
        self.assertNotIn("runtime", native)
        retired = {"control", "data", "scheduler", "gateway"}
        self.assertEqual(local_stack.default_components("start", {}), (native - retired) | {"runtime"})
        self.assertTrue(retired <= local_stack.default_components("stop", {}))
        for mode in ("execution", "off", "required"):
            env = {"STUDIO_SESSION_SANDBOX_MODE": mode}
            local_stack.check_runtime_health(env, {"sessionIsolation": mode})
            for other in ("execution", "off", "required", None):
                if mode != other:
                    with self.assertRaises(RuntimeError):
                        local_stack.check_runtime_health(env, {"sessionIsolation": other})

    def test_execution_requires_single_locked_harness_and_pins_the_whole_classpath(self):
        with tempfile.TemporaryDirectory() as tmp, patch.object(local_stack, "STATE", pathlib.Path(tmp)):
            target = pathlib.Path(tmp) / "target"
            libs = target / "runtime-libs"
            libs.mkdir(parents=True)
            main = target / "studio-agent-java-0.1.0.jar"
            with zipfile.ZipFile(main, "w") as jar:
                jar.writestr(local_stack.RUNTIME_MAIN.replace(".", "/") + ".class", b"")
            dep = libs / "sample.jar"
            dep.write_bytes(b"first")
            with self.assertRaisesRegex(SystemExit, "Harness"):
                local_stack.runtime_classpath(target, {})
            self.assertTrue(local_stack.runtime_classpath(target, {"STUDIO_SESSION_SANDBOX_MODE": "off"}))
            harness = libs / f"agentscope-harness-{local_stack.AGENTSCOPE_VERSION}.jar"
            with zipfile.ZipFile(harness, "w") as jar:
                jar.writestr("io/agentscope/harness/agent/HarnessAgent.class", b"")
                jar.writestr("io/agentscope/harness/agent/HarnessAgent$Builder.class", b"")
            with self.assertRaisesRegex(SystemExit, "Core"):
                local_stack.runtime_classpath(target, {})
            core = libs / f"agentscope-core-{local_stack.AGENTSCOPE_VERSION}.jar"
            with zipfile.ZipFile(core, "w") as jar:
                jar.writestr("io/agentscope/core/agent/RuntimeContext.class", b"")
            with self.assertRaisesRegex(SystemExit, "Invalid gateway or AgentScope"):
                local_stack.runtime_classpath(target, {})
            with zipfile.ZipFile(harness, "a") as jar:
                jar.writestr("io/agentscope/harness/agent/middleware/SubagentsMiddleware.class", b"")
                jar.writestr("io/agentscope/harness/agent/subagent/task/WorkspaceTaskRepository.class", b"")
            classpath = local_stack.runtime_classpath(target, {})
            pinned = [pathlib.Path(entry) for entry in classpath.split(os.pathsep)]
            self.assertTrue(pinned[0].name.endswith(main.name))
            self.assertTrue(all(p.is_file() and p.parent == local_stack.STATE / "launch-artifacts" for p in pinned))
            self.assertEqual(len(pinned), 4)
            dep.write_bytes(b"second")
            self.assertIn(b"first", [p.read_bytes() for p in pinned])
            self.assertNotEqual(local_stack.runtime_classpath(target, {}), classpath)
            (libs / "agentscope-harness-stale.jar").write_bytes(b"old")
            with self.assertRaisesRegex(SystemExit, "Harness"):
                local_stack.runtime_classpath(target, {})

    def test_runtime_and_dataplane_can_share_the_plugin(self):
        jar = "/preview/agent.jar"
        argv = ["java", "-cp", jar + ":/preview/libs/*", local_stack.RUNTIME_MAIN]
        item = {"name": "runtime", "marker": local_stack.process_marker("runtime", argv)}
        self.assertEqual(item["marker"], jar)
        self.assertTrue(local_stack.process_matches(item, " ".join(argv)))
        self.assertFalse(local_stack.process_matches(item, f"java -Dloader.path={jar} -cp dataplane.jar Main"))

    def test_platform_must_contain_the_boot_launcher_and_application(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = pathlib.Path(tmp) / "platform.jar"
            with zipfile.ZipFile(path, "w") as jar:
                jar.writestr("META-INF/MANIFEST.MF", "Main-Class: io.agentstudio.platform.Main\r\n")
            with self.assertRaisesRegex(SystemExit, "Spring Boot"):
                local_stack.check_platform_jar(path)
            with zipfile.ZipFile(path, "w") as jar:
                jar.writestr(
                    "META-INF/MANIFEST.MF",
                    "Main-Class: org.springframework.boot.loader.launch.JarLauncher\r\n"
                    "Start-Class: io.agentstudio.platform.bootstrap.PlatformApplica\r\n tion\r\n",
                )
                jar.writestr("org/springframework/boot/loader/launch/JarLauncher.class", b"")
                jar.writestr("BOOT-INF/classes/io/agentstudio/platform/bootstrap/PlatformApplication.class", b"")
            local_stack.check_platform_jar(path)

    def test_knowledge_only_uses_private_identity_and_loopback_readiness(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = pathlib.Path(tmp)
            state = root / "state"
            state.mkdir()
            jar = root / "studio-knowledge-java/target/studio-knowledge-java-0.1.0.jar"
            jar.parent.mkdir(parents=True)
            with zipfile.ZipFile(jar, "w") as archive:
                archive.writestr("META-INF/MANIFEST.MF",
                                 "Main-Class: org.springframework.boot.loader.launch.JarLauncher\r\n"
                                 "Start-Class: io.agentstudio.knowledge.bootstrap.KnowledgeApplication\r\n")
                archive.writestr("org/springframework/boot/loader/launch/JarLauncher.class", b"")
                archive.writestr("BOOT-INF/classes/io/agentstudio/knowledge/bootstrap/KnowledgeApplication.class", b"")
            with self.assertRaises(SystemExit):
                local_stack.check_platform_jar(jar)
            response = io.BytesIO()
            response.status = 200
            opener = Mock(open=Mock(return_value=response))
            process = Mock(pid=200, poll=Mock(return_value=None))
            with (patch.multiple(local_stack, STATE=state, ROOT=root),
                  patch.dict(os.environ, {"STUDIO_KNOWLEDGE_PORT": "29651"}, clear=True),
                  patch("sys.argv", ["local_stack.py", "start", "--components", "knowledge"]),
                  patch.object(local_stack.socket, "socket"),
                  patch.object(local_stack.subprocess, "Popen", return_value=process) as spawn,
                  patch.object(local_stack.urllib.request, "build_opener", return_value=opener),
                  patch("builtins.print")):
                local_stack.main()
            opener.open.assert_called_once_with("http://127.0.0.1:29651/readyz", timeout=3)
            self.assertEqual(spawn.call_count, 1)
            env = spawn.call_args.kwargs["env"]
            self.assertEqual(env["STUDIO_PLATFORM_RESOURCE_URL"], "http://127.0.0.1:18100")
            self.assertNotIn("STUDIO_MODEL_GATEWAY_TOKEN_FILE", set(env))
            self.assertNotIn("STUDIO_MYSQL_PASSWORD", set(env))
            self.assertFalse((state / "service-identity.json").exists())
            identity = state / "preview-knowledge-link.env"
            self.assertEqual(identity.stat().st_mode & 0o777, 0o600)
            local_stack.ensure_knowledge_identity(state, {})
            self.assertTrue(env[local_stack.KNOWLEDGE_TOKEN_ENV] in identity.read_text())
            self.assertFalse(env[local_stack.KNOWLEDGE_TOKEN_ENV] in (state / "processes.json").read_text())

    def test_agentscope_artifacts_match_the_locked_release(self):
        root = local_stack.ROOT
        version = ET.parse(root / "pom.xml").findtext("{*}properties/{*}agentscope.version")
        self.assertEqual(local_stack.AGENTSCOPE_TAG, f"v{version}")
        self.assertEqual(local_stack.UPSTREAM.name, f"agentscope-java-v{version}")
        image = (root / "studio-agent-java/Dockerfile").read_text()
        for artifact in (
            "service-scheduler",
            "service-gateway",
            "service-dataplane",
            "agentscope-extensions-model-openai",
        ):
            with self.subTest(artifact=artifact):
                self.assertIn(f"/{artifact}-{version}.jar ", image)

    def test_build_cannot_overwrite_running_artifact(self):
        with tempfile.TemporaryDirectory() as tmp:
            before = local_stack.STATE
            try:
                local_stack.STATE = pathlib.Path(tmp)
                source = pathlib.Path(tmp) / "platform.jar"
                source.write_bytes(b"build-one")
                running = pathlib.Path(local_stack.pinned_artifact(source))
                source.write_bytes(b"build-two")
                next_build = pathlib.Path(local_stack.pinned_artifact(source))
                self.assertNotEqual(running, next_build)
                self.assertEqual(running.read_bytes(), b"build-one")
                self.assertEqual(next_build.read_bytes(), b"build-two")
                next_build.write_bytes(b"corrupt")
                with self.assertRaises(RuntimeError):
                    local_stack.pinned_artifact(source)
            finally:
                local_stack.STATE = before


if __name__ == "__main__":
    unittest.main()
