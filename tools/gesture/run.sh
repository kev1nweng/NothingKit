#!/bin/sh
# Regression scenarios for the swipe-up gesture (docs/gesture-start.md §5).
#
# Usage: tools/gesture/run.sh <scenario> <label> [flags]
#   scenario: recents (S10), flicks (S4/S5), verdict (S6), launch (S1), launchvis (S1, captured: tap → first moving frame), interrupt (S2), switch800 / switch650 (S7), reverse (S8)
#   label:    name of the run; raw logs go to $OUT/<label>-<scenario>.*
#   flags:    debug.nothingkit.trace for the run (N = native launcher), default empty
# ANDROID_SERIAL selects the phone. Apps: Amazon (home-screen icon at ICON), Chrome.
# Touches go through tools/touch; their kernel timestamps come from getevent (CLOCK_MONOTONIC,
# the clock of `logcat -v monotonic`), so tap → focus times need no on-device marker.
set -e
cd "$(dirname "$0")/../.."
SCEN=$1; LABEL=$2; FLAGS=${3:-}
OUT=${OUT:-${TMPDIR:-/tmp}/nk-gesture}; mkdir -p "$OUT"
BASE="$OUT/$LABEL-$SCEN"
AMAZON=com.amazon.mShop.android.shopping
ICON="1057 875"
SWIPE_HOME="swipe 640 2760 700 1700 140"

focus() { adb shell 'dumpsys window | grep -o "mCurrentFocus=Window{[^ ]* u0 [^/ }]*"' </dev/null | sed 's/.* //'; }
launch() { adb shell "am start -n \$(cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $1 | tail -1) >/dev/null 2>&1; sleep 2" </dev/null; }
touch_run() { tools/touch/run.sh >/dev/null 2>&1; }

case "$(focus)" in
  com.nothing.launcher|$AMAZON|com.android.chrome) ;;
  *) echo "ABORT: $(focus) in front (expects the launcher, Amazon or Chrome)"; exit 1 ;;
esac
adb shell "input keyevent HOME; sleep 1; setprop debug.nothingkit.trace '$FLAGS'; killall com.nothing.launcher; sleep 5" </dev/null
DEV=$(adb shell 'getevent -pl 2>/dev/null' </dev/null | awk '/^add device/{d=$4} /ABS_MT_POSITION_X/{print d; exit}')

launch $AMAZON
[ "$SCEN" = switch800 ] || [ "$SCEN" = switch650 ] && launch com.android.chrome
adb shell 'input keyevent HOME; sleep 1' </dev/null
[ "$SCEN" = switch800 ] || [ "$SCEN" = switch650 ] && launch com.android.chrome
[ "$SCEN" = interrupt ] || [ "$SCEN" = reverse ] && true

adb logcat -b all -c </dev/null
adb logcat -b events -b main -v monotonic -s input_focus wm_activity_launch_time NKTouch NothingKit </dev/null > "$BASE.log" & LC=$!
adb shell "getevent -lt $DEV" </dev/null > "$BASE.touch" & GE=$!

case $SCEN in
  launch)
    for i in 1 2 3 4 5 6 7 8 9 10; do
      printf 'focus com.nothing.launcher\ntap %s\nsleep 1800\n' "$ICON" | touch_run
      adb shell 'input keyevent HOME; sleep 1.5' </dev/null
    done ;;
  launchvis)
    (tools/screen/run.sh 17000 3 >/dev/null 2>&1 &)
    sleep 2
    for i in 1 2 3 4; do
      printf 'focus com.nothing.launcher\ntap %s\nsleep 1500\n' "$ICON" | touch_run
      adb shell 'input keyevent HOME; sleep 1.5' </dev/null
    done
    sleep 2
    rm -rf "$BASE.frames"; mkdir -p "$BASE.frames"
    adb shell 'cd /data/local/tmp/nks && tar cf - .' </dev/null | tar xf - -C "$BASE.frames"
    adb shell 'rm -rf /data/local/tmp/nks' </dev/null ;;
  recents)
    # S10: swipe up a little and hold into recents, ×5 (release → settled on RECENTS).
    for i in 1 2 3 4 5; do
      launch $AMAZON
      printf 'down 640 2760\nmove 640 2250 300\nsleep 700\nup\nsleep 1500\n' | touch_run
      echo "recents $i: $(focus)" >> "$BASE.result"
      adb shell 'input keyevent HOME; sleep 1' </dev/null
    done ;;
  flicks)
    # S4 / S5: diagonal flicks at several speeds from Amazon (the edge ones 30 / 45 ms).
    for spec in "70 900 2300" "110 950 2150" "150 330 2000" "30 760 2510" "45 500 2450" "300 640 1500"; do
      set -- $spec
      launch $AMAZON
      printf 'swipe 630 2760 %s %s %s\nsleep 1500\n' "$2" "$3" "$1" | touch_run
      echo "flick $1 ms: $(focus)" >> "$BASE.result"
    done ;;
  verdict)
    # S6: 10 flicks up and 10 sideways (to the previous app), each from Amazon / Chrome.
    for i in 1 2 3 4 5 6 7 8 9 10; do
      launch $AMAZON
      printf 'swipe 640 2760 700 1700 %s\nsleep 1300\n' $((40 + i * 12)) | touch_run
      echo "up $i: $(focus)" >> "$BASE.result"
    done
    for i in 1 2 3 4 5 6 7 8 9 10; do
      launch com.android.chrome; launch $AMAZON
      printf 'swipe 300 2765 1000 2740 %s\nsleep 1300\n' $((60 + i * 10)) | touch_run
      echo "side $i: $(focus)" >> "$BASE.result"
    done ;;
  interrupt)
    for i in 1 2 3 4 5 6 7 8 9 10; do
      printf 'focus com.nothing.launcher\ntap %s\nsleep %s\n%s\nsleep 1600\n' "$ICON" $((200 + i * 15)) "$SWIPE_HOME" | touch_run
      echo "run $i: $(focus)" >> "$BASE.result"
    done ;;
  switch800|switch650)
    P=${SCEN#switch}
    { i=0; while [ $i -lt 16 ]; do
        if [ $((i % 2)) = 0 ]; then echo "swipe 350 2765 900 2760 140"; else echo "swipe 900 2765 350 2760 140"; fi
        echo "sleep $((P - 140))"; i=$((i + 1)); done; echo "sleep 1500"; } | touch_run ;;
  reverse)
    for g in 430 450 470 490 510 530 550 570; do
      launch $AMAZON
      printf '%s\nsleep 380\ntap %s\nsleep %s\n%s\nsleep 1500\n' "$SWIPE_HOME" "$ICON" "$g" "$SWIPE_HOME" | touch_run
      echo "gap $g: $(focus)" >> "$BASE.result"
    done ;;
  *) echo "unknown scenario $SCEN"; kill $LC $GE; exit 2 ;;
esac

kill $LC $GE 2>/dev/null || true
adb shell 'pkill -f "getevent -lt"' </dev/null || true
adb shell 'dumpsys activity service com.nothing.launcher/com.android.quickstep.TouchInteractionService' </dev/null > "$BASE.gestures"
adb shell "setprop debug.nothingkit.trace ''; input keyevent HOME" </dev/null
python3 tools/gesture/analyze.py "$SCEN" "$BASE"
