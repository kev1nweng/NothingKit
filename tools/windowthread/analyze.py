#!/usr/bin/env python3
"""P1 of docs/motion-research/20-window-thread.md: reads a launcher log taken with trace flag `v`
(`adb logcat -v monotonic -s NothingKit > log.txt`) and reports, per flight run, whether the
window thread kept every vsync while the main thread dropped frames, its callback delay and
work, and whether its copy of the motion matched the main thread's rects.

  analyze.py log.txt
"""
import re
import statistics
import sys

main_rx = re.compile(r"TRACE \d+ V m (\d+) ([\d.]+)")
thread_rx = re.compile(r"TRACE \d+ @nk\.window V s ([\d.]+) late (-?\d+) work (\d+) pres ([-\d.]+) n (\d+) d ([\d.]+) v (-?\d+)")
info_rx = re.compile(r"TRACE \d+ @nk\.window V thread (.*)")


def pct(xs, p):
    xs = sorted(xs)
    return xs[min(len(xs) - 1, int(len(xs) * p))] if xs else float("nan")


def main():
    mains, frames = [], []
    for line in open(sys.argv[1], errors="ignore"):
        if m := info_rx.search(line):
            print("thread:", m.group(1))
        elif m := main_rx.search(line):
            mains.append((float(m.group(2)), int(m.group(1))))
        elif m := thread_rx.search(line):
            t, late, work, pres, n, d, v = m.groups()
            frames.append(dict(t=float(t), late=int(late), work=int(work), pres=float(pres), n=int(n), d=float(d)))
    busy = [f for f in frames if f["n"] > 0]
    if not busy:
        print("no thread frames with a flight")
        return
    times = [f["t"] for f in frames]
    period = statistics.median([b - a for a, b in zip(times, times[1:]) if b > a]) if len(times) > 1 else 8.3
    print(f"vsync period ≈ {period:.2f} ms, thread frames with a flight: {len(busy)}")

    # Runs: thread frames with a flight, split at gaps longer than 200 ms.
    runs, cur = [], [busy[0]]
    for f in busy[1:]:
        if f["t"] - cur[-1]["t"] > 200:
            runs.append(cur)
            cur = []
        cur.append(f)
    runs.append(cur)
    main_times = sorted(t for t, _ in mains)
    for i, run in enumerate(runs):
        a, b = run[0]["t"], run[-1]["t"]
        mt = [t for t in main_times if a - 1 <= t <= b + 1]
        slots = [f["t"] for f in run]
        missed_main = [s for s in slots if not any(abs(s - t) < 1.0 for t in mt)]
        gaps = [y - x for x, y in zip(slots, slots[1:])]
        thread_skips = sum(round(g / period) - 1 for g in gaps if g > 1.5 * period)
        mgaps = [y - x for x, y in zip(mt, mt[1:])]
        main_skips = sum(round(g / period) - 1 for g in mgaps if g > 1.5 * period)
        late = [f["late"] for f in run]
        work = [f["work"] for f in run]
        d = [f["d"] for f in run]
        print(f"run {i}: {a:.1f}–{b:.1f} ms, {len(run)} thread frames, {len(mt)} main frames")
        print(f"  skipped vsyncs: thread {thread_skips}, main {main_skips}; thread frames with no main frame: {len(missed_main)}")
        print(f"  thread callback delay µs p50 {pct(late, .5)} p95 {pct(late, .95)} max {max(late)}")
        print(f"  thread work µs p50 {pct(work, .5)} p95 {pct(work, .95)} max {max(work)}")
        print(f"  copy vs main rect, max edge px: {max(d):.3f}")


if __name__ == "__main__":
    main()
