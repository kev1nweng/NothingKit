#!/system/bin/sh
# Mounts the patched SurfaceFlinger every boot, guarded: `pending` is created before mounting and
# removed by service.sh once the boot has completed with SF stable. If a boot finds it still there,
# the last patched boot never got that far, so the module disables itself (`disable`) and this boot
# is stock. Never mounts over a SurfaceFlinger other than the exact build it was patched from, so an
# OTA just falls back to stock.
MODDIR=${0%/*}
STATE=/data/adb/nk_rackdefocus
LOG=$STATE/log
TARGET=/system/bin/surfaceflinger
mkdir -p $STATE
log() { echo "$(date '+%F %T') $*" >> $LOG; }

if [ -f $STATE/disable ]; then
    log "skip: disabled (rm $STATE/disable to re-enable)"
    exit 0
fi
if [ -f $STATE/pending ]; then
    rm -f $STATE/pending
    touch $STATE/disable
    sync
    log "skip: last patched boot did not complete, disabled"
    exit 0
fi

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
touch $STATE/pending
sync
chown root:shell $MODDIR/surfaceflinger
chmod 755 $MODDIR/surfaceflinger
chcon u:object_r:surfaceflinger_exec:s0 $MODDIR/surfaceflinger
# /data is nosuid, which blocks init's SELinux transition into the surfaceflinger domain.
# toybox mount: busybox's remount looks the target up in /proc/mounts, which fails this early.
MOUNT=/system/bin/mount
if $MOUNT --bind $MODDIR/surfaceflinger $TARGET 2>>$LOG && $MOUNT -o remount,bind,suid $TARGET 2>>$LOG; then
    log "mounted"
    # RenderEngine on Vulkan (Ganesh): on GLES, SF's CPU-side composition (≈3 ms on slow frames)
    # and 10–13 ms GPU stalls missed the deadline around app launch / home; on Vulkan none did.
    # Set here so the boot guard above also covers it.
    setprop debug.renderengine.backend skiavkthreaded
else
    /system/bin/umount $TARGET 2>/dev/null
    rm -f $STATE/pending
    log "mount failed, stock"
fi
