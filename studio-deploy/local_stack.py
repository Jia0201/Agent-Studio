#!/usr/bin/env python3
"""Start the isolated local Java/official-Service slice. Never migrates old databases."""

import argparse
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import urllib.request
import time
import shutil
import hashlib
import tempfile
import zipfile

from preview_environment import (
    MOBILE_PORT, WEB_PORT, check_persistent_identities, component_environment, database_settings, persistent_preview_environment,
    preview_model_endpoints, preview_port, sandbox_settings,
)
from preview_runtime import runtime_environment
from run_backend import KNOWLEDGE_TOKEN_ENV, LOCAL_DOCKER, SCRIPTS, SCRIPT_CALLER_KEY, session_mode

ROOT = Path(__file__).resolve().parents[1]
STATE = ROOT / ".local/v2-runtime"
AGENTSCOPE_TAG = json.loads((ROOT / "studio-agent-java/components.lock.json").read_text())["tag"]
AGENTSCOPE_VERSION = AGENTSCOPE_TAG.removeprefix("v")
UPSTREAM = ROOT / ".local/upstream" / f"agentscope-java-{AGENTSCOPE_TAG}"
RUNTIME_MAIN = "io.agentstudio.agent.runtime.gateway.AgentRuntimeMain"


def default_components(action, settings):
    components = {"platform", "fixtures", "mcp", "control", "data", "scheduler", "gateway",
                  "observability", "eval", "knowledge"}
    # Stop and status must still work if the original configuration has been removed.
    if action != "start" or session_mode(settings) != "off":
        components.add("runtime")
    if action == "start" and session_mode(settings) == "execution":
        components.difference_update({"control", "data", "scheduler", "gateway"})
    return components


def check_runtime_health(env, health):
    if not isinstance(health, dict) or health.get("sessionIsolation") != session_mode(env):
        raise RuntimeError("Runtime session isolation does not match the selected mode")


def private_json(path, value):
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as stream:
        json.dump(value, stream)


def ensure_knowledge_identity(state: Path, inherited: dict[str, str]) -> None:
    """Initialize one loopback identity for separately launched platform and knowledge processes."""
    state.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = state / "preview-knowledge-link.env"
    if KNOWLEDGE_TOKEN_ENV in inherited or path.exists() or path.is_symlink():
        return
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as stream:
        stream.write(f"{KNOWLEDGE_TOKEN_ENV}={secrets.token_urlsafe(48)}\n")


def model_gateway_environment(name: str, state: Path, inherited: dict[str, str]) -> dict[str, str]:
    """Only server-side model callers receive this role-specific file reference."""
    if name not in {"platform", "runtime", "data"}:
        return {}
    path = state / "model-gateway-token"
    if not path.exists() and not path.is_symlink():
        with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as stream:
            stream.write(secrets.token_urlsafe(48))
    if (path.is_symlink() or not path.is_file() or path.stat().st_uid != os.getuid()
            or path.stat().st_mode & 0o777 != 0o600):
        raise ValueError("Invalid private model gateway identity")
    env = {"STUDIO_MODEL_GATEWAY_TOKEN_FILE": str(path.resolve()),
           "STUDIO_MODEL_GATEWAY_PORT": preview_port("model-gateway", inherited)}
    if name == "platform":
        env["STUDIO_MODEL_ALLOWED_ENDPOINTS"] = preview_model_endpoints(state, platform=True)
    return env


def check_runtime_settings(platform, runtime):
    if session_mode(platform) != "off" and "STUDIO_AGENT_RUNTIME_PORT" in runtime:
        expected = "http://127.0.0.1:" + runtime["STUDIO_AGENT_RUNTIME_PORT"]
        if any(platform.get(key) != expected for key in (
                "STUDIO_TRUSTED_GATEWAY_ORIGIN", "STUDIO_TRUSTED_DATAPLANE_ORIGIN")):
            raise ValueError("Platform and runtime gateway ports must match")
    if (session_mode(platform) != session_mode(runtime)
            or platform.get(SCRIPT_CALLER_KEY) != runtime.get(SCRIPT_CALLER_KEY)
            or any(platform.get(k, "false") != runtime.get(k, "false") for k in (LOCAL_DOCKER, SCRIPTS))):
        raise ValueError("Platform and runtime sandbox settings must match")


def write_web_identity(state, identity):
    """The Vite bridge only needs the controlled platform principal."""
    with tempfile.NamedTemporaryFile("w", dir=state, delete=False) as stream:
        temporary = Path(stream.name)
        json.dump({"platformToken": identity["platformToken"]}, stream)
    try:
        temporary.replace(state / "web-identity.json")
    finally:
        temporary.unlink(missing_ok=True)


def pinned_artifact(source):
    """A running JVM must never read a JAR overwritten by a later Maven build."""
    source = Path(source)
    if not source.is_file():
        raise SystemExit("Build artifact missing: " + str(source))
    with source.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha256").hexdigest()
    directory = STATE / "launch-artifacts"
    directory.mkdir(mode=0o700, exist_ok=True)
    destination = directory / (digest + "-" + source.name)
    if not destination.exists():
        handle, temporary = tempfile.mkstemp(dir=directory, suffix=".tmp")
        os.close(handle)
        try:
            shutil.copyfile(source, temporary)
            with open(temporary, "rb") as stream:
                if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
                    raise RuntimeError("Build changed during startup; rebuild before starting")
            os.replace(temporary, destination)
        finally:
            if os.path.exists(temporary):
                os.unlink(temporary)
    with destination.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
            raise RuntimeError("Pinned launch artifact is corrupt")
    return str(destination)


def check_persistent_jar(name, artifact):
    """Reject stale preview builds before the first process starts."""
    entry = {
        "observability": "io/agentstudio/observability/ObservabilityApplication",
        "eval": "io/agentstudio/eval/bootstrap/EvalApplication",
    }[name]
    try:
        with zipfile.ZipFile(artifact) as jar:
            files = jar.namelist()
            if (f"BOOT-INF/classes/{entry}.class" in files
                    and sum(f.startswith("BOOT-INF/lib/mysql-connector-j-") for f in files) == 1
                    and not any(f.startswith("BOOT-INF/lib/h2-") for f in files)):
                if name == "observability":
                    # Older 0.1.0 builds also contain MySQL, but lack the paged workspace API.
                    controller = "BOOT-INF/classes/io/agentstudio/observability/web/TelemetryController.class"
                    bytecode = jar.read(controller) if controller in files else b""
                    if not all(path in bytecode for path in (b"/v1/agents", b"/v1/calls")):
                        raise SystemExit("observability: missing list routes, rebuild with "
                                         "./mvnw -pl studio-observability -am verify")
                return
    except (OSError, zipfile.BadZipFile):
        pass
    raise SystemExit(f"{name}: rebuild the MySQL service JAR without the H2 test driver")


def check_platform_jar(artifact):
    check_boot_jar("platform", artifact)


def check_boot_jar(name, artifact):
    """Refuse pre-Boot packages left behind by previous local builds."""
    start_class = {
        "platform": "io.agentstudio.platform.bootstrap.PlatformApplication",
        "knowledge": "io.agentstudio.knowledge.bootstrap.KnowledgeApplication",
    }[name]
    launcher = "org.springframework.boot.loader.launch.JarLauncher"
    try:
        with zipfile.ZipFile(artifact) as jar:
            text = jar.read("META-INF/MANIFEST.MF").decode().replace("\r\n", "\n")
            headers = text.replace("\n ", "").splitlines()
            if (
                f"Start-Class: {start_class}" in headers
                and f"Main-Class: {launcher}" in headers
                and "BOOT-INF/classes/" + start_class.replace(".", "/") + ".class" in jar.namelist()
                and launcher.replace(".", "/") + ".class" in jar.namelist()
            ):
                return
    except (OSError, UnicodeDecodeError, zipfile.BadZipFile, KeyError):
        pass
    raise SystemExit(
        f"Missing or stale Spring Boot {name} JAR. "
        f"Run ./mvnw -pl studio-{name}-java -am clean verify first."
    )


def runtime_classpath(target, env):
    """Freeze all dependencies as well as the gateway before the JVM resolves lazy classes."""
    dependencies = sorted((target / "runtime-libs").glob("*.jar"))
    artifacts = [target / "studio-agent-java-0.1.0.jar", *dependencies]
    if not dependencies or any(path.is_symlink() or os.pathsep in str(path) for path in artifacts):
        raise SystemExit("Missing or invalid gateway dependencies. Rebuild studio-agent-java.")
    expected = {0: RUNTIME_MAIN.replace(".", "/") + ".class"}
    if session_mode(env) == "execution":
        for component, entry in (
            ("Harness", "io/agentscope/harness/agent/HarnessAgent.class"),
            ("Core", "io/agentscope/core/agent/RuntimeContext.class"),
        ):
            prefix = f"agentscope-{component.lower()}-"
            matches = [p for p in dependencies if p.name.startswith(prefix)]
            if [p.name for p in matches] != [f"{prefix}{AGENTSCOPE_VERSION}.jar"]:
                raise SystemExit(f"Expected one locked AgentScope {component}. Clean and rebuild studio-agent-java.")
            expected[artifacts.index(matches[0])] = entry
    paths = [pinned_artifact(path) for path in artifacts]
    try:
        for index, entry in expected.items():
            with zipfile.ZipFile(paths[index]) as jar:
                jar.getinfo(entry)
                if entry.endswith("/HarnessAgent.class"):
                    jar.getinfo(entry.removesuffix(".class") + "$Builder.class")
                    jar.getinfo("io/agentscope/harness/agent/middleware/SubagentsMiddleware.class")
                    jar.getinfo("io/agentscope/harness/agent/subagent/task/WorkspaceTaskRepository.class")
    except (OSError, zipfile.BadZipFile, KeyError):
        raise SystemExit("Invalid gateway or AgentScope JAR. Clean and rebuild studio-agent-java.") from None
    return os.pathsep.join(paths)


def process_marker(name, argv):
    if name == "control":
        return argv[0]
    if name == "runtime":
        return argv[argv.index("-cp") + 1].split(os.pathsep, 1)[0]
    return argv[-2] if name == "data" else argv[-1]


def process_matches(item, command):
    # The official dataplane loads the same plug-in JAR as the runtime.
    return bool(item["marker"]) and item["marker"] in command and (
        item["name"] != "runtime" or RUNTIME_MAIN in command.split()
    )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=["start", "stop", "status"])
    parser.add_argument(
        "--initialize-official-schema",
        action="store_true",
        help="Explicitly allow official DP schema initialization in the isolated test database; ordinary restarts only validate",
    )
    parser.add_argument(
        "--components",
        help="Comma-separated local components; never matches old studio processes",
    )
    args = parser.parse_args()
    if args.components is not None:
        selected = set(args.components.split(","))
    else:
        settings = sandbox_settings(os.environ, STATE) if args.action == "start" else {}
        selected = default_components(args.action, settings)
    if not selected or selected - {
        "platform",
        "fixtures",
        "mcp",
        "control",
        "data",
        "scheduler",
        "gateway",
        "runtime",
        "observability",
        "eval",
        "knowledge",
        "web",
        "mobile",
    }:
        raise SystemExit("Unknown component")
    pidfile = STATE / "processes.json"
    if args.action in ("stop", "status"):
        processes = json.loads(pidfile.read_text()) if pidfile.exists() else []
        for item in processes:
            if item["name"] not in selected:
                continue
            command = subprocess.run(
                ["ps", "-p", str(item["pid"]), "-o", "command="], capture_output=True, text=True
            ).stdout
            alive = process_matches(item, command)
            if args.action == "stop" and alive:
                os.kill(item["pid"], 15)
            print(
                f"{item['name']}: {'stop requested' if alive and args.action == 'stop' else 'running' if alive else 'stopped'} port={item['port']}"
            )
        return
    if pidfile.exists():
        for item in json.loads(pidfile.read_text()):
            if item["name"] not in selected:
                continue
            command = subprocess.run(
                ["ps", "-p", str(item["pid"]), "-o", "command="], capture_output=True, text=True
            ).stdout
            if process_matches(item, command):
                raise SystemExit(
                    "Existing managed stack is running; inspect status instead of duplicating processes"
                )
    platform_jar = ROOT / "studio-platform-java/target/studio-platform-java-0.1.0.jar"
    if "platform" in selected:
        check_platform_jar(platform_jar)
    db = {}
    if selected & {"platform", "data", "scheduler", "control"}:
        db = json.loads((STATE / "connections.json").read_text())
        db = database_settings(db, os.environ, selected)
    identity = {}
    if selected & {"platform", "web", "mcp", "data", "scheduler", "control", "runtime"}:
        secretfile = STATE / "service-identity.json"
        if secretfile.exists():
            identity = json.loads(secretfile.read_text())
        missing = {
            "jwt",
            "internal",
            "vault",
            "bootstrapPassword",
            "platformToken",
            "mcpAdminToken",
            "mcpConsumerToken",
            "mcpPlatformToken",
            "modelResourceToken",
        } - identity.keys()
        if missing and selected & {"platform", "web", "mcp", "data", "scheduler", "control"}:
            identity.update({key: secrets.token_urlsafe(48) for key in missing})
            temporary = secretfile.with_suffix(".new")
            private_json(temporary, identity)
            temporary.replace(secretfile)
    if "web" in selected:
        write_web_identity(STATE, identity)
    if "platform" in selected:
        principals = STATE / "principals.json"
        if not principals.exists():
            private_json(
                principals,
                [
                    {
                        "token": identity["platformToken"],
                        "tenantId": "controlled-test",
                        "workspaceId": "controlled-test",
                        "userId": "controlled-test",
                    }
                ],
            )
    java_home = os.environ.get(
        "JAVA_HOME", "/usr/local/opt/openjdk@23/libexec/openjdk.jdk/Contents/Home"
    )
    java = str(Path(java_home) / "bin/java")
    mcp_config = STATE / "mcp-config.json"
    if "mcp" in selected and not mcp_config.exists():
        smoke = STATE / "platform-smoke.json"
        if not smoke.exists():
            raise SystemExit(
                "Run the platform configuration smoke before enabling the controlled MCP binding"
            )
        scope = {
            "tenantId": "controlled-test",
            "workspaceId": "controlled-test",
            "applicationId": json.loads(smoke.read_text())["agentId"],
        }
        private_json(
            mcp_config,
            {
                "port": 18105,
                "timeoutMs": 5000,
                "storageDirectory": str(STATE / "mcp"),
                "allowedEndpoints": ["http://127.0.0.1:18106/mcp"],
                "principals": [
                    dict(scope, role="admin", token=identity["mcpAdminToken"]),
                    dict(scope, role="consumer", token=identity["mcpConsumerToken"]),
                ],
            },
        )
    if "mcp" in selected and mcp_config.exists():
        managed = json.loads(mcp_config.read_text())
        managed["platformServiceToken"] = identity["mcpPlatformToken"]
        # Explicit local fixture approval, independent of upstream tool annotations.
        managed.setdefault(
            "approvedReadOnlyPolicies", {"http://127.0.0.1:18106/mcp": ["lookup_order"]}
        )
        temporary = mcp_config.with_suffix(".new")
        private_json(temporary, managed)
        temporary.replace(mcp_config)
    programs = [
        (
            "platform",
            18100,
            [
                java,
                "-Djava.awt.headless=true",
                "-jar",
                str(platform_jar),
            ],
            {},
        )
    ]
    programs.append(
        (
            "fixtures",
            18106,
            [os.sys.executable, str(ROOT / "studio-deploy/controlled_services.py")],
            {},
        )
    )
    programs.append(
        ("mcp", 18105, [java, "-Djava.awt.headless=true", "-jar", str(ROOT / "studio-mcp/target/studio-mcp-0.1.0.jar")], {})
    )
    programs.append(
        (
            "control",
            18101,
            [
                str(UPSTREAM / "agentscope-service/aistio/aistiod"),
                "--storage-driver=postgres",
                "--log-format=json",
            ],
            {},
        )
    )
    programs.append(
        (
            "web",
            WEB_PORT,
            [
                shutil.which("node") or "node",
                str(ROOT / "studio-web/node_modules/vite/bin/vite.js"),
                "--config",
                str(ROOT / "studio-web/vite.config.ts"),
            ],
            {},
        )
    )
    programs.append(
        (
            "mobile",
            MOBILE_PORT,
            [
                shutil.which("node") or "node",
                str(ROOT / "studio-mobile/node_modules/vite/bin/vite.js"),
                "--config",
                str(ROOT / "studio-mobile/vite.config.ts"),
            ],
            {},
        )
    )
    for name, module, port, env_key in [
        ("data", "dataplane", 18102, "BUILDER_DATA_PORT"),
        ("scheduler", "scheduler", 18103, "BUILDER_SCHEDULER_PORT"),
        ("gateway", "gateway", 18104, "BUILDER_GATEWAY_PORT"),
    ]:
        artifact = str(
            UPSTREAM
            / f"agentscope-service/service-{module}/target/service-{module}-{AGENTSCOPE_VERSION}.jar"
        )
        argv = [java, "-Djava.awt.headless=true", "-Xmx512m", "-jar", artifact]
        if name == "data" and name in selected:
            plugin = ROOT / "studio-agent-java/target/studio-agent-java-0.1.0.jar"
            if not plugin.exists():
                raise SystemExit("AgentScope integration SPI must be built before startup")
            extension = (
                ROOT
                / "studio-agent-java/target/extensions"
                / f"agentscope-extensions-model-openai-{AGENTSCOPE_VERSION}.jar"
            )
            contracts = extension.parent / "studio-contracts-0.1.0.jar"
            tokenizer = extension.parent / "jtokkit-1.1.0.jar"
            if not tokenizer.exists():
                raise SystemExit("Model input tokenizer artifact is missing")
            if not contracts.exists():
                raise SystemExit("Model gateway client artifact is missing")
            if not extension.exists():
                raise SystemExit("Official OpenAI model extension artifact is missing")
            argv = [
                java,
                "-Djava.awt.headless=true",
                "-Xmx512m",
                "-Dloader.path=" + ",".join(map(str, (plugin, extension, contracts, tokenizer))),
                "-cp",
                artifact,
                "org.springframework.boot.loader.launch.PropertiesLauncher",
            ]
        programs.append(
            (
                name,
                port,
                argv,
                {
                    env_key: str(port),
                    **({"BUILDER_JPA_DDL_AUTO": "validate"} if name == "scheduler" else {}),
                },
            )
        )
    # Resolve additional services before starting any process. In particular, a
    # missing MySQL configuration must never silently launch a volatile service.
    service_envs = {}
    if selected & {"knowledge", "platform"}:
        ensure_knowledge_identity(STATE, os.environ)
    if "knowledge" in selected:
        service_envs["knowledge"] = component_environment(
            "knowledge", os.environ, root=ROOT, state=STATE, identity={}, db={}, java_home=java_home
        )
        port = int(service_envs["knowledge"]["STUDIO_KNOWLEDGE_PORT"])
        jar = ROOT / "studio-knowledge-java/target/studio-knowledge-java-0.1.0.jar"
        programs.append(("knowledge", port, [java, "-Djava.awt.headless=true", "-jar", str(jar)], {}))
    for name, module in [
        ("observability", "studio-observability"),
        ("eval", "studio-eval-java"),
    ]:
        if name in selected:
            service_envs[name] = persistent_preview_environment(
                name, os.environ, state=STATE, java_home=java_home
            )
            port = int(service_envs[name]["STUDIO_EVAL_PORT"]) if name == "eval" else 18116
            jar = ROOT / module / "target" / f"{module}-0.1.0.jar"
            programs.append((name, port, [java, "-Djava.awt.headless=true", "-jar", str(jar)], {}))
    if "runtime" in selected:
        target = ROOT / "studio-agent-java/target"
        service_envs["runtime"] = runtime_environment(
            os.environ, root=ROOT, state=STATE, identity=identity, java_home=java_home
        )
        programs.append((
            "runtime", int(service_envs["runtime"]["STUDIO_AGENT_RUNTIME_PORT"]),
            [java, "-Djava.awt.headless=true", "-cp",
             runtime_classpath(target, service_envs["runtime"]),
             RUNTIME_MAIN],
            {},
        ))
    programs = [item for item in programs if item[0] in selected]
    if "platform" in selected:
        service_envs["platform"] = component_environment(
            "platform", os.environ, root=ROOT, state=STATE, identity=identity, db=db, java_home=java_home
        )
        if "runtime" in selected:
            check_runtime_settings(service_envs["platform"], service_envs["runtime"])
            if session_mode(service_envs["platform"]) != "off":
                programs.sort(key=lambda item: item[0] != "runtime")
    check_persistent_identities(service_envs)
    if "knowledge" in selected:
        port = int(service_envs["knowledge"]["STUDIO_KNOWLEDGE_PORT"])
        if port in {18100, int(preview_port("model-gateway", os.environ))} or any(
                name != "knowledge" and other == port for name, other, _, _ in programs):
            raise ValueError("STUDIO_KNOWLEDGE_PORT conflicts with another preview service")
    pinned = []
    for name, port, argv, overrides in programs:
        launch = []
        for argument in argv:
            if argument.startswith("-Dloader.path="):
                launch.append(
                    "-Dloader.path="
                    + ",".join(pinned_artifact(p) for p in argument.split("=", 1)[1].split(","))
                )
            elif name != "runtime" and argument.endswith(".jar"):
                launch.append(pinned_artifact(argument))
            else:
                launch.append(argument)
        if name == "platform":
            check_platform_jar(launch[-1])
        if name == "knowledge":
            check_boot_jar(name, launch[-1])
        if name in ("observability", "eval"):
            check_persistent_jar(name, launch[-1])
        pinned.append((name, port, launch, overrides))
    programs = pinned
    for name, port, argv, _ in programs:
        marker = process_marker(name, argv)
        if not Path(marker).is_file():
            raise SystemExit(f"{name}: build artifact missing")
        with socket.socket() as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("127.0.0.1", port))
    processes = (
        [item for item in json.loads(pidfile.read_text()) if item["name"] not in selected]
        if pidfile.exists()
        else []
    )
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        for name, port, argv, overrides in programs:
            logfile = STATE / f"{name}.log"
            with os.fdopen(
                os.open(logfile, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600), "ab"
            ) as log:
                env = service_envs.get(name) or component_environment(
                    name,
                    os.environ,
                    root=ROOT,
                    state=STATE,
                    identity=identity,
                    db=db,
                    java_home=java_home,
                    initialize_schema=args.initialize_official_schema,
                )
                gateway = model_gateway_environment(name, STATE, os.environ)
                process = subprocess.Popen(
                    argv,
                    env=env | overrides | gateway,
                    cwd=ROOT,
                    stdin=subprocess.DEVNULL,
                    stdout=log,
                    stderr=log,
                    start_new_session=True,
                )
            processes.append(
                {
                    "name": name,
                    "pid": process.pid,
                    "port": port,
                    "marker": process_marker(name, argv),
                }
            )
            print(
                f"{name}: process started pid={process.pid} port={port}; readiness not yet verified"
            )
            # Official DP and scheduler share dp entities: never race schema creation.
            # Wait for each component's actual health before starting the next.
            health_path = (
                "/"
                if name in ("web", "mobile")
                else "/readyz"
                if name in ("observability", "eval", "knowledge")
                else "/healthz"
                if name in ("platform", "control", "mcp", "fixtures", "runtime")
                else "/actuator/health"
            )
            deadline = time.monotonic() + 180
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError(f"{name} exited; inspect redacted logs")
                try:
                    with opener.open(
                        f"http://127.0.0.1:{port}{health_path}", timeout=3
                    ) as response:
                        if response.status == 200:
                            if name == "runtime":
                                check_runtime_health(env, json.load(response))
                            break
                except (OSError, urllib.error.URLError):
                    pass
                time.sleep(1)
            else:
                raise RuntimeError(f"{name} health timeout; inspect redacted logs")
            print(f"{name}: health HTTP 200; business validation still pending")
    finally:
        if pidfile.exists():
            pidfile.unlink()
        private_json(pidfile, processes)


if __name__ == "__main__":
    main()
