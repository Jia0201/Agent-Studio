"""Exercise the native Pi worker and Java gateway with the locked SDK and local fixtures."""

import os
import shutil
import subprocess
import tempfile
import uuid
import xml.etree.ElementTree as ET
from pathlib import Path


MODULE = Path(__file__).resolve().parents[1]
ROOT = MODULE.parent
SUITES = {
    "PiNativeWorkerTest": None,
    "PiWorkerStartupTest": None,
    "NativeTeamTest": "planAndDelegateOnTheMainModelOnly",
    "GatewayResumeTest": "routesEachMemberAndToolThroughFrozenModelsKeepingOnlyTheMainCheckpoint",
}
PACKAGE = "io.agentstudio.agent.runtime.gateway"
ENV_KEYS = (
    "PATH", "HOME", "JAVA_HOME", "LANG", "LC_ALL", "TMPDIR", "TMP", "TEMP",
    "USERPROFILE", "SYSTEMROOT", "COMSPEC", "PATHEXT", "APPDATA", "LOCALAPPDATA",
)


def verify_reports(directory: Path, suffix: str) -> int:
    """Accept only this run's XML files, including on a reused Maven build tree."""
    total = 0
    for suite, method in SUITES.items():
        report = directory / f"TEST-{PACKAGE}.{suite}-{suffix}.xml"
        if not report.is_file():
            raise SystemExit(f"Missing Surefire report for {suite}")
        root = ET.parse(report).getroot()
        cases = root.findall("testcase")
        if not cases or len(cases) != int(root.attrib["tests"]):
            raise SystemExit(f"Empty or incomplete Surefire report for {suite}")
        for status in ("failures", "errors", "skipped"):
            if int(root.attrib[status]) != 0:
                raise SystemExit(f"{suite} has {status}: {root.attrib[status]}")
        # Both @EnumSource methods must run on AgentScope, Pi and Google ADK.
        if method and len([c for c in cases if c.attrib["name"].startswith(method + "(")]) < 3:
            raise SystemExit(f"Incomplete runtime coverage for {suite}.{method}")
        total += len(cases)
    return total


def check() -> None:
    env = {key: os.environ[key] for key in ENV_KEYS if key in os.environ}
    node = shutil.which("node")
    npm = shutil.which("npm.cmd" if os.name == "nt" else "npm")
    if not node or not npm:
        raise SystemExit("Install Node.js and npm as specified by pi-native/package.json")
    wrapper = ROOT / ("mvnw.cmd" if os.name == "nt" else "mvnw")
    suffix = "pi-" + uuid.uuid4().hex
    tests = ",".join(f"{suite}#{method}" if method else suite for suite, method in SUITES.items())
    # npm ci replaces node_modules. Never run it against a live gateway's SDK.
    with tempfile.TemporaryDirectory(prefix="studio-pi-") as temp:
        sdk = Path(temp).resolve()
        for name in ("package.json", "package-lock.json", "worker.mjs", "session.mjs"):
            shutil.copyfile(MODULE / "pi-native" / name, sdk / name)
        subprocess.run(
            [npm, "ci", "--engine-strict", "--ignore-scripts", "--no-audit", "--no-fund",
             "--omit=dev", "--prefer-offline", "--cache", ROOT / ".local/npm-cache"],
            cwd=sdk, env=env, check=True, timeout=600,
        )
        env.update(STUDIO_TEST_PI_NODE=str(Path(node).resolve()), STUDIO_TEST_PI_SDK_DIR=str(sdk))
        subprocess.run(
            [wrapper, "-B", "-ntp", "-pl", MODULE.name, "-am",
             "-Dsurefire.failIfNoSpecifiedTests=false", f"-Dsurefire.reportNameSuffix={suffix}",
             f"-Dtest={tests}", "test"],
            cwd=ROOT, env=env, check=True, timeout=1200,
        )
        total = verify_reports(MODULE / "target/surefire-reports", suffix)
        print(f"Native Pi gateway verification passed: {total} tests, 0 skipped")


if __name__ == "__main__":
    check()
