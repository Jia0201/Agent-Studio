"""Exercise the standalone runtime launcher without running a JVM."""

import os
from pathlib import Path
import secrets
import shutil
import subprocess
import tempfile
import unittest


@unittest.skipUnless(os.name == "posix" and shutil.which("bash"), "requires Bash")
class RuntimeLauncherTest(unittest.TestCase):
    def test_only_debug_redaction_reaches_runtime(self):
        source = Path(__file__).resolve().parents[1] / "studio-agent-java/bin/start-runtime.sh"
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            for folder in ("bin", "config/runtime", "target/runtime-libs"):
                (root / folder).mkdir(parents=True)
            launcher = shutil.copy(source, root / "bin")
            (root / "target/studio-agent-java-0.1.0.jar").touch()
            java = root / "bin/java"
            java.write_text("#!/bin/bash\ncompgen -e\n")
            java.chmod(0o700)
            profile = root / "config/runtime/test.env"
            profile.write_text(f"STUDIO_OBS_DB_PASSWORD={secrets.token_urlsafe(40)}\n"
                               f"STUDIO_OBSERVABILITY_TOKEN={secrets.token_urlsafe(40)}\n")
            env = {
                "PATH": os.defpath, "JAVA_HOME": str(root),
                "STUDIO_OBS_PROXY_SECRET": secrets.token_urlsafe(40),
                "STUDIO_OBSERVABILITY_OTHER_TOKEN": secrets.token_urlsafe(40),
                "STUDIO_OBS_DEBUG_REDACT_PII": "true",
                "STUDIO_AGENT_RUNTIME_TOKEN": secrets.token_urlsafe(40),
            }
            for arguments in (["--runtime", "pi"], []):
                with self.subTest(arguments=arguments):
                    result = subprocess.run(["bash", launcher, "--profile", "test", *arguments],
                                            env=env, capture_output=True, text=True, check=True, timeout=10)
                    names = set(result.stdout.splitlines())
                    self.assertIn("STUDIO_AGENT_RUNTIME_TOKEN", names)
                    self.assertEqual({name for name in names if name.startswith("STUDIO_OBS")},
                                     {"STUDIO_OBS_DEBUG_REDACT_PII"})
