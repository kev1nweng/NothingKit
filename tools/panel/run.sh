#!/bin/sh
# Usage: tools/panel/run.sh start [max seconds, default 43200] | pause <seconds> | resume | stop | sleep | status
#   start   keep the panel off (watchdog on the phone; survives adb disconnects)
#   pause   light the panel for a run that needs it (touch, 120 Hz vsync); off again after the
#           given seconds at the latest, or on resume
#   stop    hand the panel back, phone stays awake (someone is about to use it)
#   sleep   hand the panel back and put the phone to sleep (left unattended)
#   status  watchdog pid, panel state, wakefulness, last log lines
# A power or volume key press on the phone also stops it and hands the panel back.
set -e
cd "$(dirname "$0")"
SELF="$PWD/$(basename "$0")"
D=/data/local/tmp/nk_panel
case "$1" in
  start)
    if adb shell "mkdir -p $D; [ -f $D/pid ] && kill -0 \$(cat $D/pid) 2>/dev/null" </dev/null; then echo already running; exit 0; fi
    adb push keepoff.sh $D/keepoff.sh >/dev/null </dev/null
    adb shell "nohup setsid sh $D/keepoff.sh ${2:-43200} >/dev/null 2>&1 </dev/null &" </dev/null
    sleep 2
    "$SELF" status ;;
  pause)
    # A watchdog that exited (a key press handed the panel back) would leave it lit after the run.
    "$SELF" start >/dev/null
    adb shell "echo \$(( \$(cut -d. -f1 /proc/uptime) + ${2:?seconds} )) > $D/pause" </dev/null
    for i in 1 2 3 4 5; do sleep 1; [ "$(adb shell cat /sys/class/drm/card0-DSI-1/dpms </dev/null | tr -d '\r')" = On ] && break; done
    "$SELF" status ;;
  resume)
    "$SELF" start >/dev/null
    adb shell "rm -f $D/pause" </dev/null
    for i in 1 2 3 4 5; do sleep 1; [ "$(adb shell cat /sys/class/drm/card0-DSI-1/dpms </dev/null | tr -d '\r')" = Off ] && break; done
    "$SELF" status ;;
  stop|sleep)
    adb shell "echo $1 > $D/stop" </dev/null
    for i in 1 2 3 4 5 6; do
      sleep 1
      adb shell "[ -f $D/pid ]" </dev/null || break
    done
    "$SELF" status ;;
  status)
    adb shell "echo pid: \$(cat $D/pid 2>/dev/null || echo none); echo panel: \$(cat /sys/class/drm/card0-DSI-1/dpms); dumpsys power | grep mWakefulness= | sed -n 1p; tail -3 $D/log 2>/dev/null" </dev/null ;;
  *) sed -n '2,10p' "$0"; exit 2 ;;
esac
