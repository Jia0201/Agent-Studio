"""Run a backend command with its versioned environment profile."""

import argparse
import json
import os
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[1]
CONFIG = {
    "platform": "studio-platform-java/config",
    "mcp": "studio-mcp/config",
    "sandbox": "studio-sandbox/config",
    "observability": "studio-observability/config",
    "eval": "studio-eval-java/config",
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


def read_env(path):
    values = {}
    for number, raw in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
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


def _endpoint(address):
    uri = urlsplit(_origin(address))
    host = uri.hostname.rstrip(".")
    return uri.scheme, "localhost" if host in LOOPBACK else host, uri.port or (443 if uri.scheme == "https" else 80)


def _native_integration(env):
    """Only the execution platform may connect to a separate Managed Service."""
    try:
        with Path(env[NATIVE_FILE]).open("rb") as stream:
            content = stream.read(65537)
        if len(content) > 65536:
            raise ValueError()
        config = json.loads(content, object_pairs_hook=_unique_object)
        if (config.keys() - {*NATIVE_ORIGINS, "token", "internalToken", "scopes"}
                or config.get("scopes", []) != []):
            raise ValueError()
        gateway = _endpoint(env["STUDIO_TRUSTED_GATEWAY_ORIGIN"])
        for key, setting in NATIVE_ORIGINS.items():
            address = _origin(config[key])
            if _endpoint(address) == gateway:
                raise ValueError()
            if (setting in env or urlsplit(address).hostname not in LOOPBACK) and _origin(env[setting]) != address:
                raise ValueError()
        credentials = [config["token"], config["internalToken"], env[NATIVE_RESOURCE]]
        if any(env.get(key) in credentials for key in ("STUDIO_MCP_PLATFORM_TOKEN", "STUDIO_EVAL_SERVICE_TOKEN",
                                                        "STUDIO_OBS_PROXY_SECRET", "STUDIO_MYSQL_PASSWORD")):
            raise ValueError()
        return credentials
    except (KeyError, TypeError, ValueError, OSError, AttributeError, RecursionError):
        raise ValueError("Invalid or untrusted AgentScope native integration") from None


def service_environment(service, values):
    """Keep broker and gateway credentials confined to the services that use them."""
    if service == "sandbox":
        allowed = {"PATH", "HOME", "TMPDIR", "LANG", "LC_ALL", "TZ", "VIRTUAL_ENV",
                   "PYTHONDONTWRITEBYTECODE", "PYTHONUNBUFFERED", "SSL_CERT_FILE", "SSL_CERT_DIR",
                   "STUDIO_ENV", LOCAL_DOCKER, SCRIPTS, "STUDIO_SESSION_SANDBOX_TOKEN",
                   "STUDIO_SESSION_SANDBOX_IMAGE", "STUDIO_SESSION_SANDBOX_APPROVED_IMAGES",
                   "SKILL_SANDBOX_AUTH_KEY", "SKILL_SANDBOX_APPROVED_IMAGES",
                   "SKILL_SANDBOX_CONTROL_PLANE_URL", "SESSION_PROBE_IMAGE", "SESSION_PROBE_APPROVED_IMAGES"}
        return {key: value for key, value in values.items() if key in allowed or key.startswith("UVICORN_")}
    env = {
        key: value for key, value in values.items()
        if not key.startswith(("STUDIO_SESSION_SANDBOX_", "STUDIO_SKILL_SANDBOX_", "SKILL_SANDBOX_"))
        and key != SCRIPT_CALLER_KEY and (service == "runtime" or key not in RUNTIME_PAIR)
        and (service == "platform" or key != "STUDIO_OFFICIAL_INTEGRATION_FILE")
        and (service == "runtime" or key not in {"STUDIO_RUNTIME_REDIS_FILE", "STUDIO_RUNTIME_STORAGE_FILE"})
        and (service == "platform" or key != "STUDIO_PLATFORM_REDIS_FILE")
        and key not in {"STUDIO_PI_NODE", "STUDIO_PI_SDK_DIR"}
        and key not in NATIVE_KEYS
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
        if mode == "execution" and not NATIVE_KEYS.isdisjoint(values):
            env.update({key: values[key] for key in NATIVE_KEYS if key in values})
            credentials.extend(_native_integration(env))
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
    values = read_env(ROOT / CONFIG[service] / f"{profile}.env")
    if private_file:
        values.update(read_env(private_file))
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
