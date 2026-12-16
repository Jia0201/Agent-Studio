#!/bin/sh
set -eu
role="$1"
shift
if [ "$role" = runtime ]; then
  : "${STUDIO_AGENT_RUNTIME_TOKEN:?required}" "${STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN:?required}"
  if [ "$STUDIO_AGENT_RUNTIME_TOKEN" = "$STUDIO_AGENT_RUNTIME_INTERNAL_TOKEN" ]; then
    echo "runtime service credentials must be distinct" >&2
    exit 64
  fi
  exec "$@"
fi
: "${BUILDER_JWT_SECRET:?required}"
: "${BUILDER_INTERNAL_TOKEN:?required}"
case "$role" in
  control)
    : "${AISTIO_PRODUCT_DSN:?required}" "${AISTIO_STORAGE_DSN:?required}" "${BUILDER_VAULT_MASTER_KEY:?required}"
    ;;
  dataplane)
    : "${BUILDER_DB_URL:?required}" "${BUILDER_DB_USER:?required}" "${BUILDER_DB_PASSWORD:?required}" "${BUILDER_VAULT_MASTER_KEY:?required}"
    ;;
  scheduler)
    : "${BUILDER_DB_URL:?required}" "${BUILDER_DB_USER:?required}" "${BUILDER_DB_PASSWORD:?required}"
    ;;
  gateway) ;;
  *) echo "unknown AgentScope component" >&2; exit 64 ;;
esac
exec "$@"
