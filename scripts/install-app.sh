#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/.."
source scripts/phones.sh

[ -n "$(phones)" ] || { echo "No phone found. Plug it in and accept USB debugging on its screen."; exit 1; }

(cd apps/android && ./gradlew -q assembleDebug)
for phone in $(phones); do
  echo "Installing on $phone"
  "$ADB" -s "$phone" install -r apps/android/app/build/outputs/apk/debug/app-debug.apk
done
