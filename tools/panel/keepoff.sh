#!/system/bin/sh
# Runs on the phone as root (see run.sh). Keeps the panel off while automated runs leave the
# phone awake: `cmd display power-off` is a one-shot override that any later display state
# change undoes, and with stay_on_while_plugged_in the phone never sleeps on its own.
# Every 2 s it reads the panel's DPMS state (a sysfs read, nothing asks system_server) and
# powers the panel off again if it came on. A power or volume key press means a person has
# the phone: the panel is handed back (power-reset) and the watchdog exits. After MAX_S
# seconds, or when asked to stop with sleep, the phone is put to sleep for real.
# A pause file (holding an uptime deadline in seconds) lights the panel for a run that needs it:
# with the panel off the display state is OFF, so the touch controller sleeps and SurfaceFlinger
# runs on a 60 Hz software vsync. Past the deadline, or once the file is gone, it goes off again.
DIR=/data/local/tmp/nk_panel
DPMS=/sys/class/drm/card0-DSI-1/dpms
MAX_S=${1:-43200}
log() { echo "$(date '+%m-%d %H:%M:%S') $*" >> $DIR/log; }

asleep() { dumpsys power | grep -q 'mWakefulness=Asleep'; }
handback() { cmd display power-reset 0; }
sleep_phone() {
  handback
  input keyevent KEYCODE_SLEEP
  sleep 2
  if asleep; then log "asleep"; else log "SLEEP FAILED, powering the panel off"; cmd display power-off 0; fi
}

echo $$ > $DIR/pid
rm -f $DIR/escape $DIR/stop $DIR/pause
for name in pmic_pwrkey pmic_resin gpio-keys; do
  dev=$(getevent -pl 2>/dev/null | awk -v n="\"$name\"" '/^add device/{d=$4} $1=="name:" && $2==n{print d}')
  [ -n "$dev" ] && (getevent -lq "$dev" | grep -m1 -q DOWN && echo "$name" > $DIR/escape) &
done
log "start pid $$ max ${MAX_S}s"
cmd display power-off 0
start=$(date +%s)
while true; do
  if [ -f $DIR/escape ]; then log "key on $(cat $DIR/escape): handing the panel back"; handback; break; fi
  if [ -f $DIR/stop ]; then
    how=$(cat $DIR/stop)
    log "stop ($how)"
    if [ "$how" = sleep ]; then sleep_phone; else handback; fi
    break
  fi
  if [ $(( $(date +%s) - start )) -ge "$MAX_S" ]; then log "time limit"; sleep_phone; break; fi
  if [ -f $DIR/pause ]; then
    now=$(cut -d. -f1 /proc/uptime)
    if [ "$now" -lt "$(cat $DIR/pause)" ]; then
      [ -z "$paused" ] && { log "paused until uptime $(cat $DIR/pause)"; handback; paused=1; }
      sleep 1; continue
    fi
    rm -f $DIR/pause; log "pause expired"
  fi
  [ -n "$paused" ] && { log "resumed"; paused=; }
  if [ "$(cat $DPMS)" != Off ]; then log "panel came on, off again"; cmd display power-off 0; fi
  sleep 2
done
pkill -f "getevent -lq" 2>/dev/null
rm -f $DIR/pid
