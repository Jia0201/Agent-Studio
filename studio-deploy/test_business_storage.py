import re
from unittest import TestCase

from check_business_storage import ROOT, inspect_ddl


class SchemaGuardTest(TestCase):
    def test_later_changes_to_physical_tables(self):
        tables, issues = inspect_ddl("""
            ALTER TABLE t ADD COLUMN new_json LONGTEXT,
              CHANGE COLUMN old_key api_key VARCHAR(64), MODIFY data JSON;
            ALTER TABLE t ADD COLUMN value_root_id BIGINT;
        """)
        self.assertEqual([], tables)
        self.assertEqual([("t", "new_json", "json-column"), ("t", "api_key", "credential-column"),
                          ("t", "data", "json-column")], issues)

    def test_physical_definitions_only(self):
        tables, issues = inspect_ddl("""
            -- CREATE TABLE unused (body_json TEXT);
            CREATE TABLE IF NOT EXISTS sample (id BIGINT, label TEXT COMMENT 'a, password TEXT',
              body_root_id BIGINT, amount DECIMAL(10,2), secret_hash CHAR(64));
            CREATE VIEW legacy AS SELECT body_root_id AS body_json FROM sample;
        """)
        self.assertEqual(["sample"], tables)
        self.assertEqual([], issues)

    def test_reports_credential_and_json_payloads(self):
        _, issues = inspect_ddl("""
            CREATE TABLE {table} (`payload` JSON, response_json MEDIUMTEXT, api_key VARCHAR(128));
        """)
        self.assertEqual([("payload", "json-column"), ("response_json", "json-column"),
                          ("api_key", "credential-column")], [x[1:] for x in issues])

    def test_platform_has_one_schema_and_no_retired_mysql_routes(self):
        platform = ROOT / "studio-platform-java"
        main = platform / "src/main"
        db = main / "resources/db"
        self.assertTrue((db / "platform/schema.sql").is_file())
        self.assertTrue((db / "platform/verify.sql").is_file())
        allowed_dirs = {db / "platform", db / "platform" / "skill-unification"}
        for script in db.rglob("*.sql"):
            self.assertIn(script.parent, allowed_dirs, script)
            self.assertNotRegex(script.name, r"(?i)^v[0-9]+__")
        retired = (
            r"(?i)\bstudio_v[123]_|\bagent_studio_v[123](?:_|\b)"
            r"|\bSTUDIO_MYSQL_(?:SCHEMA|LOGIN_(?:ENTRY_)?V1)\b"
        )
        sources = [p for p in main.rglob("*") if p.suffix in {".java", ".sql", ".properties"}]
        sources.extend(platform / "config" / f"{profile}.env"
                       for profile in ("development", "test", "production"))
        for source in sources:
            with self.subTest(source=source.relative_to(platform)):
                self.assertIsNone(re.search(retired, source.read_text(encoding="utf-8")))
