#!/bin/sh
# Print only the test classpath. No database or service connection is made.
set -eu
cd "$(dirname "$0")/../.."
root="$(pwd -P)"
plane="${1:?Pass the patched service-dataplane-2.0.5.jar}"
plugin="$root/studio-agent-java/target/studio-agent-java-0.1.0.jar"
openai="$root/studio-agent-java/target/extensions/agentscope-extensions-model-openai-2.0.5.jar"
for artifact in "$plane" "$plugin" "$openai"; do test -f "$artifact" || { echo "Missing $artifact" >&2; exit 1; }; done
mkdir -p "$root/output/runs"
work="$(mktemp -d "$root/output/runs/strategy-plane.XXXXXX")"
unzip -q "$plane" 'BOOT-INF/*' -d "$work"
test -f "$work/BOOT-INF/lib/agentscope-harness-2.0.5.jar"
test -f "$work/BOOT-INF/classes/io/agentscope/builder/web/catalog/ManagedTeamAssembler.class"
classpath="$work:$work/BOOT-INF/classes:$plugin:$openai:$work/BOOT-INF/lib/*"
javac --release 17 -proc:none -cp "$classpath" -d "$work" studio-deploy/tests/StrategyDataPlane.java
printf '%s\n' "$classpath"
