#!/bin/sh
# Usage: tools/screen/run.sh <milliseconds> [scale divisor, default 3]   (ANDROID_SERIAL selects the phone)
# Captures the screen as composited on the display (not the screen recorder's mirror) into
# /data/local/tmp/nks/<uptime ms>.jpg, back to back. Builds on first use; runs as root.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [ ! -f build/screen.jar ] || [ Screen.java -nt build/screen.jar ]; then
  mkdir -p build/classes
  javac -source 8 -target 8 -nowarn -cp "$SDK/platforms/$(ls "$SDK/platforms" | tail -1)/android.jar" -d build/classes Screen.java
  "$SDK/build-tools/$(ls "$SDK/build-tools" | tail -1)/d8" --output build/screen.jar build/classes/*.class
  adb push build/screen.jar /data/local/tmp/nk_screen.jar >/dev/null 2>&1 </dev/null
fi
adb shell 'rm -rf /data/local/tmp/nks; mkdir /data/local/tmp/nks' </dev/null
adb shell "CLASSPATH=/data/local/tmp/nk_screen.jar app_process /system/bin Screen /data/local/tmp/nks $1 ${2:-3}" </dev/null
