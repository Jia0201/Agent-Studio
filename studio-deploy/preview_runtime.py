"""Private, loopback-only credentials for the multi-runtime gateway."""

import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import stat
import tempfile

from preview_environment import SYSTEM, preview_model_endpoints, preview_port, sandbox_settings
from run_backend import NATIVE_ORIGINS, NATIVE_RESOURCE, environment, session_mode


IDENTITY_FILE = "preview-runtime-identity.json"
NATIVE_GATEWAY = "http://127.0.0.1:18104"
NATIVE_DATAPLANE = "http://127.0.0.1:18102"
_FIELDS = ("token", "internalToken")


def _unique_object(pairs):
    if len(pairs) != len(dict(pairs)):
        raise ValueError("Duplicate runtime credential field")
    return dict(pairs)


def _read_pair(state: Path) -> dict[str, str]:
    path = state / IDENTITY_FILE
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        with os.fdopen(fd, "rb") as stream:
            info = os.fstat(fd)
            if (
                not stat.S_ISREG(info.st_mode)
                or stat.S_IMODE(info.st_mode) != 0o600
                or info.st_uid != os.geteuid()
                or info.st_nlink != 1
                or not 0 < info.st_size <= 512
            ):
                raise ValueError("Unsafe runtime credentials")
            pair = json.loads(stream.read(513), object_pairs_hook=_unique_object)
        if (
            not isinstance(pair, dict)
            or set(pair) != set(_FIELDS)
            or not all(isinstance(v, str) and re.fullmatch(r"[A-Za-z0-9_-]{64}", v) for v in pair.values())
            or pair["token"] == pair["internalToken"]
        ):
            raise ValueError("Invalid runtime credentials")
        return pair
    except FileNotFoundError:
        raise
    except (OSError, ValueError):
        raise ValueError(f"Invalid or unsafe {IDENTITY_FILE}") from None


def _runtime_identity(state: Path, *, create: bool):
    info = state.lstat()
    if not stat.S_ISDIR(info.st_mode) or info.st_uid != os.geteuid() or info.st_mode & 0o022:
        raise ValueError("Runtime state must be an owner-controlled directory")
    # A concurrent reader must not inspect the short-lived second link during publication.
    directory = os.open(state, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        fcntl.flock(directory, fcntl.LOCK_EX if create else fcntl.LOCK_SH)
        if create:
            _ensure_pair(state)
        return _read_pair(state)
    finally:
        os.close(directory)


def read_runtime_identity(state: Path) -> dict[str, str]:
    """For trusted server clients only. Never create or repair credentials while reading."""
    return _runtime_identity(state, create=False)


def _ensure_pair(state: Path):
    try:
        (state / IDENTITY_FILE).lstat()
        return
    except FileNotFoundError:
        pass

    # Publish a complete file without ever replacing a concurrent creator's credentials.
    with tempfile.NamedTemporaryFile(mode="w", dir=state, prefix=".runtime-") as tmp:
        os.fchmod(tmp.fileno(), 0o600)
        json.dump({key: secrets.token_urlsafe(48) for key in _FIELDS}, tmp)
        tmp.flush()
        os.fsync(tmp.fileno())
        try:
            os.link(tmp.name, state / IDENTITY_FILE)
        except FileExistsError:
            pass


def _gateway_pair(state, identity):
    pair = _runtime_identity(state, create=True)
    if any(token in identity.values() for token in pair.values()):
        raise ValueError("Runtime credentials must be separate from other roles")
    return pair


def _write_integration(destination: Path, document):
    with tempfile.NamedTemporaryFile(mode="w", dir=destination.parent, prefix=".integration-", delete=False) as tmp:
        try:
            os.fchmod(tmp.fileno(), 0o600)
            json.dump(document, tmp)
            tmp.flush()
            os.fsync(tmp.fileno())
            os.replace(tmp.name, destination)
        finally:
            Path(tmp.name).unlink(missing_ok=True)


def isolated_integration(state: Path, identity, inherited):
    """Platform and runtime may start separately. Only the gateway pair is shared."""
    destination = state / "preview-isolated-integration.json"
    origin = "http://127.0.0.1:" + preview_port("runtime", inherited)
    _write_integration(destination, _gateway_pair(state, identity) | {
        "baseUrl": origin,
        "runtimeBaseUrl": origin,
        "scopes": [],
        "resources": {"models": [{
            "id": "controlled-model", "revision": "1", "tenantId": "controlled-test",
            "workspaceId": "controlled-test", "userId": "controlled-test",
            "configuration": {"baseUrl": "http://127.0.0.1:18107/v1",
                              "modelName": "controlled-model", "credentialRef": "CONTROLLED_MODEL_KEY"},
        }], "mcpBindings": [], "vaultIds": []},
    })
    return {
        "STUDIO_TRUSTED_GATEWAY_ORIGIN": origin,
        "STUDIO_TRUSTED_DATAPLANE_ORIGIN": origin,
        "STUDIO_OFFICIAL_INTEGRATION_FILE": str(destination),
    }


def _check_identity(identity, selected):
    for key, value in selected.items():
        if not isinstance(value, str) or not re.fullmatch(r"[!-~]{32,4096}", value):
            raise ValueError(f"Missing or invalid {key}")
        if sum(other == value for other in identity.values()) != 1:
            raise ValueError(f"Credential reused for {key}")


def native_credentials(state: Path, identity, requested):
    destination = state / "preview-native-integration.json"
    if requested != str(destination):
        raise ValueError("Invalid native integration preview path")
    pair = {"token": identity.get("runtimeAgentScopeToken"), "internalToken": identity.get("internal")}
    resource = identity.get("nativeResourceToken")
    _check_identity(identity, pair | {NATIVE_RESOURCE: resource})
    return pair, resource


def native_integration(state: Path, identity, requested):
    """Only a platform opt-in may publish the dedicated AgentScope identity."""
    pair, resource = native_credentials(state, identity, requested)
    origins = {"baseUrl": NATIVE_GATEWAY, "runtimeBaseUrl": NATIVE_DATAPLANE}
    _write_integration(Path(requested), pair | origins)
    return {NATIVE_RESOURCE: resource} | {NATIVE_ORIGINS[key]: value for key, value in origins.items()}


def runtime_environment(inherited, *, root: Path, state: Path, identity, java_home):
    """Supply only the runtime's own credentials and explicitly delegated upstream access."""
    env = {k: inherited[k] for k in SYSTEM if k in inherited}
    env.update(sandbox_settings(inherited, state))
    if session_mode(env) == "execution":
        env.update(STUDIO_RUNTIME_STORAGE_FILE=str(state / "runtime-storage.json"),
                   STUDIO_RUNTIME_REDIS_FILE=str(state / "redis-runtime.json"))
        pi_dir = root / "studio-agent-java" / "pi-native"
        node = shutil.which("node", path=env.get("PATH", ""))
        if node and (pi_dir / "worker.mjs").is_file() and (
            pi_dir / "node_modules/@earendil-works/pi-coding-agent/package.json"
        ).is_file():
            env.update(STUDIO_PI_NODE=str(Path(node).resolve()), STUDIO_PI_SDK_DIR=str(pi_dir.resolve()))
    upstream = {"STUDIO_PLATFORM_RESOURCE_TOKEN": identity.get("modelResourceToken")}
    # official-integration.json contains an administrator login. Never borrow it.
    # Only provision both proxy legs when a dedicated upstream principal is configured.
    if session_mode(env) == "off" and "runtimeAgentScopeToken" in identity:
        upstream["STUDIO_AGENT_AGENTSCOPE_TOKEN"] = identity["runtimeAgentScopeToken"]
        upstream["BUILDER_INTERNAL_TOKEN"] = identity.get("internal")
    _check_identity(identity, upstream)
    endpoints = preview_model_endpoints(state)
    # Opt-in for the loopback runtime when the local proxy uses synthetic DNS.
    # Do not propagate this exception to the data plane or accept a custom URL.
    approval = state / "deepseek-chat.endpoint"
    if approval.exists() or approval.is_symlink():
        chat = "https://api.deepseek.com/chat/completions"
        info = approval.lstat()
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.geteuid()
                or info.st_mode & 0o077 or info.st_nlink != 1 or info.st_size > 128
                or approval.read_text(encoding="utf-8").strip() != chat):
            raise ValueError("Invalid DeepSeek chat preview endpoint")
        endpoints += "," + chat
    pair = _gateway_pair(state, identity)
    return environment("runtime", "test", None, env | upstream | {
        "JAVA_HOME": str(java_home),
        "STUDIO_ENV": "test",
        "STUDIO_AGENT_RUNTIME_HOST": "127.0.0.1",
        "STUDIO_AGENT_RUNTIME_PORT": preview_port("runtime", inherited),
        "STUDIO_AGENT_RUNTIME_TOKEN": pair["token"],
        "STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN": pair["internalToken"],
        "STUDIO_AGENT_AGENTSCOPE_GATEWAY_URL": NATIVE_GATEWAY,
        "STUDIO_AGENT_AGENTSCOPE_DATAPLANE_URL": NATIVE_DATAPLANE,
        "STUDIO_AGENT_PI_SESSION_DIR": str(state / "pi-sessions-test"),
        "STUDIO_TRUSTED_MCP_ORIGIN": "http://127.0.0.1:18105",
        "STUDIO_PLATFORM_RESOURCE_URL": "http://127.0.0.1:18100",
        "STUDIO_MODEL_ALLOWED_ENDPOINTS": endpoints,
        "CONTROLLED_MODEL_KEY": "controlled-test-only",
    })
