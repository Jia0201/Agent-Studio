"""Exercise the log viewer exclusively against a synthetic preview directory."""
from contextlib import redirect_stderr, redirect_stdout
import io
import json
from pathlib import Path
import tempfile
import unittest

import read_local_logs as logs


class LogViewerTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.path = self.root / "platform.log"

    def run_viewer(self, *args, expected=0):
        output, errors = io.StringIO(), io.StringIO()
        with redirect_stdout(output), redirect_stderr(errors):
            if expected:
                with self.assertRaises(SystemExit) as failure:
                    logs.main(list(args), root=self.root)
                self.assertEqual(failure.exception.code, expected)
            else:
                logs.main(list(args), root=self.root)
        self.assertNotIn("SAMPLE_", output.getvalue() + errors.getvalue())
        return output.getvalue().splitlines()

    def test_service_and_tail(self):
        self.path.write_text("".join(f"[INFO] event {i}\n" for i in range(70)))
        self.assertEqual(len(self.run_viewer("platform")), 60)
        self.assertEqual(self.run_viewer("platform", "--lines", "2"), ["[INFO] event 68", "[INFO] event 69"])
        self.assertEqual(self.run_viewer("../platform", expected=2), [])

    def test_reject_unbounded_counts(self):
        for count in ("-1", "0", str(logs.MAX_LINES + 1)):
            with self.subTest(count=count):
                self.assertEqual(self.run_viewer("platform", "--lines", count, expected=2), [])

    def test_tail_drops_partial_first_line(self):
        self.path.write_text("password=" + "x" * logs.MAX_BYTES + "SAMPLE_PARTIAL\nINFO ready\n")
        self.assertEqual(self.run_viewer("platform"), ["INFO ready"])

    def test_header_and_inline_formats(self):
        lines = [
            "Authorization: Bearer SAMPLE_AUTH", "PROXY-AUTHORIZATION: Basic SAMPLE_BASIC",
            "Set-Cookie: sid=SAMPLE_FIRST; other=SAMPLE_SECOND", "cookie: SAMPLE_SESSION",
            "X-API-Key: SAMPLE_KEY", 'password="with spaces, SAMPLE_PASS"',
            "refresh_token=SAMPLE_REFRESH", "STUDIO_DB_SECRET=SAMPLE_DB",
            "https://example.invalid/x?key=SAMPLE_URL", "jdbc:mysql://SAMPLE_DB/database",
            'payload={"nested":{"other":"SAMPLE_BODY"}}', "Bearer SAMPLE_AUTH",
        ]
        self.path.write_text("\n".join("WARN " + line for line in lines))
        self.assertEqual(self.run_viewer("platform"), ["WARN " + logs.MASK] * len(lines))

    def test_json_keeps_diagnostic_fields_only(self):
        safe = {"status": 403, "level": "WARN", "requestId": "trace-8", "durationMs": 10}
        record = {**safe, "unknown": "SAMPLE_OTHER", "headers": [{"Authorization": "SAMPLE_JSON"}],
                  "logger": "SAMPLE_MESSAGE with spaces", "traceId": {"token": "SAMPLE_TOKEN"}}
        self.path.write_text(json.dumps(record) + '\n{"password":"SAMPLE_BROKEN value"\n')
        first, second = self.run_viewer("platform")
        self.assertEqual(json.loads(first), safe)
        self.assertEqual(second, logs.MASK)

    def test_array_and_pretty_printed_json_fragments(self):
        self.path.write_text('[7, "SAMPLE_VALUE"]\n  "nested": "SAMPLE_PAYLOAD",\n[INFO] ready\n')
        self.assertEqual(self.run_viewer("platform"), [logs.MASK, logs.MASK, "[INFO] ready"])

    def test_known_credentials_and_url_escapes(self):
        (self.root / "connections.json").write_text(json.dumps({"mysqlPassword": "SAMPLE_ a/b"}))
        (self.root / "service-identity.json").write_text(json.dumps({"jwt": "SAMPLE_OLD"}))
        (self.root / "preview-runtime-identity.json").write_text(json.dumps({"internalToken": "SAMPLE_NEW"}))
        (self.root / "model-gateway-token").write_text("SAMPLE_MODEL\n")
        self.path.write_text("INFO SAMPLE_ a/b SAMPLE_%20a%2Fb SAMPLE_+a%2Fb SAMPLE_OLD SAMPLE_NEW SAMPLE_MODEL\n")
        self.assertEqual(self.run_viewer("platform"), ["INFO" + (" " + logs.MASK) * 6])

    def test_reject_invalid_settings_and_log_symlinks(self):
        self.path.write_text("SAMPLE_CONTENT")
        (self.root / "gateway.log").symlink_to(self.path)
        self.assertEqual(self.run_viewer("gateway", expected=1), [])
        (self.root / "service-identity.json").write_text('{"token":"SAMPLE_BROKEN"')
        self.assertEqual(self.run_viewer("platform", expected=1), [])


if __name__ == "__main__":
    unittest.main()
