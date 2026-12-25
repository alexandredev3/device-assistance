ADB="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platform-tools/adb"

phones() { "$ADB" devices | awk '$2 == "device" { print $1 }'; }
