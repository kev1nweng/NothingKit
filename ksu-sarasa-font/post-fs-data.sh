#!/system/bin/sh
# Every app process mmaps system fonts by path, and KernelSU unmounts module mounts in non-root
# apps, so the fonts can't live under /system. Copy them next to the updatable system fonts
# (/data/fonts, outside the files/ directory that FontManagerService manages) with the same
# SELinux label. Runs before zygote and system_server start.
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
chcon -R u:object_r:font_data_file:s0 "$DEST"
