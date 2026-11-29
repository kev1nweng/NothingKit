#!/system/bin/sh
# One-shot: mounts the patched SurfaceFlinger only when armed, and disarms first, so whatever
# happens in this boot the next one is stock. Never mounts over a SurfaceFlinger other than the
# exact build it was patched from.
MODDIR=${0%/*}
STATE=/data/adb/nk_rackdefocus
LOG=$STATE/log
TARGET=/system/bin/surfaceflinger
mkdir -p $STATE
log() { echo "$(date '+%F %T') $*" >> $LOG; }

[ -f $STATE/arm_once ] || exit 0
rm -f $STATE/arm_once
sync

expected=$(cat $MODDIR/stock.sha256)
actual=$(sha256sum $TARGET | cut -d' ' -f1)
if [ "$actual" != "$expected" ]; then
    log "skip: $TARGET is $actual, patch is for $expected"
    exit 0
fi
patched=$(sha256sum $MODDIR/surfaceflinger | cut -d' ' -f1)
if [ "$patched" != "$(cat $MODDIR/patched.sha256)" ]; then
    log "skip: patched binary is damaged"
    exit 0
fi
chown root:shell $MODDIR/surfaceflinger
chmod 755 $MODDIR/surfaceflinger
chcon u:object_r:surfaceflinger_exec:s0 $MODDIR/surfaceflinger
# /data is nosuid, which blocks init's SELinux transition into the surfaceflinger domain.
log "ns $(readlink /proc/self/ns/mnt) init $(readlink /proc/1/ns/mnt)"
# toybox mount: busybox's remount looks the target up in /proc/mounts, which fails this early.
MOUNT=/system/bin/mount
if $MOUNT --bind $MODDIR/surfaceflinger $TARGET 2>>$LOG && $MOUNT -o remount,bind,suid $TARGET 2>>$LOG; then
    log "mounted for this boot"
else
    /system/bin/umount $TARGET 2>/dev/null
    log "mount failed, stock"
fi
