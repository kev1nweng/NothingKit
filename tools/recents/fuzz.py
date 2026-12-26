#!/usr/bin/env python3
"""Random rapid recents sequences and a one-frame glitch detector (tools/recents/run.sh).

  fuzz.py gen <seed> <chunks> <ops per chunk>   chunk scripts for tools/touch on stdout, one chunk per
                                                block ending in a line `#chunk`; the op names go to stderr
  fuzz.py scan <base>                           frames in <base>.frames, touches in <base>.touch:
                                                lists suspect frames with the op running at the time
                                                and writes a strip of the frames around each one
                                                to <base>.suspects/

Screen geometry is the test phone's (1260 × 2800, gesture navigation, the overview card centred at
y ≈ 1300). Taps only hit card / icon spots of apps where a stray tap is harmless (Amazon, Chrome, Zhihu).
Icon taps go to the dock's Chrome only: a card scroll that lands on the home screen turns its page, and
a tap on a home-screen slot then opened whatever sat there on the next page (Outlook, once). Every op
is gated on the focused app, not only each chunk (the gate's dumpsys adds ≈0.1 s before each op, so
sequences from before 2026-12-26 are not comparable seed for seed).
"""
import os
import random
import re
import sys

APPS = "com.nothing.launcher,com.amazon.mShop,com.android.chrome,com.zhihu.android,com.google.android.apps.maps,com.pinterest"
ICONS = [(772, 2360)]  # Chrome in the dock (the same on every home-screen page)

# name, weight, builder(rng) → script lines
def flick_home(r):
    return [f"swipe {r.randint(560, 720)} 2760 {r.randint(350, 950)} {r.randint(1100, 1900)} {r.randint(50, 180)}"]

def slow_home(r):
    return [f"swipe 640 2760 {r.randint(500, 800)} {r.randint(1300, 1800)} {r.randint(250, 450)}"]

def hold_overview(r):
    return ["down 640 2760", f"move {r.randint(600, 700)} {r.randint(2100, 2350)} {r.randint(180, 330)}",
            f"sleep {r.randint(220, 600)}", "up"]

def quick_switch(r):
    if r.random() < 0.5:
        return [f"swipe 350 2765 900 2760 {r.randint(90, 180)}"]
    return [f"swipe 900 2765 350 2760 {r.randint(90, 180)}"]

def card_tap(r):
    return [f"tap {r.randint(600, 660)} {r.randint(1150, 1500)}"]

def card_scroll(r):
    y = r.randint(1100, 1500)
    if r.random() < 0.6:
        return [f"swipe 250 {y} {r.randint(900, 1150)} {y} {r.randint(100, 250)}"]
    return [f"swipe 1050 {y} {r.randint(150, 400)} {y} {r.randint(100, 250)}"]

def card_dismiss(r):
    return [f"swipe 630 1600 {r.randint(560, 700)} {r.randint(250, 500)} {r.randint(90, 160)}"]

def icon_tap(r):
    x, y = r.choice(ICONS)
    return [f"tap {x} {y}"]

def drag_back(r):
    y = r.randint(2000, 2350)
    return ["down 640 2760", f"move 640 {y} {r.randint(120, 250)}", f"move 640 2740 {r.randint(100, 220)}", "up"]

OPS = [
    ("flick", 14, flick_home), ("slowhome", 5, slow_home), ("hold", 16, hold_overview),
    ("switch", 10, quick_switch), ("cardtap", 14, card_tap), ("scroll", 10, card_scroll),
    ("dismiss", 3, card_dismiss), ("icon", 14, icon_tap), ("dragback", 5, drag_back),
]


def gen(seed, chunks, per):
    r = random.Random(seed)
    names = []
    for _ in range(chunks):
        for _ in range(per):
            print(f"focusany {APPS}")
            name, _, build = r.choices(OPS, weights=[w for _, w, _ in OPS])[0]
            names.append(name)
            for line in build(r):
                print(line)
            # Mostly short gaps (interrupting the last op's motion), sometimes a rest.
            gap = r.choice([r.randint(0, 120), r.randint(80, 300), r.randint(250, 700)])
            print(f"sleep {gap}")
        print("sleep 600")
        print("#chunk")
    print(" ".join(names), file=sys.stderr)


def scan(base):
    import numpy as np
    from PIL import Image

    d = base + ".frames"
    files = sorted((int(f.split(".")[0]), f) for f in os.listdir(d) if f.endswith(".jpg"))
    times = [t for t, _ in files]
    def load(f):
        im = Image.open(os.path.join(d, f)).convert("L")
        return np.asarray(im.resize((im.width // 2, im.height // 2)), dtype=np.float32)
    ok = []
    for t, f in files:
        try:
            ok.append((t, f, load(f)))
        except Exception:
            pass
    files = [(t, f) for t, f, _ in ok]
    times = [t for t, _ in files]
    frames = [a for _, _, a in ok]

    downs = [float(m.group(1)) * 1000 for m in re.finditer(r"\[\s*([\d.]+)\]\s+EV_KEY\s+BTN_TOUCH\s+DOWN", open(base + ".touch", errors="ignore").read())]
    names = open(base + ".ops").read().split()
    def op_at(t):
        k = max((i for i, dt in enumerate(downs) if dt <= t), default=-1)
        if k < 0:
            return "-"
        return f"#{k} {names[k] if k < len(names) else '?'} +{t - downs[k]:.0f}ms"

    def diff(a, b):
        return float(np.abs(frames[a] - frames[b]).mean())

    n = len(frames)
    dd = [diff(i, i + 1) for i in range(n - 1)]
    out = []
    for i in range(1, n - 1):
        a, b = dd[i - 1], dd[i]
        if times[i + 1] - times[i - 1] > 40:
            continue
        skip = diff(i - 1, i + 1)
        # A frame unlike both neighbours, which agree with each other: a one-frame flash.
        if min(a, b) > 2.5 and skip < 0.4 * min(a, b):
            out.append((i, "flash", f"in {a:.1f} out {b:.1f} skip {skip:.1f}"))
    for i in range(3, n - 4):
        if times[i + 1] - times[i] > 20:
            continue
        around = sorted(dd[i - 3:i] + dd[i + 1:i + 4])
        ref = around[len(around) // 2]
        if dd[i] > 6 and dd[i] > 4 * max(ref, 0.8):
            out.append((i, "jump", f"{dd[i]:.1f} vs {ref:.1f}"))
    out.sort()
    sd = base + ".suspects"
    os.makedirs(sd, exist_ok=True)
    for f in os.listdir(sd):
        os.remove(os.path.join(sd, f))
    for i, kind, why in out:
        print(f"{times[i]} {kind:5} {why:28} {op_at(times[i])}")
        strip = [Image.open(os.path.join(d, files[j][1])) for j in range(max(0, i - 2), min(n, i + 4))]
        w, h = strip[0].size
        sheet = Image.new("RGB", (w * len(strip) + 4 * (len(strip) - 1), h), "white")
        for k, im in enumerate(strip):
            sheet.paste(im, (k * (w + 4), 0))
        sheet.save(os.path.join(sd, f"{times[i]}-{kind}.jpg"), quality=85)
    print(f"{n} frames, {len(downs)} touches, {len(out)} suspects")


if __name__ == "__main__":
    if sys.argv[1] == "gen":
        gen(int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4]))
    else:
        scan(sys.argv[2])
