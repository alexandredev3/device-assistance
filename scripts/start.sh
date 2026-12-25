#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/phones.sh

export AJUDA_PORT="${AJUDA_PORT:-8787}"
export AJUDA_PROVIDER="${AJUDA_PROVIDER:-claude-code}"

if [ "$AJUDA_PROVIDER" = "claude-code" ]; then
  command -v claude >/dev/null || { echo "Claude Code isn't installed on this computer."; exit 1; }
fi
[ "$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)" -ge 24 ] || { echo "Node 24 or newer is needed."; exit 1; }

# The link through the cable is lost when the phone is unplugged, so keep renewing it while the server runs.
while kill -0 $$ 2>/dev/null; do
  for phone in $(phones); do "$ADB" -s "$phone" reverse tcp:8787 "tcp:$AJUDA_PORT" >/dev/null 2>&1 || true; done
  sleep 5
done &

exec node apps/server/src/server.ts
