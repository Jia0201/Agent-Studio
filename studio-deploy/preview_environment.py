"""Build per-process environments for the isolated loopback preview."""

import hashlib
import hmac
import os
from pathlib import Path
import re
import stat
from urllib.parse import quote, urlsplit

from run_backend import (
    KNOWLEDGE_SETTINGS, KNOWLEDGE_TOKEN_ENV, NATIVE_FILE, SANDBOX_KEYS, apply_knowledge_settings,
    environment, profile_values, read_env, service_environment, session_mode,
)

WEB_PORT = 5180
MOBILE_PORT = 5181
WEB_ORIGIN = f"http://127.0.0.1:{WEB_PORT}"
MOBILE_ORIGIN = f"http://127.0.0.1:{MOBILE_PORT}"

# Do not pass the developer's shell, other services' secrets or proxy variables to children.
SYSTEM = {"HOME", "PATH", "USER", "LOGNAME", "LANG", "TZ", "TMPDIR", "TERM", "LC_ALL", "LC_CTYPE"}
MYSQL_INTERFACE = "STUDIO_MYSQL_NETWORK_INTERFACE"
MYSQL_COMPRESSION = "STUDIO_MYSQL_WIRE_COMPRESSION"
PLATFORM_OVERRIDES = {
    "STUDIO_KNOWLEDGE_CONNECT_TIMEOUT_MS", "STUDIO_KNOWLEDGE_PROXY_TIMEOUT_MS",
    "STUDIO_AGENT_STREAM_TIMEOUT_MS", "STUDIO_AGENT_STREAM_CONCURRENCY", "STUDIO_AGENT_STREAM_PER_KEY",
    "STUDIO_AGENT_RATE_ACTIVE_KEYS", "STUDIO_AGENT_RATE_IDLE_SECONDS",
    "STUDIO_AGENT_EVENT_WS_PORT", "STUDIO_AGENT_EVENT_WS_PENDING_LIMIT", "STUDIO_AGENT_EVENT_WS_PENDING_SECONDS",
    "STUDIO_AGENT_EVENT_WS_CONNECT_SECONDS", "STUDIO_AGENT_EVENT_WS_SEND_SECONDS", "STUDIO_AGENT_EVENT_WS_ACK_SECONDS",
    "STUDIO_AGENT_EVENT_WS_PING_SECONDS", "STUDIO_AGENT_EVENT_WS_RECONNECTS", "STUDIO_AGENT_EVENT_WS_BACKOFF_MS",
    "STUDIO_SNOWFLAKE_NODE",
    "STUDIO_LOG_DIR",
    "STUDIO_LOG_LEVEL",
    "STUDIO_LOG_HISTORY_DAYS",
    "STUDIO_LOG_FILE_SIZE",
    "STUDIO_LOG_CAP",
    "STUDIO_SLOW_REQUEST_MS",
    "STUDIO_MODEL_RECOVERY_ENABLED",
    MYSQL_INTERFACE,
    MYSQL_COMPRESSION,
    "STUDIO_MYSQL_POOL_MAX",
    "STUDIO_MYSQL_POOL_MIN_IDLE",
    "STUDIO_MYSQL_POOL_TIMEOUT_MS",
    "STUDIO_MYSQL_POOL_VALIDATION_TIMEOUT_MS",
    "STUDIO_MYSQL_POOL_INITIALIZATION_FAIL_TIMEOUT_MS",
    "STUDIO_FIXED_TEAM_ENABLED",
    "STUDIO_EXECUTION_STRATEGIES_ENABLED",
    "STUDIO_BUILDER_SESSION_SANDBOX_REQUIRED",
    "STUDIO_CONFIRM_TEAM_DELEGATION",
    "STUDIO_FIXED_MEMORY_ENABLED",
    "STUDIO_SKILL_REFERENCES_ENABLED",
    "STUDIO_SKILL_RUFF_PATH",
    "STUDIO_KNOWLEDGE_BUCKET",
    "STUDIO_ASSET_MAX_BYTES",
    "STUDIO_ASSET_ACCOUNT_MAX_BYTES",
    "STUDIO_ASSET_OCR_NODE",
    "STUDIO_ASSET_OCR_MODULES",
    "ASSET_MAX_BYTES",
    "ASSET_ACCOUNT_MAX_BYTES",
}


def _base_model_endpoints(state: Path) -> str:
    """Preview endpoints shared with the legacy data plane."""
    endpoints = ["http://127.0.0.1:18107/v1"]
    approval = state / "openai-responses.endpoint"
    if approval.exists():
        url = "https://api.openai.com/v1/responses"
        if approval.is_symlink() or approval.read_text(encoding="utf-8").strip() != url:
            raise ValueError("Invalid OpenAI Responses preview endpoint")
        endpoints.append(url)
    return ",".join(endpoints)


def _approved_model_endpoint(path: Path, expected: str) -> bool:
    """Accept only the predefined HTTPS endpoint, never an arbitrary local file value."""
    def open_approval(name: str, flags: int) -> int:
        return os.open(name, flags | os.O_NOFOLLOW | os.O_NONBLOCK)

    try:
        with open(path, "rb", opener=open_approval) as stream:
            info = os.fstat(stream.fileno())
            if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                    or info.st_mode & 0o077 or info.st_nlink != 1 or info.st_size > 128
                    or stream.read(129).strip() != expected.encode("ascii")):
                raise ValueError(f"Invalid preview endpoint approval: {path.name}")
    except FileNotFoundError:
        return False
    except OSError:
        raise ValueError(f"Invalid preview endpoint approval: {path.name}") from None
    return True


_PLATFORM_MODEL_ENDPOINTS = {
    "qwen-public-cn-models": "https://dashscope.aliyuncs.com/compatible-mode/v1/models",
    "qwen-public-cn-embedding": "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings",
    "qwen-public-cn-multimodal-embedding": (
        "https://dashscope.aliyuncs.com/api/v1/services/embeddings/multimodal-embedding/multimodal-embedding"
    ),
    "qwen-public-cn-rerank": "https://dashscope.aliyuncs.com/api/v1/services/rerank/text-rerank/text-rerank",
}


def preview_model_endpoints(state: Path, *, platform: bool = False) -> str:
    """Only the platform queries the provider directory. Chat routes are shared with runtime."""
    endpoints = [_base_model_endpoints(state)]
    chat = "https://api.deepseek.com/chat/completions"
    if _approved_model_endpoint(state / "deepseek-chat.endpoint", chat):
        endpoints.append(chat)
    if platform:
        for name, url in _PLATFORM_MODEL_ENDPOINTS.items():
            if _approved_model_endpoint(state / f"{name}.endpoint", url):
                endpoints.append(url)
    return ",".join(endpoints)


def database_settings(db, inherited, selected):
    """The new bootstrap writes endpoint metadata only. Old local settings are read-only."""
    settings = dict(db)
    for service, needed in (("mysql", {"platform"}), ("postgres", {"data", "scheduler", "control"})):
        if not selected.intersection(needed):
            continue
        for field in ("User", "Password"):
            name = f"STUDIO_TEST_{service.upper()}_{field.upper()}"
            key = service + field
            if inherited.get(name):
                settings[key] = inherited[name]
            if not settings.get(key):
                raise ValueError("Missing " + name)
    validate_databases(settings)
    return settings


def validate_databases(db):
    if (
        urlsplit(db["postgresUrl"].removeprefix("jdbc:")).path != "/agent_studio_v2_test"
        or urlsplit(db["mysqlUrl"].removeprefix("jdbc:")).path != "/agent_studio_test"
    ):
        raise ValueError("Refusing non-test database configuration")


def _private_settings(name, state):
    path = state / f"preview-{name}.env"
    if path.exists() or path.is_symlink():
        info = path.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                or info.st_mode & 0o077 or info.st_nlink != 1):
            raise ValueError(f"Unsafe preview configuration for {name}")
        return read_env(path)
    return {}


def _turn_access(state, settings):
    """Share the opt-in file only between the workbench platform and observation service."""
    turn = _private_settings("obs-turn", state)
    if not turn:
        return {}
    key = "STUDIO_OBS_TURN_SECRET"
    if turn.keys() != {key} or not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", turn[key]):
        raise ValueError("Invalid private observation turn configuration")
    if not settings.get("STUDIO_OBS_PROXY_SECRET") or turn[key] in settings.values():
        raise ValueError("Observation turn access requires independent signing keys")
    return turn


def preview_port(service, inherited):
    # The preview supervisor needs the listen port before it starts the JVM.
    # Accept one unambiguous scalar in the common document, never arbitrary YAML.
    deploy = Path(__file__).resolve().parent
    key, path = {
        "eval": ("STUDIO_EVAL_PORT", deploy / "application.yaml"),
        "knowledge": ("STUDIO_KNOWLEDGE_PORT", deploy / "application.yaml"),
        "model-gateway": ("STUDIO_MODEL_GATEWAY_PORT", deploy / "application.yaml"),
        "runtime": ("STUDIO_AGENT_RUNTIME_PORT",
                    deploy.parent / "studio-agent-java/src/main/resources/runtime/application.yaml"),
    }[service]
    value = inherited.get(key)
    if value is None:
        source = path.read_text(encoding="utf-8")
        ports = re.findall(rf"^{key}:[ \t]*([^\n]*)$", source, re.MULTILINE)
        value = ports[0].strip() if len(ports) == 1 else ""
    if not re.fullmatch(r"[1-9][0-9]{0,4}", value) or int(value) > 65535:
        raise ValueError(f"Invalid {key}")
    return value


def _knowledge_link(state, inherited):
    """Read only the shared identity. ES credentials stay in the knowledge service's own file."""
    link = _private_settings("knowledge-link", state)
    if link.keys() - {KNOWLEDGE_TOKEN_ENV}:
        raise ValueError("Unknown private preview knowledge link")
    if KNOWLEDGE_TOKEN_ENV in inherited:
        link[KNOWLEDGE_TOKEN_ENV] = inherited[KNOWLEDGE_TOKEN_ENV]
    if link:
        link["STUDIO_KNOWLEDGE_PORT"] = preview_port("knowledge", inherited)
    return link


def _knowledge_environment(state, inherited, common, java_home):
    settings = _private_settings("knowledge", state)
    if settings.keys() - KNOWLEDGE_SETTINGS:
        raise ValueError("Unknown private preview knowledge setting")
    apply_knowledge_settings(settings, inherited)
    link = _knowledge_link(state, inherited)
    if KNOWLEDGE_TOKEN_ENV not in link:
        raise ValueError("Missing knowledge service credential")
    settings.update(STUDIO_KNOWLEDGE_BIND="127.0.0.1", JAVA_HOME=java_home,
                    STUDIO_PLATFORM_RESOURCE_URL="http://127.0.0.1:18100")
    return environment("knowledge", "test", None, common | settings | link)


def _platform_links(state, inherited):
    """Only the local Java platform receives its MySQL settings and proxy credentials."""
    links = _private_settings("platform", state)
    if "STUDIO_EVAL_SERVICE_TOKEN" in inherited:
        links["STUDIO_EVAL_SERVICE_TOKEN"] = inherited["STUDIO_EVAL_SERVICE_TOKEN"]
    if links.keys() - {
        "STUDIO_OBS_PROXY_SECRET", "STUDIO_EVAL_SERVICE_TOKEN", "STUDIO_OBS_INGEST_FILE",
        MYSQL_INTERFACE, MYSQL_COMPRESSION, "STUDIO_KNOWLEDGE_BUCKET",
    }:
        raise ValueError("Unknown private preview platform link")
    for key in ("STUDIO_OBS_PROXY_SECRET", "STUDIO_EVAL_SERVICE_TOKEN"):
        if key in links and not re.fullmatch(r"[A-Za-z0-9_-]{32,128}", links[key]):
            raise ValueError("Invalid preview link secret")
    if "STUDIO_OBS_PROXY_SECRET" in links:
        links.update(STUDIO_OBS_PROXY_ENABLED="true", STUDIO_OBS_URL="http://127.0.0.1:18116")
    if "STUDIO_EVAL_SERVICE_TOKEN" in links:
        if links.get("STUDIO_OBS_PROXY_SECRET") == links["STUDIO_EVAL_SERVICE_TOKEN"]:
            raise ValueError("Independent service keys required")
        links.update(STUDIO_EVAL_PROXY_ENABLED="true", STUDIO_EVAL_PORT=preview_port("eval", inherited))
    if "STUDIO_OBS_INGEST_FILE" in links:
        path = Path(links["STUDIO_OBS_INGEST_FILE"])
        if path != state / "preview-obs-ingest.json" or "STUDIO_OBS_PROXY_SECRET" not in links:
            raise ValueError("Invalid observation ingest file setting")
        info = path.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                or info.st_mode & 0o077 or info.st_nlink != 1):
            raise ValueError("Unsafe observation ingest file")
        links["STUDIO_OBS_RUN_EXPORT_ENABLED"] = "true"
    links.update(_turn_access(state, links))
    knowledge = _knowledge_link(state, inherited)
    if knowledge:
        links.update(knowledge)
        links["STUDIO_KNOWLEDGE_URL"] = "http://127.0.0.1:" + knowledge["STUDIO_KNOWLEDGE_PORT"]
    return links


def sandbox_settings(inherited, state):
    settings = _private_settings("sandbox", state)
    keys = SANDBOX_KEYS | {NATIVE_FILE}
    if settings.keys() - keys:
        raise ValueError("Unknown preview sandbox setting")
    return settings | {key: inherited[key] for key in keys if key in inherited}


def persistent_preview_environment(name, inherited, *, state, java_home):
    """The persistent launcher must never substitute the H2 unit-test database."""
    prefix, schema, node_key = {
        "observability": ("STUDIO_OBS", "studio_obs_test", "STUDIO_OBS_NODE_ID"),
        "eval": ("STUDIO_EVAL", "studio_eval_test", "STUDIO_SNOWFLAKE_NODE"),
    }[name]
    settings = _private_settings(name, state)

    keys = [prefix + suffix for suffix in ("_DB_URL", "_DB_USER", "_DB_PASSWORD")] + [node_key]
    values = {key: inherited.get(key, settings.get(key, "")) for key in keys}
    for key, value in values.items():
        if not value.strip():
            raise ValueError(f"{name} requires {key} for persistent MySQL preview")
    user = values[prefix + "_DB_USER"]
    if not re.fullmatch(r"[A-Za-z0-9_.-]{1,32}", user) or user.lower() in {"root", "sa"}:
        raise ValueError(f"{name} requires a dedicated MySQL user")
    # Only accept explicit TLS and a single, dedicated test schema, never an application URL.
    match = re.fullmatch(
        r"jdbc:mysql://[A-Za-z0-9.-]+(?::([0-9]{1,5}))?/" + schema
        + r"\?sslMode=(?:VERIFY_IDENTITY|REQUIRED)", values[prefix + "_DB_URL"]
    )
    if not match or not 1 <= int(match[1] or "3306") <= 65535:
        raise ValueError(f"Expected a TLS MySQL URL for {schema}")
    if not re.fullmatch(r"[1-9][0-9]{0,3}", values[node_key]) or int(values[node_key]) > 1023:
        raise ValueError(f"Invalid {node_key}")
    env = environment(name, "test", None, {k: inherited[k] for k in SYSTEM if k in inherited})
    env.update(values)
    env["JAVA_HOME"] = java_home
    if name == "observability":
        service_keys = ("STUDIO_OBS_PRINCIPALS_FILE", "STUDIO_OBS_PROXY_SECRET", "STUDIO_OBS_INGEST_TOKEN_SHA256")
        env.update(STUDIO_OBS_AUTO_INIT_SCHEMA="false", STUDIO_OBS_VERIFY_SCHEMA="true",
                   STUDIO_OBS_CAPTURE_CONTENT="false", STUDIO_OBS_REDACT_PII="true")
    else:
        service_keys = ("STUDIO_EVAL_AUTH_TOKEN_SHA256", "STUDIO_OBSERVABILITY_TOKEN", "STUDIO_OBS_PROXY_SECRET")
        env["STUDIO_EVAL_PORT"] = preview_port("eval", inherited)
    for key in service_keys:
        if key in inherited or key in settings:
            value = inherited.get(key, settings.get(key))
            if not value.strip():
                raise ValueError(f"Empty {key}")
            env[key] = value
    if name == "observability":
        env.update(_turn_access(state, env))
    return env


def check_persistent_identities(services):
    obs, evaluation = services.get("observability"), services.get("eval")
    platform = services.get("platform", {})
    knowledge = services.get("knowledge")
    if platform and knowledge:
        token = knowledge.get(KNOWLEDGE_TOKEN_ENV, "")
        if (not token or not hmac.compare_digest(token, platform.get(KNOWLEDGE_TOKEN_ENV, ""))
                or platform.get("STUDIO_KNOWLEDGE_PORT") != knowledge.get("STUDIO_KNOWLEDGE_PORT")):
            raise ValueError("Knowledge service link mismatch")
    if obs is not None:
        if platform and not hmac.compare_digest(
                platform.get("STUDIO_OBS_TURN_SECRET", ""), obs.get("STUDIO_OBS_TURN_SECRET", "")):
            raise ValueError("Observation turn keys do not match")
        for caller in (platform, evaluation or {}):
            key = caller.get("STUDIO_OBS_PROXY_SECRET")
            if key and not hmac.compare_digest(key.encode(), obs.get("STUDIO_OBS_PROXY_SECRET", "").encode()):
                raise ValueError("Observation signing keys do not match")
    if evaluation is not None and "STUDIO_EVAL_SERVICE_TOKEN" in platform:
        expected = hashlib.sha256(platform["STUDIO_EVAL_SERVICE_TOKEN"].encode()).hexdigest()
        if not hmac.compare_digest(expected, evaluation.get("STUDIO_EVAL_AUTH_TOKEN_SHA256", "").lower()):
            raise ValueError("Evaluation service credentials do not match")
    if obs and evaluation and obs["STUDIO_OBS_DB_USER"] == evaluation["STUDIO_EVAL_DB_USER"]:
        raise ValueError("Separate MySQL users required for observability and eval")
    nodes = [
        env[key] for name, key in (("observability", "STUDIO_OBS_NODE_ID"),
                                  ("eval", "STUDIO_SNOWFLAKE_NODE"),
                                  ("platform", "STUDIO_SNOWFLAKE_NODE"))
        if (env := services.get(name)) and key in env
    ]
    if len(nodes) != len(set(nodes)):
        raise ValueError("Separate Snowflake node IDs required for each service")


def component_environment(
    name, inherited, *, root: Path, state: Path, identity, db, java_home, initialize_schema=False
):
    common = {k: inherited[k] for k in SYSTEM if k in inherited}
    if name == "knowledge":
        return _knowledge_environment(state, inherited, common, java_home)
    if name == "fixtures":
        return common
    if name == "mobile":
        return common | {
            "STUDIO_MOBILE_API_TARGET": "http://127.0.0.1:18100",
            "VITE_STUDIO_PARENT_ORIGINS": WEB_ORIGIN,
        }
    if name == "web":
        if inherited.get("STUDIO_ENABLE_CONTROLLED_ENTRY") == "true":
            common["STUDIO_ENABLE_CONTROLLED_ENTRY"] = "true"
        common["VITE_STUDIO_H5_URL"] = MOBILE_ORIGIN + "/"
        common["STUDIO_LOCAL_IDENTITY_FILE"] = str(state / "web-identity.json")
        if (state / "accounts.json").is_file():
            common["STUDIO_COMPAT_API_URL"] = "http://127.0.0.1:18100"
        return common
    if name not in {"control", "platform", "mcp", "data", "scheduler", "gateway"}:
        raise ValueError("Unknown preview component")

    role = "dataplane" if name == "data" else name
    # Assemble the platform's gateway integration before validating the complete role.
    env = (profile_values if role == "platform" else environment)(role, "test", None, common)
    if name != "control":
        env["JAVA_HOME"] = java_home
    if name == "mcp":
        env["STUDIO_MCP_CONFIG_FILE"] = str(state / "mcp-config.json")
        return env
    if name == "gateway":
        return env

    validate_databases(db)
    if name in {"platform", "data"}:
        settings = sandbox_settings(inherited, state)
        settings.pop(NATIVE_FILE, None)
        if name == "platform" and session_mode(settings) == "execution":
            for key in ("STUDIO_FIXED_TEAM_ENABLED", "STUDIO_EXECUTION_STRATEGIES_ENABLED"):
                env[key] = inherited.get(key, "true")
    if name == "platform":
        env.update(_platform_links(state, inherited))
        env.update({k: inherited[k] for k in PLATFORM_OVERRIDES if k in inherited})
        if MYSQL_INTERFACE in env and not re.fullmatch(r"[A-Za-z][A-Za-z0-9_.-]{0,14}", env[MYSQL_INTERFACE]):
            raise ValueError(f"Invalid {MYSQL_INTERFACE}")
        if env.get(MYSQL_COMPRESSION, "false") not in {"true", "false"}:
            raise ValueError(f"Invalid {MYSQL_COMPRESSION}")
        redis_file = state / "redis-platform.json"
        if redis_file.exists() or redis_file.is_symlink():
            env["STUDIO_PLATFORM_REDIS_FILE"] = str(redis_file)
        env.update(
            {
                "STUDIO_MYSQL_URL": db["mysqlUrl"],
                "STUDIO_MYSQL_USER": db["mysqlUser"],
                "STUDIO_MYSQL_PASSWORD": db["mysqlPassword"],
                "STUDIO_PRINCIPALS_FILE": str(state / "principals.json"),
                "STUDIO_GENERATED_ASSET_DIRECTORY": str(state / "generated-assets"),
                "STUDIO_PLATFORM_RESOURCE_TOKEN": identity["modelResourceToken"],
                "STUDIO_MCP_MANAGEMENT_URL": "http://127.0.0.1:18105",
                "STUDIO_MCP_PLATFORM_TOKEN": identity["mcpPlatformToken"],
                "STUDIO_MOBILE_AUDIENCE_ORIGINS": MOBILE_ORIGIN,
                "STUDIO_MOBILE_PUBLIC_BASE_URL": MOBILE_ORIGIN,
            }
        )
        if (state / "resource-key").is_file():
            env["STUDIO_RESOURCE_KEY_FILE"] = str(state / "resource-key")
        ruff = root / ".local/toolchains/skill-checks/bin/ruff"
        if ruff.is_file():
            env["STUDIO_SKILL_RUFF_PATH"] = str(ruff)
        for key, filename in (
            ("STUDIO_ACCOUNT_CONFIG_FILE", "accounts.json"),
            ("STUDIO_ASSET_CONFIG_FILE", "assets.json"),
        ):
            if (state / filename).is_file():
                env[key] = str(state / filename)
        env.update(settings)
        mode = session_mode(env)
        if mode != "off":
            from preview_runtime import isolated_integration

            env.update(isolated_integration(state, identity, inherited))
        elif (state / "official-integration.json").is_file():
            env["STUDIO_OFFICIAL_INTEGRATION_FILE"] = str(state / "official-integration.json")
        return service_environment("platform", env)

    env["BUILDER_JWT_SECRET"] = identity["jwt"]
    env["BUILDER_INTERNAL_TOKEN"] = identity["internal"]
    if name in {"control", "data"}:
        env["BUILDER_VAULT_MASTER_KEY"] = identity["vault"]
    if name == "control":
        pg = urlsplit(db["postgresUrl"].removeprefix("jdbc:"))
        user = quote(db["postgresUser"], safe="")
        password = quote(db["postgresPassword"], safe="")
        sslmode = "verify-full" if "sslmode=verify-full" in pg.query else "prefer"
        dsn = f"postgres://{user}:{password}@{pg.netloc}{pg.path}?sslmode={sslmode}&connect_timeout=5"
        return env | {
            "AISTIO_PRODUCT_DSN": dsn,
            "AISTIO_STORAGE_DSN": dsn + "&search_path=rt",
            "AISTIO_BOOTSTRAP_ADMIN": "studio-test-admin",
            "AISTIO_BOOTSTRAP_PASSWORD": identity["bootstrapPassword"],
            "AISTIO_WORKSPACE_ROOT": str(state / "workspaces"),
            "AISTIO_ARTIFACT_ROOT": str(state / "artifacts"),
            # The controlled slice disables built-in tools in every snapshot.
            "BUILDER_ALLOW_LOCAL_ENVIRONMENT": "true",
            "STUDIO_MANAGED_WAKE_TIMEOUT": "60s",
        }

    separator = "&" if "?" in db["postgresUrl"] else "?"
    env.update(
        {
            "BUILDER_DB_URL": db["postgresUrl"] + separator + "currentSchema=dp",
            "BUILDER_DB_USER": db["postgresUser"],
            "BUILDER_DB_PASSWORD": db["postgresPassword"],
            "BUILDER_JPA_DDL_AUTO": "validate",
            "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE": "4",
            "SPRING_DATASOURCE_HIKARI_MINIMUM_IDLE": "0",
            "SPRING_DATASOURCE_HIKARI_CONNECTION_TIMEOUT": "5000",
            "SPRING_SECURITY_USER_PASSWORD": identity["internal"],
        }
    )
    if name == "scheduler":
        env["BUILDER_CHANNEL_POLL_INTERVAL_MS"] = "30000"
        return env
    if initialize_schema:
        env["BUILDER_JPA_DDL_AUTO"] = "update"
    # An idle official data plane has no use for the gateway's model/file identity.
    if session_mode(settings) != "execution":
        env["STUDIO_PLATFORM_RESOURCE_TOKEN"] = identity["modelResourceToken"]
    return env | {
        "BUILDER_WORKSPACE_ROOT": str(state / "workspaces"),
        "STUDIO_PLATFORM_RESOURCE_URL": "http://127.0.0.1:18100",
        "STUDIO_MODEL_ALLOWED_ENDPOINTS": _base_model_endpoints(state),
        "CONTROLLED_MODEL_KEY": "controlled-test-only",
    }
