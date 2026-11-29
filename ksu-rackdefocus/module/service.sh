#!/system/bin/sh
# Confirms a patched boot (removes post-fs-data's `pending`) once boot has completed and the same
# SurfaceFlinger process has stayed up for a minute. If SF restarts, `pending` stays and the next
# boot is stock with the module disabled.
MODDIR=${0%/*}
STATE=/data/adb/nk_rackdefocus
log() { echo "$(date '+%F %T') $*" >> $STATE/log; }
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
pid=$(pidof surfaceflinger)
hash=$(sha256sum /proc/$pid/exe | cut -d' ' -f1)
log "boot completed, surfaceflinger $pid $hash"
[ -f $STATE/pending ] || exit 0
sleep 60
if [ "$(pidof surfaceflinger)" = "$pid" ] && [ "$hash" = "$(cat $MODDIR/patched.sha256)" ]; then
    rm -f $STATE/pending
    log "confirmed"
else
    log "not confirmed: surfaceflinger now $(pidof surfaceflinger)"
fi
