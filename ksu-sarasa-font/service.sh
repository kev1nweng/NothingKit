#!/system/bin/sh
# If zygote can't build its font map from the Sarasa font_fallback.xml it aborts in a loop and the
# phone never leaves the boot animation. Give it two minutes, then drop the mount and restart it.
MODDIR=${0%/*}
[ -f "$MODDIR/boot_pending" ] || exit 0
i=0
while [ "$(getprop sys.boot_completed)" != 1 ] && [ $i -lt 120 ]; do
    sleep 1
    i=$((i + 1))
done
rm -f "$MODDIR/boot_pending"
if [ "$(getprop sys.boot_completed)" != 1 ]; then
    touch "$MODDIR/mount_failed"
    umount /system/etc/font_fallback.xml
    setprop ctl.restart zygote
fi
