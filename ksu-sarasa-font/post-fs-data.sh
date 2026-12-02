#!/system/bin/sh
# Every app process mmaps system fonts by path, and KernelSU unmounts module mounts in non-root
# apps, so the fonts can't live under /system. Copy them next to the updatable system fonts
# (/data/fonts, outside the files/ directory that FontManagerService manages), labelled like
# /system/fonts: zygote may not search font_data_file directories. Runs before zygote starts.
MODDIR=${0%/*}
DEST=/data/fonts/nothingkit
mkdir -p "$DEST"
for f in "$MODDIR"/fonts/*.ttf "$MODDIR"/fonts/*.otf; do
    [ -f "$f" ] || continue
    name=$(basename "$f")
    if [ ! -f "$DEST/$name" ] || [ "$f" -nt "$DEST/$name" ] || [ "$(stat -c %s "$f")" != "$(stat -c %s "$DEST/$name")" ]; then
        cp -fp "$f" "$DEST/$name.tmp" && mv -f "$DEST/$name.tmp" "$DEST/$name"
    fi
done
# Remove fonts this version no longer ships.
for f in "$DEST"/*.ttf "$DEST"/*.otf; do
    [ -f "$f" ] || continue
    [ -f "$MODDIR/fonts/$(basename "$f")" ] || rm -f "$f"
done
chown -R 0:0 "$DEST"
chmod 0755 "$DEST"
chmod 0644 "$DEST"/*.ttf "$DEST"/*.otf 2>/dev/null
chcon -R u:object_r:system_file:s0 "$DEST"

# Font choice: NothingKit's settings card sets persist.sys.nk_font=sarasa. Persistent props may
# not be loaded yet, so fall back to reading their store directly (protobuf: name, 0x12, len, value).
choice=$(getprop persist.sys.nk_font)
if [ -z "$choice" ] && grep -aq 'persist\.sys\.nk_font..sarasa' /data/property/persistent_properties 2>/dev/null; then
    choice=sarasa
fi
[ "$choice" = sarasa ] || exit 0
# service.sh removes this marker once the system has booted. Still there, or a rescue happened:
# a boot with the mount never finished, so keep stock fonts until the module is reinstalled.
if [ -f "$MODDIR/boot_pending" ] || [ -f "$MODDIR/mount_failed" ]; then
    rm -f "$MODDIR/boot_pending"
    touch "$MODDIR/mount_failed"
    exit 0
fi

# Zygote preloads font_fallback.xml and fixes Typeface.DEFAULT / SANS_SERIF from it before any app
# forks; the map system_server later hands apps can't replace them. So the zygote itself must read
# a copy whose sans-serif family is Sarasa. Families named directly (geist-*-fixed, roboto, …) stay
# as they are: Nothing's UI is laid out for them.
# With General Sans (fonts/GeneralSans-*.otf, which users download from Fontshare themselves: its
# license forbids redistributing it) sans-serif is General Sans, and Sarasa becomes a zh-Hans
# fallback family placed before Noto CJK's, so Han characters (and anything else General Sans
# lacks) come from Sarasa.
ORIGIN=/system/etc/font_fallback.xml
OUT="$MODDIR/font_fallback.xml"
umount "$ORIGIN" 2>/dev/null
sarasa=$(ls "$DEST"/Sarasa*.ttf 2>/dev/null | tr '\n' ' ')
latin=$(ls "$DEST"/GeneralSans-*.otf 2>/dev/null | grep -v Variable | tr '\n' ' ')
awk -v sarasa="$sarasa" -v latin="$latin" '
function weight(stem) {
    stem = tolower(stem)
    if (stem ~ /extralight/) return 200
    if (stem ~ /semibold/) return 600
    if (stem ~ /light/) return 300
    if (stem ~ /medium/) return 500
    if (stem ~ /bold/) return 700
    return 400
}
function emit(fonts,    n, i, f, stem, w, it, list) {
    n = split(fonts, list, " ")
    for (i = 1; i <= n; i++) {
        f = list[i]; if (f == "") continue
        stem = f; sub(/.*\//, "", stem); sub(/\.(ttf|otf)$/, "", stem)
        w = weight(stem); it = (stem ~ /Italic$/)
        printf "    <font weight=\"%d\" style=\"%s\">../..%s</font>\n", w, it ? "italic" : "normal", f
    }
}
skip { if ($0 ~ /<\/family>/) { print "  </family>"; skip = 0 }; next }
/<family name="sans-serif">/ { print; emit(latin != "" ? latin : sarasa); skip = 1; next }
latin != "" && !cjk && /<family lang="zh-Hans">/ { print "  <family lang=\"zh-Hans\">"; emit(sarasa); print "  </family>"; cjk = 1 }
{ print }
' "$ORIGIN" > "$OUT.tmp" && grep -q 'name="sans-serif">' "$OUT.tmp" && mv -f "$OUT.tmp" "$OUT" || exit 0
chmod 0644 "$OUT"
chcon u:object_r:system_font_fallback_file:s0 "$OUT"
touch "$MODDIR/boot_pending"
mount --bind "$OUT" "$ORIGIN"
