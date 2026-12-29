"""Session snapshots. Guest paths are data inside one bounded file, never host paths."""
import base64
import json
import os
import re
import stat
import tempfile
import time
import zipfile
from pathlib import Path

from .gateway import SandboxRejected

TTL = 7 * 86400
MAX_BYTES = 16 << 20
MAX_FILES = 128
KEY = re.compile("[0-9a-f]{64}")


def root() -> Path | None:
    value = os.getenv("STUDIO_SANDBOX_WORKSPACE_ROOT")
    if not value:
        return None
    path = Path(value)
    try:
        resolved = path.resolve()
    except RuntimeError:
        # Path.resolve() raises RuntimeError on a symlink loop in Python 3.12.
        raise SandboxRejected("SANDBOX_WORKSPACE_INVALID") from None
    if not path.is_absolute() or resolved != path:
        raise SandboxRejected("SANDBOX_WORKSPACE_INVALID")
    path.mkdir(mode=0o700, parents=True, exist_ok=True)
    info = path.stat()
    if info.st_uid != os.getuid() or info.st_mode & 0o077 or not stat.S_ISDIR(info.st_mode):
        raise SandboxRejected("SANDBOX_WORKSPACE_INVALID")
    return path


def reap_workspaces() -> None:
    directory = root()
    if directory:
        now = time.time()
        failed = False
        for item in directory.iterdir():
            if KEY.fullmatch(item.name) or item.name.startswith(".snapshot-"):
                try:
                    info = item.lstat()
                    if stat.S_ISREG(info.st_mode) and info.st_mtime <= now - TTL:
                        item.unlink(missing_ok=True)
                except FileNotFoundError:
                    pass
                except OSError:
                    # An inaccessible entry must not starve unrelated, expired snapshots.
                    failed = True
        if failed:
            raise SandboxRejected("SANDBOX_WORKSPACE_CLEANUP_FAILED")


class Snapshot:
    def __init__(self, key: str, staging: Path) -> None:
        directory = root()
        if not directory or not KEY.fullmatch(key):
            raise SandboxRejected("SANDBOX_WORKSPACE_DISABLED")
        self.target = directory / key
        self.data: dict[str, str] = {}
        self.exports: dict[str, str] = {}
        self.size = 0
        self.done = False
        self._restore()
        # The JSON envelope exists only in the private, disposable execution directory.
        with staging.open("x", encoding="utf-8") as stream:
            json.dump(self.data, stream, separators=(",", ":"))
        staging.chmod(0o444)
        self.data.clear()
        self.size = 0

    def _restore(self) -> None:
        try:
            info = self.target.lstat()
        except FileNotFoundError:
            return
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or info.st_mode & 0o077 or info.st_nlink != 1 or info.st_size > MAX_BYTES + (128 << 10)):
            raise SandboxRejected("SANDBOX_WORKSPACE_INVALID")
        if info.st_mtime <= time.time() - TTL:
            self.target.unlink(missing_ok=True)
            return
        # Never extract paths on the host. Reapply the same limits as on guest output.
        try:
            with zipfile.ZipFile(self.target) as archive:
                for entry in archive.infolist():
                    if (entry.compress_type != zipfile.ZIP_STORED or entry.flag_bits & 1
                            or entry.file_size != entry.compress_size or entry.file_size > 1 << 20
                            or entry.orig_filename != entry.filename or entry.is_dir()):
                        raise SandboxRejected("SANDBOX_WORKSPACE_INVALID")
                    self.accept({"snapshotPath": entry.filename,
                                 "contentBase64": base64.b64encode(archive.read(entry)).decode("ascii")})
        except (zipfile.BadZipFile, UnicodeError, NotImplementedError) as error:
            raise SandboxRejected("SANDBOX_WORKSPACE_INVALID") from error
        os.utime(self.target, follow_symlinks=False)

    def accept(self, frame: dict[str, object]) -> None:
        if self.done:
            raise SandboxRejected("SANDBOX_WORKSPACE_INVALID")
        if len(frame) == 1 and frame.get("snapshotComplete") is True:
            for name, content in self.exports.items():
                if name in self.data:
                    self.size -= len(base64.b64decode(self.data.pop(name)))
                self.accept({"snapshotPath": name, "contentBase64": content})
            self.done = True
            return
        if set(frame) != {"snapshotPath", "contentBase64"}:
            raise SandboxRejected("SANDBOX_WORKSPACE_INVALID")
        name, data = frame["snapshotPath"], frame["contentBase64"]
        if (not isinstance(name, str) or not isinstance(data, str)
                or len(name.encode()) > 255 or "\\" in name or any(ord(c) < 32 for c in name)
                or any(part in {"", ".", ".."} for part in name.split("/"))
                or len(name.split("/")) > 12 or name in self.data
                or any(k.startswith(name + "/") or name.startswith(k + "/") for k in self.data)):
            raise SandboxRejected("SANDBOX_WORKSPACE_INVALID")
        try:
            size = len(base64.b64decode(data, validate=True))
        except ValueError as error:
            raise SandboxRejected("SANDBOX_WORKSPACE_INVALID") from error
        if size > 1 << 20 or self.size + size > MAX_BYTES or len(self.data) >= MAX_FILES:
            raise SandboxRejected("SANDBOX_WORKSPACE_LIMIT")
        self.size += size
        self.data[name] = data

    def commit(self) -> None:
        if not self.done:
            raise SandboxRejected("SANDBOX_WORKSPACE_INCOMPLETE")
        with tempfile.NamedTemporaryFile(mode="w+b", prefix=".snapshot-", delete=False,
                                         dir=self.target.parent) as out:
            try:
                with zipfile.ZipFile(out, "w", compression=zipfile.ZIP_STORED) as archive:
                    for name, content in self.data.items():
                        archive.writestr(name, base64.b64decode(content, validate=True))
                out.flush()
                os.fsync(out.fileno())
                os.replace(out.name, self.target)
            finally:
                Path(out.name).unlink(missing_ok=True)
