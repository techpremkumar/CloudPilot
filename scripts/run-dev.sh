#!/usr/bin/env bash
# Runs the backend with a small heap for 8 GB machines.
set -euo pipefail
cd "$(dirname "$0")/../backend"
set -a; source ../.env; set +a
: "${JWT_SECRET:?Set JWT_SECRET in .env (openssl rand -base64 48)}"
export DB_URL="jdbc:postgresql://localhost:${DB_PORT:-5432}/${POSTGRES_DB}"
export DB_USER="${POSTGRES_USER}" DB_PASSWORD="${POSTGRES_PASSWORD}"
export JAVA_TOOL_OPTIONS="-Xms256m -Xmx1g -XX:+UseSerialGC -XX:MaxMetaspaceSize=192m"
mvn spring-boot:run
