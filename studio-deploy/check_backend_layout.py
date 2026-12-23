"""Check the compiled Agent Studio package graph after a Maven build (JDK 17+)."""

import argparse
from graphlib import CycleError, TopologicalSorter
import os
from pathlib import Path
import re
import shutil
import subprocess
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
# Limit the default check to the root reactor, excluding opt-in Maven profiles.
MODULES = tuple(
    node.text.strip()
    for node in ET.parse(ROOT / "pom.xml").findall("./{*}modules/{*}module")
)
PACKAGE = re.compile(r"^package\s+([.\w]+)\s*;", re.MULTILINE)


def source_packages(module):
    packages = set()
    for tree in ("main", "test"):
        source = ROOT / module / "src" / tree / "java"
        for file in source.rglob("*.java"):
            declaration = PACKAGE.search(file.read_text(encoding="utf-8"))
            expected = ".".join(file.parent.relative_to(source).parts)
            if not declaration or declaration[1] != expected:
                raise ValueError(f"Package does not match path: {file.relative_to(ROOT)}")
            if tree == "main":
                packages.add(expected)
    if not packages:
        raise ValueError(f"No main packages in {module}")
    return packages


def dependencies(classes, packages, jdeps):
    if not classes.is_dir():
        raise ValueError(f"Missing classes. Build with ./mvnw clean verify first: {classes}")
    output = subprocess.check_output(
        [jdeps, "-q", "-verbose:package", "-filter:none", str(classes)], text=True
    )
    graph = {name: set() for name in packages}
    seen = set()
    for line in output.splitlines():
        fields = line.split()
        if len(fields) < 3 or fields[1] != "->" or fields[0] not in graph:
            continue
        origin, target = fields[0], fields[2]
        seen.add(origin)
        if target in packages:
            if origin != target:
                graph[origin].add(target)
        elif (
            target.startswith("io.agentstudio.")
            and target != "io.agentstudio.contracts"
            and not target.startswith("io.agentstudio.contracts.")
        ):
            raise ValueError(f"Unexpected internal dependency: {origin} -> {target}")
    if seen != packages:
        raise ValueError(f"Missing compiled packages: {sorted(packages - seen)}")
    try:
        tuple(TopologicalSorter(graph).static_order())
    except CycleError as error:
        raise ValueError("Package cycle: " + " -> ".join(error.args[1])) from error
    return graph


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build-root", type=Path, help="Root passed to -Dstudio.build.directory")
    parser.add_argument(
        "--module",
        choices=MODULES,
        action="append",
        help="Check only a built module. Repeat to check several. Defaults to all Java modules.",
    )
    args = parser.parse_args()
    java_home = os.environ.get("JAVA_HOME")
    jdeps = str(Path(java_home) / "bin" / "jdeps") if java_home else shutil.which("jdeps")
    if not jdeps:
        parser.error("Set JAVA_HOME to a JDK containing jdeps")
    for module in args.module or MODULES:
        target = args.build_root / module if args.build_root else ROOT / module / "target"
        graph = dependencies(target / "classes", source_packages(module), jdeps)
        print(f"{module}: {len(graph)} main packages, no cycles")


if __name__ == "__main__":
    main()
