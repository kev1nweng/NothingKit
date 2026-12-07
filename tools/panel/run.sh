#!/bin/sh
# Usage: tools/panel/run.sh start [max seconds, default 43200] | stop | sleep | status
#   start   keep the panel off (watchdog on the phone; survives adb disconnects)
#   stop    hand the panel back, phone stays awake (someone is about to use it)
#   sleep   hand the panel back and put the phone to sleep (left unattended)
#   status  watchdog pid, panel state, wakefulness, last log lines
# A power or volume key press on the phone also stops it and hands the panel back.
set -e
cd "$(dirname "$0")"
D=/data/local/tmp/nk_panel
case "$1" in
  start)
    if adb shell "mkdir -p $D; [ -f $D/pid ] && kill -0 \$(cat $D/pid) 2>/dev/null" </dev/null; then echo already running; exit 0; fi
    adb push keepoff.sh $D/keepoff.sh >/dev/null </dev/null
    adb shell "nohup setsid sh $D/keepoff.sh ${2:-43200} >/dev/null 2>&1 </dev/null &" </dev/null
    sleep 2
    "$0" status ;;
  stop|sleep)
    adb shell "echo $1 > $D/stop" </dev/null
    for i in 1 2 3 4 5 6; do
      sleep 1
      adb shell "[ -f $D/pid ]" </dev/null || break
    done
    "$0" status ;;
  status)
    adb shell "echo pid: \$(cat $D/pid 2>/dev/null || echo none); echo panel: \$(cat /sys/class/drm/card0-DSI-1/dpms); dumpsys power | grep mWakefulness= | sed -n 1p; tail -3 $D/log 2>/dev/null" </dev/null ;;
  *) sed -n '2,7p' "$0"; exit 2 ;;
esac
