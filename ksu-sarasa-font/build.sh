#!/bin/sh
# Downloads Sarasa Gothic SC (hinted TTF) and packs the module into ../sarasa-font.zip.
set -e
VERSION=1.0.44
cd "$(dirname "$0")"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
gh release download "v$VERSION" -R be5invis/Sarasa-Gothic -p "SarasaGothicSC-TTF-$VERSION.7z" -D "$WORK"
mkdir -p "$WORK/out"
7z x -y -o"$WORK/out" "$WORK/SarasaGothicSC-TTF-$VERSION.7z" >/dev/null
rm -rf fonts && mkdir fonts && cp "$WORK"/out/*.ttf fonts/
python3 -I fix_metrics.py fonts/*.ttf
rm -f ../sarasa-font.zip
zip -qr -0 ../sarasa-font.zip . -x '.*' README.md build.sh fix_metrics.py
echo "Built $(cd .. && pwd)/sarasa-font.zip"
