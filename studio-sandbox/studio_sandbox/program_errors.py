"""Bounded hints only. All process output (including tracebacks) is untrusted."""
import re

_CODES = {
    "FileNotFoundError": "FILE_NOT_FOUND", "FileNotFoundException": "FILE_NOT_FOUND",
    "NoSuchFileException": "FILE_NOT_FOUND", "ENOENT": "FILE_NOT_FOUND",
    "SyntaxError": "SYNTAX_ERROR", "IndentationError": "SYNTAX_ERROR",
    "ImportError": "IMPORT_ERROR", "ModuleNotFoundError": "IMPORT_ERROR",
    "MODULE_NOT_FOUND": "IMPORT_ERROR", "TypeError": "TYPE_ERROR",
    "ValueError": "VALUE_ERROR", "NumberFormatException": "VALUE_ERROR",
    "KeyError": "KEY_ERROR", "IndexError": "INDEX_ERROR", "NameError": "NAME_ERROR",
    "ReferenceError": "NAME_ERROR", "ZeroDivisionError": "ZERO_DIVISION",
    "PermissionError": "PERMISSION_DENIED", "EACCES": "PERMISSION_DENIED",
}
_KIND = re.compile(r"\b(" + "|".join(_CODES) + r")\b")
_LINE = re.compile(r'(?:File "/skill/main\.py", line |/skill/main\.(?:cjs|sh):\s*|Main\.java:)([1-9][0-9]{0,4})\b')


def diagnostic(result: dict) -> dict | None:
    exit_code = result.get("exitCode")
    if result.get("status") != "failed" or type(exit_code) is not int or not 1 <= exit_code <= 124:
        return None
    stderr = result.get("stderr", "")
    if not isinstance(stderr, str):
        return None
    kinds = _KIND.findall(stderr[-8192:])
    lines = _LINE.findall(stderr[-8192:])
    error = {"error": _CODES[kinds[-1]] if kinds else "SCRIPT_ERROR"}
    if lines and int(lines[-1]) <= 16384:
        error["line"] = int(lines[-1])
    return error
