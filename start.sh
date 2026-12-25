#!/bin/bash
# Starts the AI server and connects every phone or emulator plugged into this computer.
# ./start.sh            start the server and connect
# ./start.sh --install  also build the app and install it on them first
set -euo pipefail
cd "$(dirname "$0")"
ADB="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"
PORT="${AJUDA_PORT:-8787}"

command -v claude >/dev/null || { echo "Claude Code isn't installed on this computer."; exit 1; }
[ "$(node -p 'process.versions.node.split(".")[0]' 2>/dev/null || echo 0)" -ge 24 ] || { echo "Node 24 or newer is needed."; exit 1; }

devices() { "$ADB" devices | awk '$2 == "device" { print $1 }'; }

if [ "${1:-}" = "--install" ]; then
  [ -n "$(devices)" ] || { echo "No phone found. Plug it in and accept USB debugging on its screen."; exit 1; }
  (cd android && ./gradlew -q assembleDebug)
  for d in $(devices); do
    echo "Installing on $d"
    "$ADB" -s "$d" install -r android/app/build/outputs/apk/debug/app-debug.apk
  done
fi

# The link through the cable is lost when the phone is unplugged, so keep renewing it.
while true; do
  for d in $(devices); do "$ADB" -s "$d" reverse tcp:8787 "tcp:$PORT" >/dev/null 2>&1 || true; done
  sleep 5
done &
trap 'kill %1 2>/dev/null' EXIT

AJUDA_PORT="$PORT" node server/src/server.ts
