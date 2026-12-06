#!/bin/sh
# Usage: tools/touch/run.sh < script   (ANDROID_SERIAL selects the phone)
# Builds the replayer on first use and runs the script from stdin on the phone as root.
set -e
cd "$(dirname "$0")"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [ ! -f build/touch.jar ] || [ Touch.java -nt build/touch.jar ]; then
  mkdir -p build/classes
  javac -source 8 -target 8 -nowarn -d build/classes Touch.java 2>/dev/null
  "$SDK/build-tools/$(ls "$SDK/build-tools" | tail -1)/d8" --output build/touch.jar build/classes/*.class
  adb push build/touch.jar /data/local/tmp/nk_touch.jar >/dev/null 2>&1 </dev/null
fi
DEVICE=$(adb shell 'getevent -pl 2>/dev/null' </dev/null | awk '/^add device/{d=$4} /ABS_MT_POSITION_X/{print d; exit}')
adb shell "CLASSPATH=/data/local/tmp/nk_touch.jar app_process /system/bin Touch $DEVICE"
