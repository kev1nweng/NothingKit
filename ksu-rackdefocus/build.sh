#!/bin/sh
# Patches this phone's stock SurfaceFlinger (patch.py) and packs the module into
# ../rackdefocus.zip. The output is only valid for that exact SurfaceFlinger build.
#   build.sh [stock surfaceflinger]   default: adb pull (must not be the patched one mounted)
set -e
cd "$(dirname "$0")"
rm -rf out && mkdir -p out/module
if [ -n "$1" ]; then cp "$1" out/stock; else adb pull /system/bin/surfaceflinger out/stock >/dev/null; fi
python3 -I patch.py out/stock out/module/surfaceflinger
cp module/* out/module/
shasum -a 256 out/stock | cut -d' ' -f1 > out/module/stock.sha256
shasum -a 256 out/module/surfaceflinger | cut -d' ' -f1 > out/module/patched.sha256
rm -f ../rackdefocus.zip
(cd out/module && zip -qr -0 ../../../rackdefocus.zip .)
echo "Built $(cd .. && pwd)/rackdefocus.zip"
