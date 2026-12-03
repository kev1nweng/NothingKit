#!/bin/sh
# Downloads the module's fonts and packs it into ../sarasa-font.zip:
# - Sarasa Gothic SC (hinted TTF), its curly quotes and middle dot made proportional from Sarasa UI SC
#   (proportional_quotes.py) and its head bbox shrunk by fix_metrics.py;
# - Geist Serif Regular, plus Medium / SemiBold / Bold derived by embolden.py (needs fontforge);
# - Noto Serif SC (variable, wght 200-900) from google/fonts.
# All three are under the SIL Open Font License 1.1.
set -e
SARASA=1.0.44
GEIST=v1.9.2
NOTO_SERIF_SC=8b0a1d0f5983c89bc2b93f1b5fb55f9e252744b5 # google/fonts commit
cd "$(dirname "$0")"
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
gh release download "v$SARASA" -R be5invis/Sarasa-Gothic -p "SarasaGothicSC-TTF-$SARASA.7z" -D "$WORK"
mkdir -p "$WORK/out"
7z x -y -o"$WORK/out" "$WORK/SarasaGothicSC-TTF-$SARASA.7z" >/dev/null
gh release download "v$SARASA" -R be5invis/Sarasa-Gothic -p "SarasaUiSC-TTF-$SARASA.7z" -D "$WORK"
7z x -y -o"$WORK/ui" "$WORK/SarasaUiSC-TTF-$SARASA.7z" >/dev/null
rm -rf fonts && mkdir fonts && cp "$WORK"/out/*.ttf fonts/
python3 -I proportional_quotes.py "$WORK/ui" fonts/Sarasa*.ttf
python3 -I fix_metrics.py fonts/Sarasa*.ttf
curl -fsSL -o fonts/GeistSerif-Regular.ttf \
    "https://raw.githubusercontent.com/vercel/geist-font/$GEIST/fonts/GeistSerif/ttf/GeistSerif-Regular.ttf"
fontforge -quiet -lang=py -script embolden.py fonts/GeistSerif-Regular.ttf fonts 2>/dev/null
curl -fsSL -o fonts/NotoSerifSC-VF.ttf \
    "https://raw.githubusercontent.com/google/fonts/$NOTO_SERIF_SC/ofl/notoserifsc/NotoSerifSC%5Bwght%5D.ttf"
rm -f ../sarasa-font.zip
zip -qr -0 ../sarasa-font.zip . -x '.*' README.md build.sh fix_metrics.py embolden.py proportional_quotes.py
echo "Built $(cd .. && pwd)/sarasa-font.zip"
