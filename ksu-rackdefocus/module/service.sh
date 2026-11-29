#!/system/bin/sh
# Logs which SurfaceFlinger this boot runs, once boot completes.
STATE=/data/adb/nk_rackdefocus
until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 2; done
pid=$(pidof surfaceflinger)
echo "$(date '+%F %T') boot completed, surfaceflinger $pid $(sha256sum /proc/$pid/exe | cut -d' ' -f1)" >> $STATE/log
