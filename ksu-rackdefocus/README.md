# ksu-rackdefocus

RackDefocus (a lens-defocus blur) as SurfaceFlinger's window blur, by patching a
copy of the phone's own `/system/bin/surfaceflinger` and bind-mounting it. No code is injected:
`patch.py` rewrites the three `KawaseBlurDualFilterV2` shaders, two blur constants and the GPU cache limit, and moves the
up-sample shader's text (the gather is longer than the stock 1093 bytes) into the zero padding after
the first read-only LOAD segment, which it grows to cover it, repointing the static initializer's
`adrp`/`add`/`mov w1, #len` that build that `SkString`.

- `kScales` {4, 8, 16, 32} → all 4: every intermediate surface stays at 1/4.
- `filterDepth = min(3, …)` → `min(1, …)` in `generateTemporaryImage`: one down and one up pass.
- `BlurFilter::drawBlurRegion`: the two `SkTileMode::kMirror` (`movz w1/w2, #2`) → `kClamp`. With a
  zoom scale < 1 (the shade zooms the content behind it out) the blurred image no longer covers the
  region, and its left / right edges showed a mirrored copy; clamp stretches the edge pixels.
- `SkiaRenderEngine::onActiveDisplaySizeChanged`: Skia's GPU resource cache limit
  `bytesPerPixel × 3.5 × width × height` (`fmov sN, #3.5`) → 10.0 (47 → 135 MiB here). Every blur
  snapshots the content behind it at full size (13.46 MB); the launcher's one-layer blur over its
  own blur regions needs four such scratch surfaces a frame, and the 3.5-screen cache thrashed:
  every frame of the launch / close zoom freed and allocated two images
  (`VulkanAMDMemoryAllocator::allocateImageMemory`, 3–6 ms each on Vulkan, cheap on GLES), 35 SF
  GPU deadline misses in 6 cycles with only ≈2 ms of GPU work. Check with
  `dumpsys SurfaceFlinger | grep "GPU caches"`. 6.0 (81 MiB, full at rest) was still short for a blur
  below the crossfade radius (`getMaxCrossFadeRadius`, the tail of every blur fading out: the home
  screen's at the end of an app close): `drawLayersInternal` then draws the whole frame into a new
  offscreen surface and snapshots it, two more screens, and those frames allocated two images each
  again (≈5 ms, 3–4 dropped frames ≈230–340 ms into a close). Find such frames in an `atrace gfx`
  capture: `tryOffscreenCapture` instead of `tryCapture` under `REThreaded::drawLayers`.
- `sksl/sf_quarter.sksl` (full → 1/4, HDR 4×4 box, shifted half a texel), `sf_half.sksl` (2×2 quad
  average), `sf_gather.sksl` (disc gather over quads; disc radius = SF blur radius × 48 / 102, so the
  shade's 102 is a 48 px disc; capped at 16 texels). Each must not be longer than the stock shader
  in `stock/` (copied from AOSP android17-release), which it replaces in place.

A benchmark (the former debug-only Blur Lab, removed from the app) ran both pipelines with SF's uniforms (Adreno 825, whole screen, same run):
SF radius 102: stock V2 ≈ 0.75 ms, RackDefocus ≈ 1.35–1.47 ms (gather ≈ 0.95 ms; 0.81 ms without
aberration, ≈ 1.35 ms as a loop over the disc); radius 51: ≈ 0.43 vs ≈ 0.64 ms. The remaining gap to
its best gather is the 4×4 block image (80 vs ≈ 140 taps), which SF's fixed pass structure has
no pass or second input for.

Every site is found by content (stock shader text, the kScales floats, the clamp's instruction
pattern inside the function named by the binary's MiniDebugInfo) and must match exactly once, or
nothing is written.

Two compiler outputs are known: Phone (3) and Phone (3a) Lite (MediaTek). They differ at the depth
clamp (nine instructions between the constant and its `fminnm`), the stretch uniforms (another
schedule and stack layout, `STRETCH_VARIANTS`) and the stretch buffer check. Phone (3a) Lite is
checked statically only: the patched code has not run on a device.

## Install

```sh
./build.sh [stock surfaceflinger]   # → ../rackdefocus.zip, valid for that exact SF build
adb push ../rackdefocus.zip /data/local/tmp/
adb shell su -c 'ksud module install /data/local/tmp/rackdefocus.zip'
adb reboot
```

`post-fs-data.sh` mounts every boot, only over the SurfaceFlinger whose SHA-256 it was built from
(after an OTA it logs the mismatch and the boot is stock; rebuild). Before mounting it creates
`/data/adb/nk_rackdefocus/pending`; `service.sh` removes it as soon as boot has completed with the
patched SF, if SF never restarted on the way (its process started within 3 s of init's first start,
`ro.boottime.surfaceflinger`). A boot that finds `pending` still there (the last patched boot never
completed) creates `disable` and stays stock. For the rest of a patched boot `service.sh` checks
SF's pid every 30 s; a restart (a crash: nothing restarts SF on purpose) creates `disable` for the
next boot. Reboots after boot completed never count (0.7 and earlier waited 60 s with SF up, so
any reboot in that minute disabled the module). Turn it off with
`touch /data/adb/nk_rackdefocus/disable`, back on with `rm` (next boot). The log is
`/data/adb/nk_rackdefocus/log`.

Notes:
- A patched boot also sets `debug.renderengine.backend=skiavkthreaded`: RenderEngine on Vulkan
  (Ganesh) instead of GLES. On GLES, around app launches and going home with the launcher's
  one-layer blur, slow frames spent ≈3 ms in `REThreaded::drawLayers` on the CPU and some hit
  10–13 ms GPU stalls (`CG_Re_gpu`), 13 SF GPU deadline misses in 12 launch/close cycles; on
  Vulkan none (p99 GPU 6.5 → 3.9 ms). The patched SkSL compiles for either backend.
- A patched boot also sets `ro.surface_flinger.uclamp.min=512` (AOSP's vendor knob: SF's `main()`
  applies it to every thread, RenderEngine included). WALT kept SF's big cores at 480–633 MHz for
  its per-frame bursts (low average load); there `composite` averaged 5.1 ms, half of them > 5 ms,
  and some frames missed 120 Hz's 8.3 ms. With 512, ≈95% of composites ran at ≥ 1.5 GHz:
  average ≈ 2.8 ms (was ≈ 4.3), composites > 5 ms per 6 launch/close cycles ≈ 270 → ≈ 17. Check
  with `grep uclamp.min /proc/$(pidof surfaceflinger)/sched`.
- `/data` is nosuid, which blocks init's SELinux transition into the surfaceflinger domain
  (`execute_no_trans` denied, SF never starts): the bind mount is remounted `suid`, with toybox
  `/system/bin/mount` (busybox's remount fails at post-fs-data).
- Don't hot-swap SF after boot: `ctl.restart surfaceflinger` restarts zygote, and repeated zygote
  restarts make Zygisk Next stop itself for the boot ("Stop zygisk due to crash"), taking Vector
  and NothingKit's hooks with it.

- The genie (`sksl/sf_genie.sksl`, NothingKit's launch / close window) works in the stretched
  layer's own px, not display px: a screen recording (MediaProjection) mirrors the display as one
  layer tree scaled by WindowManager, so display px from the layer's transform put the mask off and
  the flying window and icon went missing from recordings. `post-fs-data.sh` sets
  `debug.nothingkit.sf_genie=4` for this version (1 was display px, 2 the stretched layer's own px).
  Since 3 a window's rect comes in display px with the stretched layer's display scale s (the
  content factor k = 100 + 100·s) and every layer maps it through its own transform: SurfaceFlinger
  hands children their parent's stretch unmapped, so in 2 a child offset inside the window (Chrome's
  page, a SurfaceView 162 px under the status bar) got the rect 162 px low, and the launch icon
  showed through its rounded corners. Mirror-invariant (the mirror scales a layer's scale and
  translation alike). Icon layers keep the own-px rect (k < 100).
  Since 4 the rect is in the stretched layer's own px again and each layer under it finds its own
  scale and offset from SurfaceFlinger's rounded-corner state (patch 6 reads the drawn layer's
  corner radius and the origin of its rounded-corner crop instead of its display transform): the
  launcher marks the stretched layer with a corner radius of 1 / (64 × its display scale), and
  SurfaceFlinger maps a layer's radius and crop into every descendant's px step by step, which it
  never does for the stretch. In 3 a layer mapped the display-px rect with the window's scale, so
  a child with a scale of its own was cut wrong: Nothing's 0.7× starting snapshot (a child of the
  task shown at 1 / 0.7, on every warm launch) lost its top-left and showed past the window's
  bottom, undeformed. A layer with rounded corners of its own that win over its parent's (its
  crop does not contain the parent's) has no mark and takes the rect unmapped.
  Android 17 hands a child its parent's rounded corners only if the child's bounds overlap one
  of the parent's corner regions (`childOverlapsParentCornerRegion`); the mark's radius is a
  fraction of a px, so a child clear of the window's corners lost it: bilibili's SurfaceViews
  (162 px under the window's top) and their black `Background for …` color layers cut the mask
  131 px low, a black chin under the window and the icon at its top corners. Patch 9 (0.7)
  restores Android 16's inheritance (both inlined copies in `updateSnapshot`).
  `tools/sksl/run.sh sksl/*.sksl` compiles the shaders with the phone's own Skia before a build
  is flashed: one that does not compile aborts SurfaceFlinger at boot.