#!/usr/bin/env python3
"""Show a bounded, redacted tail of a local preview service log."""
from __future__ import annotations

import argparse
import json
import os
from pathlib import Path
import re
import stat
from urllib.parse import quote, quote_plus

SERVICES = ("platform", "control", "data", "scheduler", "gateway", "mcp")
MAX_LINES = 1000
MAX_BYTES = 1 << 20
MASK = "[REDACTED]"
SENSITIVE = re.compile(
    r"password|passwd|token|secret|jwt|vault|internal|authorization|cookie|api[_-]?key|auth[_-]?key|"
    r"keybase64|private[_-]?key|session[_-]?id|credential|signature", re.I
)
# Leave the diagnostic prefix intact. A header, quoted value or URL can contain
# whitespace, commas and semicolons, so never try to guess the end of its value.
FIELD = re.compile(r"""(?<![\w.-])([\w.-]+)["']?\s*[:=]""")
UNSAFE = re.compile(
    r"""\b(?:bearer|basic)\s+|\bjdbc:|https?://[^\s]*[?@]|[{\[]\s*["'{]|-----BEGIN [^-\n]*PRIVATE KEY""", re.I
)
DIAGNOSTIC_FIELDS = {
    "timestamp", "time", "level", "logger", "requestId", "traceId", "method",
    "status", "errorCode", "durationMs", "dbBorrows", "dbStatements",
}


def _read(path: Path, *, tail: bool = False) -> str:
    if path.is_symlink():
        raise ValueError("Refusing symbolic link")
    flags = os.O_RDONLY | getattr(os, "O_NOFOLLOW", 0) | getattr(os, "O_NONBLOCK", 0)
    with os.fdopen(os.open(path, flags), "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode):
            raise ValueError("Expected a regular file")
        if tail and info.st_size > MAX_BYTES:
            stream.seek(-MAX_BYTES - 1, os.SEEK_END)
            # A partial first line may have lost its field name or authorization scheme.
            return stream.read(MAX_BYTES + 1).partition(b"\n")[2].decode(errors="replace")
        data = stream.read(MAX_BYTES + 1)
        if len(data) > MAX_BYTES:
            raise ValueError("Input too large")
        return data.decode(errors="replace" if tail else "strict")


def _secrets(root: Path) -> list[str]:
    values = set()
    for name in ("connections.json", "service-identity.json", "preview-runtime-identity.json", "model-gateway-token"):
        try:
            data = _read(root / name)
        except FileNotFoundError:
            continue
        if name == "model-gateway-token":
            values.add(data.strip())
        else:
            settings = json.loads(data)
            if not isinstance(settings, dict):
                raise ValueError("Invalid private settings")
            values.update(value for key, value in settings.items() if SENSITIVE.search(key) and isinstance(value, str))
    return sorted({v for s in values if s for v in (s, quote(s, safe=""), quote_plus(s))}, key=len, reverse=True)


def _redact(line: str, secrets: list[str]) -> str:
    stripped = line.lstrip()
    if stripped.startswith(("{", '"')) or re.match(r'\[\s*(?:["{\[]|(?:[-+\deE.]+|true|false|null)\s*,)', stripped):
        try:
            record = json.loads(line)
        except (ValueError, RecursionError):
            return MASK
        if not isinstance(record, dict):
            return MASK
        safe = {k: v for k, v in record.items() if k in DIAGNOSTIC_FIELDS
                and type(v) in (str, int, float) and re.fullmatch(r"[\w.:+/-]{1,128}", str(v))}
        line = json.dumps(safe) if safe else MASK
    else:
        if match := UNSAFE.search(line):
            line = line[:match.start()] + MASK
        for field in FIELD.finditer(line):
            if SENSITIVE.search(field[1]) or field[1].lower().endswith(("payload", "body", "headers")):
                line = line[:field.start()] + MASK
                break
    for value in secrets:
        line = line.replace(value, MASK)
    return line


def main(argv: list[str] | None = None, *, root: Path) -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("service", choices=SERVICES)
    parser.add_argument("--lines", type=int, default=60, help=f"1–{MAX_LINES}, within the last 1 MiB")
    args = parser.parse_args(argv)
    if not 1 <= args.lines <= MAX_LINES:
        parser.error(f"--lines must be between 1 and {MAX_LINES}")
    try:
        secrets = _secrets(root)
        lines = _read(root / f"{args.service}.log", tail=True).splitlines()[-args.lines:]
    except (OSError, ValueError, RecursionError):
        parser.exit(1, "Cannot safely read local log or redaction settings.\n")
    for line in lines:
        print(_redact(line, secrets))


if __name__ == "__main__":
    main(root=Path(__file__).resolve().parents[1] / ".local/v2-runtime")
