"""Build per-process environments for the isolated loopback preview."""

from pathlib import Path
from urllib.parse import quote, urlsplit

from run_backend import environment

WEB_PORT = 5180
MOBILE_PORT = 5181
WEB_ORIGIN = f"http://127.0.0.1:{WEB_PORT}"
MOBILE_ORIGIN = f"http://127.0.0.1:{MOBILE_PORT}"

# Do not pass the developer's shell, other services' secrets or proxy variables to children.
SYSTEM = {"HOME", "PATH", "USER", "LOGNAME", "LANG", "TZ", "TMPDIR", "TERM", "LC_ALL", "LC_CTYPE"}
PLATFORM_OVERRIDES = {
    "STUDIO_SNOWFLAKE_NODE",
    "STUDIO_LOG_DIR",
    "STUDIO_LOG_LEVEL",
    "STUDIO_LOG_HISTORY_DAYS",
    "STUDIO_LOG_FILE_SIZE",
    "STUDIO_LOG_CAP",
    "STUDIO_SLOW_REQUEST_MS",
    "STUDIO_MYSQL_NETWORK_INTERFACE",
    "STUDIO_MYSQL_POOL_MAX",
    "STUDIO_MYSQL_POOL_MIN_IDLE",
    "STUDIO_MYSQL_POOL_TIMEOUT_MS",
    "STUDIO_FIXED_TEAM_ENABLED",
    "STUDIO_EXECUTION_STRATEGIES_ENABLED",
    "STUDIO_CONFIRM_TEAM_DELEGATION",
    "STUDIO_FIXED_MEMORY_ENABLED",
    "STUDIO_SKILL_REFERENCES_ENABLED",
    "STUDIO_SKILL_RUFF_PATH",
    "STUDIO_ASSET_MAX_BYTES",
    "STUDIO_ASSET_ACCOUNT_MAX_BYTES",
    "ASSET_MAX_BYTES",
    "ASSET_ACCOUNT_MAX_BYTES",
}


def preview_model_endpoints(state: Path) -> str:
    """Only this machine can opt in to the exact HTTPS route used with local proxy DNS."""
    endpoints = ["http://127.0.0.1:18107/v1"]
    approval = state / "openai-responses.endpoint"
    if approval.exists():
        url = "https://api.openai.com/v1/responses"
        if approval.is_symlink() or approval.read_text(encoding="utf-8").strip() != url:
            raise ValueError("Invalid OpenAI Responses preview endpoint")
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


def component_environment(
    name, inherited, *, root: Path, state: Path, identity, db, java_home, initialize_schema=False
):
    common = {k: inherited[k] for k in SYSTEM if k in inherited}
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
    env = environment(role, "test", None, common)
    if name != "control":
        env["JAVA_HOME"] = java_home
    if name == "mcp":
        env["STUDIO_MCP_CONFIG_FILE"] = str(state / "mcp-config.json")
        return env
    if name == "gateway":
        return env

    validate_databases(db)
    if name == "platform":
        env.update({k: inherited[k] for k in PLATFORM_OVERRIDES if k in inherited})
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
            ("STUDIO_OFFICIAL_INTEGRATION_FILE", "official-integration.json"),
        ):
            if (state / filename).is_file():
                env[key] = str(state / filename)
        return env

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
    return env | {
        "BUILDER_WORKSPACE_ROOT": str(state / "workspaces"),
        "STUDIO_PLATFORM_RESOURCE_URL": "http://127.0.0.1:18100",
        "STUDIO_MODEL_ALLOWED_ENDPOINTS": preview_model_endpoints(state),
        "CONTROLLED_MODEL_KEY": "controlled-test-only",
        "STUDIO_PLATFORM_RESOURCE_TOKEN": identity["modelResourceToken"],
    }
