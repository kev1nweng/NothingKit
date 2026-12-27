#!/bin/bash
# Random rapid recents sequences, captured frame by frame, scanned for one-frame flashes and jumps.
#
# Usage: tools/recents/run.sh <seed> <label> [trace flags] [chunks, default 6] [ops per chunk, default 12]
# Output in $OUT (default $TMPDIR/nk-recents): <label>.ops / .script / .touch / .log / .frames/ / .suspects/
# The panel must be lit (touch replays don't reach a sleeping touch IC). ANDROID_SERIAL selects the phone.
set -e
cd "$(dirname "$0")/../.."
SEED=$1; LABEL=$2; FLAGS=${3:-}; CHUNKS=${4:-6}; PER=${5:-12}
OUT=${OUT:-${TMPDIR:-/tmp}/nk-recents}; mkdir -p "$OUT"
BASE="$OUT/$LABEL"
APPS="com.zhihu.android com.android.chrome com.amazon.mShop.android.shopping"

focus() { adb shell 'dumpsys window | grep -o "mCurrentFocus=Window{[^ ]* u0 [^/ }]*"' </dev/null | sed 's/.* //'; }
case "$(focus)" in
  com.nothing.launcher|com.amazon.mShop.android.shopping|com.android.chrome|com.zhihu.android|com.google.android.apps.maps|com.pinterest) ;;
  *) echo "ABORT: $(focus) in front"; exit 1 ;;
esac

python3 tools/recents/fuzz.py gen "$SEED" "$CHUNKS" "$PER" > "$BASE.script" 2> "$BASE.ops"
adb shell "input keyevent HOME; sleep 1; setprop debug.nothingkit.trace '$FLAGS'; killall com.nothing.launcher; sleep 5" </dev/null
for p in $APPS; do adb shell "am start -n \$(cmd package resolve-activity --brief -c android.intent.category.LAUNCHER $p | tail -1) >/dev/null 2>&1; sleep 2" </dev/null; done
adb shell 'input keyevent HOME; sleep 1.5' </dev/null
DEV=$(adb shell 'getevent -pl 2>/dev/null' </dev/null | awk '/^add device/{d=$4} /ABS_MT_POSITION_X/{print d; exit}')
# Build / push the touch replayer once, outside the capture.
echo "sleep 1" | tools/touch/run.sh >/dev/null

adb logcat -b all -c </dev/null
adb logcat -b main -b events -v monotonic -s NothingKit NKTouch input_focus wm_task_moved TaskThumbnailView </dev/null > "$BASE.log" & LC=$!
adb shell "getevent -lt $DEV" </dev/null > "$BASE.touch" & GE=$!
(tools/screen/run.sh 600000 4 >/dev/null 2>&1 &)
sleep 2

i=0
awk -v base="$BASE" 'BEGIN{n=0} /^#chunk/{n++; next} {print > (base ".chunk" n)}' "$BASE.script"
while [ -f "$BASE.chunk$i" ]; do
  if ! tools/touch/run.sh < "$BASE.chunk$i" | grep -q done; then echo "chunk $i aborted: $(focus)"; break; fi
  i=$((i + 1))
done
sleep 1

adb shell 'pkill -f "app_process /system/bin Screen"; pkill -f "getevent -lt"' </dev/null || true
kill $LC $GE 2>/dev/null || true
rm -f "$BASE".chunk*
rm -rf "$BASE.frames"; mkdir -p "$BASE.frames"
adb shell 'cd /data/local/tmp/nks && tar cf - .' </dev/null | tar xf - -C "$BASE.frames"
adb shell 'rm -rf /data/local/tmp/nks' </dev/null
adb shell 'dumpsys activity service com.nothing.launcher/com.android.quickstep.TouchInteractionService' </dev/null > "$BASE.gestures"
adb shell "setprop debug.nothingkit.trace ''" </dev/null
echo "chunks run: $i; final focus: $(focus)"
python3.11 tools/recents/fuzz.py scan "$BASE"
