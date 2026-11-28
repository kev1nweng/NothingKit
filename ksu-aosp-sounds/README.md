# AOSP Sounds for Nothing OS (KernelSU module)

Adds AOSP's current ringtones (12), notification sounds (11) and alarms (9), the 48 kHz
Material set from `frameworks/base/data/sounds` (Apache 2.0), to `/product/media/audio`.
Nothing's own sounds and defaults are untouched. In Nothing's sound picker they show up
under "Machines" (built-in sounds that are not on Nothing's own list).

It also adds AOSP's UI sounds (lock, unlock, charging, low battery, dock, camera shutter…) to
`/product/media/audio/ui_aosp/` under the same file names as Nothing's `ui/`. NothingKit's
"使用 AOSP 音效" switch points the system sound paths there; for the lock and screenshot sounds,
which SystemUI loads itself, turn off "Umount modules" for `com.android.systemui` too.

## Requirements

- A KernelSU metamodule to mount module files (KernelSU 3.x mounts nothing by itself),
  e.g. [Hybrid Mount](https://github.com/Hybrid-Mount/meta-hybrid_mount).
- The media provider must see the mount: in KernelSU, turn off "Umount modules" for
  `com.google.android.providers.media.module`. Otherwise it sees an empty
  `/product/media/audio`, and a rescan drops every built-in sound (Nothing's too) from the index.

`service.sh` rescans the internal media volume after the first unlock on every boot.

## Build

```sh
cd ksu-aosp-sounds && zip -qr ../aosp-sounds.zip . -x '.*' README.md
```
