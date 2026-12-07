#!/bin/sh
# Usage: tools/sksl/run.sh <file.sksl>...   (ANDROID_SERIAL selects the phone)
# Compiles the shaders on the phone with the platform's own Skia (the runtime-effect compiler
# SurfaceFlinger uses): a shader that fails to compile there aborts SurfaceFlinger at boot.
set -e
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
if [ ! -f "$HERE/build/sksl.jar" ] || [ "$HERE/Check.java" -nt "$HERE/build/sksl.jar" ]; then
  mkdir -p "$HERE/build/classes"
  javac -source 8 -target 8 -nowarn -cp "$SDK/platforms/$(ls "$SDK/platforms" | tail -1)/android.jar" -d "$HERE/build/classes" "$HERE/Check.java"
  "$SDK/build-tools/$(ls "$SDK/build-tools" | tail -1)/d8" --output "$HERE/build/sksl.jar" "$HERE"/build/classes/*.class
fi
adb push "$HERE/build/sksl.jar" /data/local/tmp/nk_sksl.jar >/dev/null 2>&1 </dev/null
adb shell 'rm -rf /data/local/tmp/nk_sksl; mkdir /data/local/tmp/nk_sksl' </dev/null
names=""
for f in "$@"; do
  adb push "$f" "/data/local/tmp/nk_sksl/$(basename "$f")" >/dev/null 2>&1 </dev/null
  names="$names /data/local/tmp/nk_sksl/$(basename "$f")"
done
adb shell "CLASSPATH=/data/local/tmp/nk_sksl.jar app_process /system/bin Check $names; rc=\$?; rm -rf /data/local/tmp/nk_sksl /data/local/tmp/nk_sksl.jar; exit \$rc" </dev/null
