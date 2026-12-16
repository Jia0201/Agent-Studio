"""Compile the strategy SPI and test the pinned AgentScope Service off-line, out of tree."""
from pathlib import Path
import argparse
import os
import subprocess
import tempfile
import zipfile


def check():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plugin", type=Path, help="Test a built JAR directly, without recompiling the SPI")
    args = parser.parse_args()
    project = Path(__file__).resolve().parents[1]
    service = project.parent / ".local/upstream/agentscope-java-v2.0.5/agentscope-service"
    dataplane = service / "service-dataplane/target/service-dataplane-2.0.5.jar"
    plugin = args.plugin.resolve() if args.plugin else project / "target/studio-agent-java-0.1.0.jar"
    if not plugin.exists() or not dataplane.exists():
        raise SystemExit("Build studio-agent-java and the patched Service 2.0.5 first.")
    sources = [] if args.plugin else sorted(
        (project / "src/main/java/io/agentstudio/agent/strategy").glob("*.java"))
    java_bin = Path(os.environ["JAVA_HOME"]) / "bin"
    with tempfile.TemporaryDirectory(prefix="studio-approval-") as temp:
        with zipfile.ZipFile(dataplane) as archive:
            for name in archive.namelist():
                if name.startswith(("BOOT-INF/classes/", "BOOT-INF/lib/")):
                    archive.extract(name, temp)
        cp = os.pathsep.join((".", "BOOT-INF/classes", "BOOT-INF/lib/*", str(plugin)))
        subprocess.run([java_bin / "javac", "-J-Xmx256m", "-J-XX:ActiveProcessorCount=2",
                        "-proc:none", "--release", "17", "-cp", cp, "-d", ".",
                        *sources, project / "tests/StrategyApproval.java"],
                       cwd=temp, check=True)
        subprocess.run([java_bin / "java", "-Xmx256m", "-XX:ActiveProcessorCount=2", "-cp", cp,
                        "io.agentscope.builder.web.catalog.StrategyApproval"],
                       cwd=temp, timeout=65, check=True)


if __name__ == "__main__":
    check()
