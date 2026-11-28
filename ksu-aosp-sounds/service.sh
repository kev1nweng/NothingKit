#!/system/bin/sh
# The internal media volume is only rescanned on OS updates; index the added sounds once the
# media provider is up (it starts after the first unlock).
until [ "$(getprop sys.boot_completed)" = "1" ]; do sleep 2; done
until content call --uri content://media/none --method scan_volume --arg internal >/dev/null 2>&1; do
    sleep 5
done
