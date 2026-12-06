#!/usr/bin/env bash
# Creates a real CPU spike on this machine. Linux, macOS or WSL2.
# Usage: ./scripts/spike.sh [seconds]   (default 300)
set -euo pipefail
SECS="${1:-300}"
if command -v stress-ng >/dev/null 2>&1; then
  echo "Starting stress-ng for ${SECS}s on all cores (CloudPilot may stop it after approval)..."
  stress-ng --cpu 0 --timeout "${SECS}s"
elif command -v stress >/dev/null 2>&1; then
  stress --cpu "$(nproc 2>/dev/null || sysctl -n hw.ncpu)" --timeout "$SECS"
else
  echo "Install stress-ng first:  sudo apt install stress-ng   (or: brew install stress-ng)"; exit 1
fi
