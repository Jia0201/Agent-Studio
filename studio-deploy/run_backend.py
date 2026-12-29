"""Run a backend command with its versioned environment profile."""

import argparse
import json
import os
from pathlib import Path
import re
import stat
import sys
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
CONFIG = {
    "platform": "studio-platform-java/config",
    "mcp": "studio-mcp/config",
    "sandbox": "studio-sandbox/config",
    "observability": "studio-observability/config",
    "eval": "studio-eval-java/src/main/resources/application.yaml",
    "knowledge": "studio-knowledge-java/src/main/resources/application.yaml",
    **{
        role: f"studio-agent-java/config/{role}"
        for role in ("control", "dataplane", "scheduler", "gateway", "runtime")
    },
}

MODE = "STUDIO_SESSION_SANDBOX_MODE"
LOCAL_DOCKER = "STUDIO_SESSION_SANDBOX_LOCAL_DOCKER"
SCRIPTS = "STUDIO_SKILL_SANDBOX_ENABLED"
SCRIPT_CALLER_KEY = "STUDIO_SKILL_EXECUTION_TOKEN"
SESSION_NODE = {"STUDIO_SESSION_SANDBOX_URL", "STUDIO_SESSION_SANDBOX_TOKEN"}
SCRIPT_NODE = {"STUDIO_SKILL_SANDBOX_POLICY_FILE", "SKILL_SANDBOX_URL", "SKILL_SANDBOX_AUTH_KEY"}
SANDBOX_KEYS = {MODE, LOCAL_DOCKER, SCRIPTS, SCRIPT_CALLER_KEY} | SESSION_NODE | SCRIPT_NODE
RUNTIME_PAIR = {"STUDIO_AGENT_RUNTIME_TOKEN", "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN"}
NATIVE_FILE = "STUDIO_AGENT_NATIVE_INTEGRATION_FILE"
NATIVE_RESOURCE = "STUDIO_AGENT_NATIVE_RESOURCE_TOKEN"
NATIVE_ORIGINS = {
    "baseUrl": "STUDIO_TRUSTED_NATIVE_GATEWAY_ORIGIN",
    "runtimeBaseUrl": "STUDIO_TRUSTED_NATIVE_DATAPLANE_ORIGIN",
}
NATIVE_KEYS = {NATIVE_FILE, NATIVE_RESOURCE, *NATIVE_ORIGINS.values()}
LOOPBACK = {"127.0.0.1", "localhost"}


def session_mode(values):
    mode = values.get(MODE, "execution")
    if mode not in {"execution", "required", "off"}:
        raise ValueError(f"Invalid {MODE}")
    return mode


def _read_private_env(path: Path) -> str:
    # Check and read the same open file. O_NONBLOCK avoids waiting on a FIFO before fstat.
    try:
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "r", encoding="utf-8") as stream:
            info = os.fstat(stream.fileno())
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                    or info.st_nlink != 1 or stat.S_IMODE(info.st_mode) not in {0o400, 0o600}):
                raise ValueError("Unsafe production --env-file. Require one regular file owned by the service user "
                                 "with mode 0400 or 0600 and a single hard link.")
            return stream.read()
    except (OSError, UnicodeError):
        raise ValueError("Cannot read production --env-file. Use a regular UTF-8 file without symbolic links.") from None


def read_env(path, *, private=False):
    content = _read_private_env(path) if private and os.name == "posix" else path.read_text(encoding="utf-8")
    values = {}
    for number, raw in enumerate(content.splitlines(), 1):
        if not raw.strip() or raw.lstrip().startswith("#"):
            continue
        key, sep, value = raw.partition("=")
        if not sep or not re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", key):
            raise ValueError(f"{path}:{number}: expected KEY=value")
        values[key] = value
    return values


def _origin(address, *, local=False):
    try:
        uri = urlsplit(address)
        if (uri.hostname and uri.port != 0 and uri.username is None and uri.path in ("", "/")
                and "?" not in address and "#" not in address and not address.endswith(":")
                and (uri.scheme == "https" or uri.scheme == "http" and uri.hostname in LOOPBACK)
                and (not local or uri.hostname in LOOPBACK)):
            return address.removesuffix("/")
    except ValueError:
        pass
    raise ValueError("Invalid sandbox service origin")


def _platform_integration(env):
    try:
        path = Path(env["STUDIO_OFFICIAL_INTEGRATION_FILE"])
        config = json.loads(path.read_text(encoding="utf-8"))
        gateway = _origin(config["baseUrl"])
        if any(_origin(origin) != gateway for origin in (
            config["runtimeBaseUrl"], env["STUDIO_TRUSTED_GATEWAY_ORIGIN"],
            env["STUDIO_TRUSTED_DATAPLANE_ORIGIN"],
        )):
            raise ValueError()
        return [config["token"], config["internalToken"]]
    except (KeyError, TypeError, ValueError, OSError, AttributeError):
        raise ValueError("Isolated platform requires a single pinned runtime gateway") from None


def _unique_object(pairs):
    obj = dict(pairs)
    if len(obj) != len(pairs):
        raise ValueError("Duplicate integration field")
    return obj


# Configuration ownership only. Values and defaults remain in Spring configuration.
KNOWLEDGE_PEER = frozenset("STUDIO_KNOWLEDGE_ES_" + name for name in (
    "URL", "USER", "PASSWORD", "API_KEY", "CA_FILE", "CERT_FILE",
))
KNOWLEDGE_SETTINGS = KNOWLEDGE_PEER | {
    "STUDIO_KNOWLEDGE_WORKERS", "STUDIO_KNOWLEDGE_QUEUE", "STUDIO_KNOWLEDGE_CALLBACK_TIMEOUT_MS",
    "STUDIO_KNOWLEDGE_ES_INDEX_PREFIX", "STUDIO_KNOWLEDGE_ES_CONNECT_TIMEOUT_MS",
    "STUDIO_KNOWLEDGE_ES_TIMEOUT_MS", "STUDIO_KNOWLEDGE_ES_MAX_RESPONSE_BYTES",
}
KNOWLEDGE_TOKEN_ENV = "STUDIO_KNOWLEDGE_SERVICE_TOKEN"
KNOWLEDGE_LINK = {"STUDIO_KNOWLEDGE_PORT", KNOWLEDGE_TOKEN_ENV}
KNOWLEDGE_PLATFORM = KNOWLEDGE_LINK | {
    "STUDIO_KNOWLEDGE_URL", "STUDIO_KNOWLEDGE_TRUSTED_CALLBACK_ADDRESSES", "STUDIO_KNOWLEDGE_BUCKET",
    "STUDIO_KNOWLEDGE_CONNECT_TIMEOUT_MS", "STUDIO_KNOWLEDGE_PROXY_TIMEOUT_MS",
}
KNOWLEDGE_ENV = KNOWLEDGE_SETTINGS | KNOWLEDGE_LINK | {
    "STUDIO_PLATFORM_RESOURCE_URL", "STUDIO_KNOWLEDGE_BIND", "STUDIO_ENV",
    "HOME", "PATH", "USER", "LOGNAME", "LANG", "TZ", "TMPDIR", "TERM", "LC_ALL", "LC_CTYPE",
    "JAVA_HOME", "SPRING_CONFIG_ADDITIONAL_LOCATION",
}


def apply_knowledge_settings(target, inherited):
    """Never pair a file's ES credentials with an inherited destination or trust anchor."""
    if KNOWLEDGE_PEER.intersection(inherited):
        for key in KNOWLEDGE_PEER:
            target.pop(key, None)
    target.update({key: inherited[key] for key in KNOWLEDGE_SETTINGS if key in inherited})


# STUDIO_OBS_* contains both server settings and a few client-specific options.
# Keep new keys private until a consumer is explicitly declared.
OBSERVABILITY_SETTINGS = {
    "observability": frozenset({
        "HOST", "PORT", "BACKEND", "NODE_ID", "AUTO_INIT_SCHEMA", "VERIFY_SCHEMA",
        "MYSQL_HOST", "MYSQL_PORT", "MYSQL_DATABASE", "MYSQL_TLS", "MYSQL_USER", "MYSQL_PASSWORD",
        "DB_URL", "DB_USER", "DB_PASSWORD", "DB_POOL_SIZE", "DB_MIN_IDLE", "DB_CONNECTION_TIMEOUT_MS",
        "DB_VALIDATION_TIMEOUT_MS", "DB_IDLE_TIMEOUT_MS", "DB_MAX_LIFETIME_MS", "DB_INIT_FAIL_TIMEOUT_MS",
        "DB_LEAK_DETECTION_THRESHOLD_MS", "DB_STATEMENT_TIMEOUT_SECONDS", "DB_MAX_PAGE_SIZE",
        "DB_INSERT_BATCH", "DB_MAX_SEARCH_SCAN", "PRINCIPALS_FILE", "PROXY_SECRET", "TURN_SECRET",
        "INGEST_TOKEN_SHA256", "INGEST_TOKEN_TENANT", "INGEST_TOKEN_WORKSPACE", "INGEST_TOKEN_PERMISSIONS",
        "CAPTURE_CONTENT", "REDACT_PII", "MAX_PAYLOAD_CHARS", "MAX_REQUEST_BYTES", "LATENCY_THRESHOLD_MS",
        "TOKEN_SPIKE_THRESHOLD", "COST_SPIKE_USD", "TOOL_LOOP_THRESHOLD", "MAX_DEPTH_THRESHOLD",
    }),
    "platform": frozenset({
        "URL", "PROXY_ENABLED", "PROXY_SECRET", "TURN_SECRET", "RUN_EXPORT_ENABLED", "INGEST_FILE",
        "CONNECT_TIMEOUT_MS", "TIMEOUT_MS", "MAX_RESPONSE_BYTES",
    }),
    "eval": frozenset({"PROXY_SECRET"}),
    "runtime": frozenset({"DEBUG_REDACT_PII"}),
}


EVALUATION_SETTINGS = {
    "platform": frozenset({
        "PORT", "MAX_REQUEST_BYTES", "PROXY_ENABLED", "URL", "SERVICE_TOKEN", "CONNECT_TIMEOUT_MS",
        "PROXY_TIMEOUT_MS", "MAX_RESPONSE_BYTES", "SEED_PROMPT", "JUDGE_PROMPT", "MODEL_TIMEOUT_MS",
        "ROLE_TIMEOUT_MS", "TARGET_TIMEOUT_MS", "REPORT_BATCH_SIZE",
    }),
    "eval": frozenset({
        "PORT", "MAX_REQUEST_BYTES", "BIND", "AUTH_TOKEN_SHA256", "TRUSTED_INGRESS_ADDRESSES",
        "HTTP_BACKLOG", "HTTP_THREADS", "HTTP_QUEUE_CAPACITY", "HTTP_STOP_SECONDS", "HTTP_SHUTDOWN_SECONDS",
        "DB_URL", "DB_USER", "DB_PASSWORD", "DB_AUTO_INIT", "DB_POOL_SIZE", "DB_MIN_IDLE",
        "DB_CONNECTION_TIMEOUT_MS", "DB_VALIDATION_TIMEOUT_MS", "DB_IDLE_TIMEOUT_MS", "DB_MAX_LIFETIME_MS",
        "DB_INIT_FAIL_TIMEOUT_MS", "DB_STATEMENT_TIMEOUT_SECONDS", "DB_MAX_PAGE_SIZE", "DB_INSERT_BATCH",
        "DB_READ_BATCH", "MIGRATION_BATCH", "MIGRATION_SOURCE", "EMIT_TELEMETRY", "OBSERVABILITY_CONNECT_TIMEOUT_MS",
        "TELEMETRY_TIMEOUT_MS", "TRACE_MAX_BYTES", "TRACE_TIMEOUT_MS",
    }),
}


def _model_gateway_setting(service: str, key: str) -> bool:
    if key in {"STUDIO_MODEL_GATEWAY_PORT", "STUDIO_MODEL_GATEWAY_TOKEN", "STUDIO_MODEL_GATEWAY_TOKEN_FILE"}:
        return service in {"platform", "runtime", "dataplane"}
    return service == "platform" and key in {
        "STUDIO_MODEL_GATEWAY_THREADS", "STUDIO_MODEL_GATEWAY_QUEUE",
        "STUDIO_MODEL_GATEWAY_KEEPALIVE_SECONDS", "STUDIO_MODEL_GATEWAY_MAX_REQUEST_BYTES",
    }


def _service_setting(service: str, key: str) -> bool:
    # A private env file may contain mixed-case names even on Windows.
    if key.upper().startswith("STUDIO_OBS_"):
        return key.removeprefix("STUDIO_OBS_") in OBSERVABILITY_SETTINGS.get(service, ())
    if key.upper().startswith("STUDIO_OBSERVABILITY_"):
        return service == "eval" and key in {"STUDIO_OBSERVABILITY_URL", "STUDIO_OBSERVABILITY_TOKEN"}
    if key.startswith("STUDIO_MODEL_GATEWAY_"):
        return _model_gateway_setting(service, key)
    if key.startswith("STUDIO_EVAL_"):
        return key.removeprefix("STUDIO_EVAL_") in EVALUATION_SETTINGS.get(service, ())
    if service == "eval" and key.startswith(("STUDIO_", "BUILDER_", "AISTIO_")):
        return key.startswith("STUDIO_LOG_") or key in {
            "STUDIO_ENV", "STUDIO_SNOWFLAKE_NODE", "STUDIO_PLATFORM_URL", "STUDIO_PLATFORM_TOKEN",
        }
    return True


def service_environment(service, values):
    """Keep broker and gateway credentials confined to the services that use them."""
    if service in {"platform", "knowledge"} and KNOWLEDGE_TOKEN_ENV in values:
        token = values[KNOWLEDGE_TOKEN_ENV]
        if not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", token):
            raise ValueError("Invalid knowledge service credential")
        if any(token == values.get(key) for key in (
                "STUDIO_PLATFORM_RESOURCE_TOKEN", "STUDIO_EVAL_SERVICE_TOKEN", "STUDIO_OBS_PROXY_SECRET",
                "STUDIO_MODEL_GATEWAY_TOKEN", "STUDIO_KNOWLEDGE_ES_API_KEY", "STUDIO_KNOWLEDGE_ES_PASSWORD",
                *RUNTIME_PAIR)):
            raise ValueError("Independent knowledge service credential required")
    if service == "knowledge":
        return {key: value for key, value in values.items()
                if key in KNOWLEDGE_ENV or key.startswith("STUDIO_LOG_")}
    if service == "sandbox":
        allowed = {"PATH", "HOME", "TMPDIR", "LANG", "LC_ALL", "TZ", "VIRTUAL_ENV",
                   "PYTHONDONTWRITEBYTECODE", "PYTHONUNBUFFERED", "SSL_CERT_FILE", "SSL_CERT_DIR",
                   "STUDIO_ENV", LOCAL_DOCKER, SCRIPTS, "STUDIO_SESSION_SANDBOX_TOKEN",
                   "STUDIO_SESSION_SANDBOX_IMAGE", "STUDIO_SESSION_SANDBOX_APPROVED_IMAGES",
                   "STUDIO_SESSION_SANDBOX_MAX_SESSIONS", "STUDIO_SESSION_SANDBOX_STEP_TIMEOUT_SECONDS",
                   "STUDIO_SESSION_SANDBOX_PENDING_TTL_SECONDS", "STUDIO_SESSION_SANDBOX_IDLE_TTL_SECONDS",
                   "STUDIO_SESSION_SANDBOX_REAP_INTERVAL_SECONDS",
                   "SKILL_SANDBOX_AUTH_KEY", "SKILL_SANDBOX_APPROVED_IMAGES", "STUDIO_SANDBOX_WORKSPACE_ROOT",
                   "SKILL_SANDBOX_CONTROL_PLANE_URL", "SESSION_PROBE_IMAGE", "SESSION_PROBE_APPROVED_IMAGES"}
        return {key: value for key, value in values.items() if key in allowed or key.startswith("UVICORN_")}
    env = {
        key: value for key, value in values.items()
        if not key.startswith(("STUDIO_SESSION_SANDBOX_", "STUDIO_SKILL_SANDBOX_", "SKILL_SANDBOX_"))
        and (not key.startswith("STUDIO_KNOWLEDGE_")
             or service == "platform" and key in KNOWLEDGE_PLATFORM)
        and key != "STUDIO_SANDBOX_WORKSPACE_ROOT"
        and key != SCRIPT_CALLER_KEY and (service == "runtime" or key not in RUNTIME_PAIR)
        and (service == "platform" or key != "STUDIO_OFFICIAL_INTEGRATION_FILE")
        and (service == "runtime" or key not in {"STUDIO_RUNTIME_REDIS_FILE", "STUDIO_RUNTIME_STORAGE_FILE",
                                                 "STUDIO_RUNTIME_SECRETS_DIR"})
        and (service == "platform" or key != "STUDIO_PLATFORM_REDIS_FILE")
        and key not in {"STUDIO_PI_NODE", "STUDIO_PI_SDK_DIR"}
        and key not in NATIVE_KEYS and key != "STUDIO_AGENT_NATIVE_TOOLS" and _service_setting(service, key)
    }
    if service not in {"platform", "runtime"}:
        return env
    mode = session_mode(values)
    # The JVM defaults to execution, so even a deliberate off must survive filtering.
    env[MODE] = mode
    for switch in (LOCAL_DOCKER, SCRIPTS):
        if values.get(switch, "false") not in {"true", "false"}:
            raise ValueError(f"Invalid {switch}")
    scripts = values.get(SCRIPTS) == "true"
    local = values.get(LOCAL_DOCKER) == "true"
    if mode != "execution":
        env.pop("STUDIO_RUNTIME_STORAGE_FILE", None)
        env.pop("STUDIO_RUNTIME_REDIS_FILE", None)
    if mode == "off":
        if scripts or local:
            raise ValueError("Native services cannot use sandbox execution options")
        return env

    allowed = {LOCAL_DOCKER, SCRIPTS}
    credentials = [env.get("STUDIO_PLATFORM_RESOURCE_TOKEN")]
    # Neither isolated role needs the official proxy or the local Pi store.
    env = {k: v for k, v in env.items() if not k.startswith(
        ("STUDIO_AGENT_AGENTSCOPE_", "STUDIO_AGENT_PI_", "STUDIO_PI_", "BUILDER_", "AISTIO_", "DOCKER_")
    )}
    if scripts:
        allowed.add(SCRIPT_CALLER_KEY)
        credentials.append(values.get(SCRIPT_CALLER_KEY))
    if service == "runtime":
        env = {k: v for k, v in env.items() if not k.startswith(("STUDIO_MYSQL_", "STUDIO_TEST_"))
               and k not in {"STUDIO_MCP_PLATFORM_TOKEN", "STUDIO_RESOURCE_KEY_FILE",
                             "STUDIO_ACCOUNT_CONFIG_FILE", "STUDIO_ASSET_CONFIG_FILE",
                             "STUDIO_PRINCIPALS_FILE", "STUDIO_MCP_CONFIG_FILE"}}
        if mode == "execution":
            for key in ("STUDIO_PI_NODE", "STUDIO_PI_SDK_DIR"):
                if key in values:
                    env[key] = values[key]
        host = env.get("STUDIO_AGENT_RUNTIME_HOST")
        credentials.extend(values.get(key) for key in RUNTIME_PAIR)
        if mode == "required":
            allowed.update(SESSION_NODE)
            credentials.append(values.get("STUDIO_SESSION_SANDBOX_TOKEN"))
            _origin(values.get("STUDIO_SESSION_SANDBOX_URL", ""), local=local)
        platform = _origin(env.get("STUDIO_PLATFORM_RESOURCE_URL", ""))
        if urlsplit(platform).hostname not in LOOPBACK and platform != env.get("STUDIO_TRUSTED_PLATFORM_ORIGIN"):
            raise ValueError("Missing trusted platform origin")
    else:
        host = env.get("STUDIO_PLATFORM_BIND_ADDRESS")
        credentials.extend(_platform_integration(env))
        if scripts:
            allowed.update(SCRIPT_NODE)
            credentials.append(values.get("SKILL_SANDBOX_AUTH_KEY"))
            _origin(values.get("SKILL_SANDBOX_URL", ""), local=local)
            if not values.get("STUDIO_SKILL_SANDBOX_POLICY_FILE"):
                raise ValueError("Missing STUDIO_SKILL_SANDBOX_POLICY_FILE")
    if local and (host not in LOOPBACK or env["STUDIO_ENV"] not in {"development", "test"}):
        raise ValueError("Local Docker requires a loopback test profile")
    if mode == "required" and scripts and values.get("STUDIO_SESSION_SANDBOX_TOKEN") and (
            values["STUDIO_SESSION_SANDBOX_TOKEN"] == values.get("SKILL_SANDBOX_AUTH_KEY")):
        raise ValueError("Shared sandbox node credential")
    if (not all(isinstance(v, str) and re.fullmatch(r"[!-~]{32,4096}", v) for v in credentials)
            or len(set(credentials)) != len(credentials)):
        raise ValueError("Missing, invalid or reused isolated service credential")
    return env | {key: values[key] for key in allowed if key in values}


def profile_values(service, profile, private_file, inherited):
    if profile not in {"development", "test", "production"}:
        raise ValueError("STUDIO_ENV must be development, test or production")
    # Spring Config Data owns YAML, profile selection and deployment overrides.
    # Re-exporting its defaults here would give them environment-variable priority.
    source = ROOT / CONFIG[service]
    values = {} if source.suffix == ".yaml" else read_env(source / f"{profile}.env")
    if private_file:
        values.update(read_env(private_file, private=profile == "production"))
    if service == "knowledge":
        apply_knowledge_settings(values, inherited)
    values.update(inherited)
    values["STUDIO_ENV"] = profile
    return values


def environment(service, profile, private_file, inherited):
    return service_environment(service, profile_values(service, profile, private_file, inherited))


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("service", choices=CONFIG.keys())
    parser.add_argument(
        "--profile",
        choices=["development", "test", "production"],
        default=os.getenv("STUDIO_ENV", "development"),
    )
    parser.add_argument("--env-file", type=Path)
    split = argv.index("--") if "--" in argv else len(argv)
    args = parser.parse_args(argv[:split])
    command = argv[split + 1 :]
    if not command:
        parser.error("supply the command after --")
    try:
        env = environment(args.service, args.profile, args.env_file, os.environ)
        os.execvpe(command[0], command, env)
    except (OSError, ValueError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main(sys.argv[1:])
