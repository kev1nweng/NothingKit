# ksu-rackdefocus

RackDefocus (the lens-defocus blur from Blur Lab) as SurfaceFlinger's window blur, by patching a
copy of the phone's own `/system/bin/surfaceflinger` and bind-mounting it. No code is injected:
`patch.py` rewrites the three `KawaseBlurDualFilterV2` shaders and two constants.

- `kScales` {4, 8, 16, 32} → all 4: every intermediate surface stays at 1/4.
- `filterDepth = min(3, …)` → `min(1, …)` in `generateTemporaryImage`: one down and one up pass.
- `sksl/sf_quarter.sksl` (full → 1/4, HDR 4×4 box, shifted half a texel), `sf_half.sksl` (2×2 quad
  average), `sf_gather.sksl` (disc gather over quads; disc radius = SF blur radius × 48 / 102, so the
  shade's 102 is a 48 px disc; capped at 16 texels). Each must not be longer than the stock shader
  in `stock/` (copied from AOSP android17-release), which it replaces in place.

Blur Lab's benchmark runs both pipelines with SF's uniforms (Adreno 825, whole screen, same run):
SF radius 102: stock V2 ≈ 0.75 ms, RackDefocus ≈ 1.22 ms (gather ≈ 0.81 ms; a loop over the disc
cost ≈ 1.35 ms); radius 51: ≈ 0.45 vs ≈ 0.66 ms.

Every site is found by content (stock shader text, the kScales floats, the clamp's instruction
pattern inside the function named by the binary's MiniDebugInfo) and must match exactly once, or
nothing is written. Blur Lab's "SF" mode runs the same `.sksl` files the same way.

## Test (one boot only)

```sh
./build.sh [stock surfaceflinger]   # → ../rackdefocus.zip, valid for that exact SF build
adb shell su -c 'ksud module install /data/local/tmp/rackdefocus.zip'
adb shell su -c 'mkdir -p /data/adb/nk_rackdefocus && touch /data/adb/nk_rackdefocus/arm_once'
adb reboot
```

`post-fs-data.sh` mounts only when `arm_once` exists and deletes it first, and only over the
SurfaceFlinger whose SHA-256 it was built from; the next boot is stock whatever happens. The log is
`/data/adb/nk_rackdefocus/log`.

Notes:
- `/data` is nosuid, which blocks init's SELinux transition into the surfaceflinger domain
  (`execute_no_trans` denied, SF never starts): the bind mount is remounted `suid`, with toybox
  `/system/bin/mount` (busybox's remount fails at post-fs-data).
- Don't hot-swap SF after boot: `ctl.restart surfaceflinger` restarts zygote, and repeated zygote
  restarts make Zygisk Next stop itself for the boot ("Stop zygisk due to crash"), taking Vector
  and NothingKit's hooks with it.
