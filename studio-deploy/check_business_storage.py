"""Check active Studio-owned table definitions, excluding views or wire DTOs."""
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1]
# Explicit owners. A missing schema fails the check instead of silently reducing coverage.
SCHEMAS = {
    "studio-platform-java": "platform/*.sql",
    "studio-mcp": "mcp-v1.sql",
    "studio-agent-java": "pi-v1.sql",
    "studio-observability": "obs/*.sql",
    "studio-eval-java": "eval-mysql.sql",
}

# Handle SQL comments and quoted literals before scanning column definitions. The check is
# intentionally limited to Studio's DDL format. It cannot prove the contents of arbitrary text.
IGNORED = re.compile(r"""'(?:''|\\.|[^'])*'|"(?:""|\\.|[^"])*"|/\*.*?\*/|--[^\n]*|#[^\n]*""", re.S)
TABLE = re.compile(r"\bCREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([\w.{}]+)\s*\(([^;]+)\)", re.I)
COLUMN = re.compile(r"(?:^|,)\s*(\w+)\s+(\w+)", re.I)
ALTER = re.compile(r"\bALTER\s+TABLE\s+([\w.{}]+)\s+([^;]+)", re.I)
CHANGE = re.compile(
    r"(?:^|,)\s*(?:(?:ADD|MODIFY)\s+(?:COLUMN\s+)?|CHANGE\s+(?:COLUMN\s+)?\w+\s+)"
    r"(?:IF\s+NOT\s+EXISTS\s+)?(\w+)\s+(\w+)", re.I
)


def inspect_columns(table, pairs):
    for name, kind in pairs:
        name, kind = name.lower(), kind.lower()
        if kind == "json" or name.endswith("_json"):
            yield table, name, "json-column"
        if name in {"api_key", "apikey", "access_token", "refresh_token", "password",
                    "client_secret", "secret_key", "credential_plaintext"}:
            yield table, name, "credential-column"


def inspect_ddl(ddl):
    clean = IGNORED.sub(" ", ddl).replace("`", "")
    tables, issues = [], []
    for match in TABLE.finditer(clean):
        table, columns = match.groups()
        tables.append(table)
        issues.extend(inspect_columns(table, COLUMN.findall(columns)))
    for table, changes in ALTER.findall(clean):
        issues.extend(inspect_columns(table, CHANGE.findall(changes)))
    return tables, issues


def main():
    count = 0
    for module, pattern in SCHEMAS.items():
        directory = ROOT / module / "src/main/resources/db"
        tables = []
        for path in sorted(directory.glob(pattern)):
            names, issues = inspect_ddl(path.read_text())
            tables.extend(names)
            for issue in issues:
                print(path.relative_to(ROOT), *issue)
                count += 1
        if not tables:
            print(module, "missing-table-definitions")
            count += 1
        print(module, "table_definitions=" + str(len(tables)))
    print("findings=" + str(count))
    return int(count != 0)


if __name__ == "__main__":
    raise SystemExit(main())
