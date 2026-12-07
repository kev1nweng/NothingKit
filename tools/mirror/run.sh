#!/bin/sh
# Usage: tools/mirror/run.sh <seconds> [scale divisor, default 4]   (ANDROID_SERIAL selects the phone)
# Captures the screen as the system screen recorder sees it (a mirroring virtual display) into
# /data/local/tmp/nkm/<uptime ms>.jpg, a frame per change. Builds on first use; runs as root.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [ ! -f build/mirror.jar ] || [ Mirror.java -nt build/mirror.jar ]; then
  mkdir -p build/classes
  javac -source 8 -target 8 -nowarn -cp "$SDK/platforms/$(ls "$SDK/platforms" | tail -1)/android.jar" -d build/classes Mirror.java 2>/dev/null
  "$SDK/build-tools/$(ls "$SDK/build-tools" | tail -1)/d8" --output build/mirror.jar build/classes/*.class 2>/dev/null
  adb push build/mirror.jar /data/local/tmp/nk_mirror.jar >/dev/null 2>&1 </dev/null
fi
adb shell 'rm -rf /data/local/tmp/nkm; mkdir /data/local/tmp/nkm' </dev/null
adb shell "CLASSPATH=/data/local/tmp/nk_mirror.jar app_process /system/bin Mirror /data/local/tmp/nkm $1 ${2:-4}" </dev/null
