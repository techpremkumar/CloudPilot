#!/usr/bin/env bash
# Build the Java MCP client and run a discovery + read-only demo against a running CloudPilot backend.
# Usage: ./scripts/mcp-demo.sh [demo|list|call <tool> [json]|resource <uri>|prompt <name> [json]]
set -euo pipefail
cd "$(dirname "$0")/.."
set -a; source .env; set +a

export CLOUDPILOT_URL="${CLOUDPILOT_URL:-http://localhost:8080}"
export CLOUDPILOT_EMAIL="${CLOUDPILOT_EMAIL:-${BOOTSTRAP_ADMIN_EMAIL:-admin@example.com}}"
export CLOUDPILOT_PASSWORD="${CLOUDPILOT_PASSWORD:-${BOOTSTRAP_ADMIN_PASSWORD:-}}"
: "${CLOUDPILOT_PASSWORD:?Set CLOUDPILOT_PASSWORD or BOOTSTRAP_ADMIN_PASSWORD}"

JAR="mcp-client/target/cloudpilot-mcp-client-0.1.0-SNAPSHOT.jar"
# Build only when needed: rebuilding a 16 MB Boot jar on every demo is slow.
# Set CLOUDPILOT_MCP_REBUILD=true after changing the client source.
if [[ ! -f "$JAR" || "${CLOUDPILOT_MCP_REBUILD:-false}" == "true" ]]; then
  mvn -q -B -f mcp-client/pom.xml -DskipTests package
fi
exec java -jar "$JAR" "$@"
