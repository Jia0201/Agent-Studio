#!/usr/bin/env bash
set -euo pipefail

# Start studio-agent-java Multi-Runtime Gateway (AgentScope + Pi + Google ADK coexisting).
# Examples:
#   ./studio-agent-java/bin/start-runtime.sh --runtime agentscope
#   ./studio-agent-java/bin/start-runtime.sh --runtime pi --port 18108
#   ./studio-agent-java/bin/start-runtime.sh --runtime google-adk --enabled-runtimes agentscope,pi,google-adk

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"
PROFILE="${STUDIO_ENV:-development}"

ARGS=()
while [[ $# -gt 0 ]]; do
  case "$1" in
    --profile)
      PROFILE="$2"
      shift 2
      ;;
    *)
      ARGS+=("$1")
      shift
      ;;
  esac
done

case "${PROFILE}" in
  development|test|production) export STUDIO_ENV="${PROFILE}" ;;
  *) echo "Unknown runtime profile" >&2; exit 64 ;;
esac
ENV_FILE="${MODULE_DIR}/config/runtime/${PROFILE}.env"
if [[ -f "${ENV_FILE}" ]]; then
  while IFS= read -r line || [[ -n "${line}" ]]; do
    [[ -z "${line}" || "${line}" =~ ^[[:space:]]*# ]] && continue
    key="${line%%=*}"
    val="${line#*=}"
    if [[ -z "${!key+x}" ]]; then
      export "${key}=${val}"
    fi
  done < "${ENV_FILE}"
fi

# Apply the same observability boundary as run_backend.py after loading the profile.
for key in "${!STUDIO_OBS_@}" "${!STUDIO_OBSERVABILITY_@}"; do
  if [[ "$key" != STUDIO_OBS_DEBUG_REDACT_PII ]]; then
    unset "$key"
  fi
done

JAR="${MODULE_DIR}/target/studio-agent-java-0.1.0.jar"
LIBS="${MODULE_DIR}/target/runtime-libs"
if [[ ! -f "${JAR}" || ! -d "${LIBS}" ]]; then
  echo "Build studio-agent-java first: ./mvnw -pl studio-agent-java -am package" >&2
  exit 1
fi

JAVA_BIN="${JAVA_HOME:+${JAVA_HOME}/bin/}java"
# Bash 3.2 treats an empty array as unset with nounset enabled.
exec "${JAVA_BIN}" -cp "${JAR}:${LIBS}/*" io.agentstudio.agent.runtime.gateway.AgentRuntimeMain ${ARGS[@]+"${ARGS[@]}"}
