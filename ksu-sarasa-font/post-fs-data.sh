#!/system/bin/sh
# Every app process mmaps system fonts by path, and KernelSU unmounts module mounts in non-root
# apps, so the fonts can't live under /system. Copy them next to the updatable system fonts
# (/data/fonts, outside the files/ directory that FontManagerService manages), labelled like
# /system/fonts: zygote may not search font_data_file directories. Runs before zygote starts.
MODDIR=${0%/*}
DEST=/data/fonts/nothingkit
mkdir -p "$DEST"
for f in "$MODDIR"/fonts/*.ttf; do
    name=$(basename "$f")
    if [ ! -f "$DEST/$name" ] || [ "$(stat -c %s "$f")" != "$(stat -c %s "$DEST/$name")" ]; then
        cp -f "$f" "$DEST/$name.tmp" && mv -f "$DEST/$name.tmp" "$DEST/$name"
    fi
done
# Remove fonts this version no longer ships.
for f in "$DEST"/*.ttf; do
    [ -f "$MODDIR/fonts/$(basename "$f")" ] || rm -f "$f"
done
chown -R 0:0 "$DEST"
chmod 0755 "$DEST"
chmod 0644 "$DEST"/*.ttf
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
# a copy where Sarasa replaces sans-serif, roboto* and the families Nothing's UI names directly
# (geist-*-fixed, aliased as inter-*-fixed; their pinned weight is kept).
ORIGIN=/system/etc/font_fallback.xml
OUT="$MODDIR/font_fallback.xml"
umount "$ORIGIN" 2>/dev/null
fonts=$(echo "$DEST"/*.ttf)
awk -v fonts="$fonts" '
function weight(stem) {
    if (stem ~ /ExtraLight/) return 200
    if (stem ~ /SemiBold/) return 600
    if (stem ~ /Light/) return 300
    if (stem ~ /Bold/) return 700
    return 400
}
function emit(only,    n, i, f, stem, w, it) {
    n = split(fonts, list, " ")
    for (i = 1; i <= n; i++) {
        f = list[i]; if (f == "") continue
        stem = f; sub(/.*\//, "", stem); sub(/\.ttf$/, "", stem)
        w = weight(stem); it = (stem ~ /Italic$/)
        if (only && (it || w != only)) continue
        printf "    <font weight=\"%d\" style=\"%s\">../..%s</font>\n", w, it ? "italic" : "normal", f
    }
}
skip { if ($0 ~ /<\/family>/) { print "  </family>"; skip = 0 }; next }
match($0, /<family name="[^"]+"/) {
    name = substr($0, RSTART + 14, RLENGTH - 15)
    only = -1
    if (name == "sans-serif" || name == "roboto" || name == "roboto-flex") only = 0
    else if (name == "geist-light-fixed") only = 300
    else if (name == "geist-regular-fixed" || name == "sans-serif-regular-fixed") only = 400
    if (only >= 0 && $0 !~ /\/>/) { print; emit(only); skip = 1; next }
}
{ print }
' "$ORIGIN" > "$OUT.tmp" && grep -q 'name="sans-serif">' "$OUT.tmp" && mv -f "$OUT.tmp" "$OUT" || exit 0
chmod 0644 "$OUT"
chcon u:object_r:system_font_fallback_file:s0 "$OUT"
touch "$MODDIR/boot_pending"
mount --bind "$OUT" "$ORIGIN"
