# NothingKit

**English** | [简体中文](README.zh.md)

UI/UX improvements for Nothing OS 5.x, as an Xposed module built on the modern
[libxposed](https://github.com/libxposed/api) API (101 / 102). It runs on
[Vector](https://github.com/JingMatrix/Vector) (formerly LSPosed's JingMatrix fork) or LSPosed 2.

> Built and tested on Nothing Phone (3) with Nothing OS 5.0 (Android 17). Other Nothing / CMF
> phones and builds may only partly work.

- [Screenshots](#screenshots)
- [Features](#features)
- [Requirements](#requirements)
- [Install](#install)
- [Companion KernelSU modules](#companion-kernelsu-modules)
- [Build](#build)
- [Development](#development)

## Screenshots

<p align="center">
  <img src="docs/screenshots/06-lockscreen.jpg" height="400" alt="lockscreen">
  <img src="docs/screenshots/04-home-lucent.jpg" height="400" alt="home-lucent">
  <img src="docs/screenshots/03-qqs-brightness.jpg" height="400" alt="qqs-brightness">
  <img src="docs/screenshots/05-aosp-quick-settings.jpg" height="400" alt="aosp-quick-settings">
</p>
<p align="center">
  <img src="docs/screenshots/07-bouncer.jpg" height="400" alt="bouncer">
  <img src="docs/screenshots/08-app-drawer.jpg" height="400" alt="app-drawer">
  <img src="docs/screenshots/09-recents.jpg" height="400" alt="recents">
  <img src="docs/screenshots/10-volume-dialog.jpg" height="400" alt="volume-dialog">
</p>
<p align="center">
  <img src="docs/screenshots/01-settings.jpg" height="400" alt="settings">
  <img src="docs/screenshots/02-category.jpg" height="400" alt="category">
  <img src="docs/screenshots/12-aosp-sounds.jpg" height="400" alt="aosp-sounds">
  <img src="docs/screenshots/11-sarasa-font.jpg" height="400" alt="sarasa-font">
</p>
<p align="center">
  <img src="docs/screenshots/13-thumb-reach.jpg" height="400" alt="thumb-reach">
  <img src="docs/screenshots/14-pinyin-search.jpg" height="400" alt="pinyin-search">
  <img src="docs/screenshots/15-hide-keyboard.jpg" height="400" alt="hide-keyboard">
  <img src="docs/screenshots/16-dual-wallpaper.jpg" height="400" alt="dual-wallpaper">
</p>
<p align="center">
  <img src="docs/screenshots/17-landscape-qs.jpg" height="400" alt="landscape-qs">
</p>

## Features

Every feature has its own switch, and every category has a master switch. Changes apply after
the affected process restarts; the settings page has a "Restart scope" action in the top right
(restarts System UI, the launcher and Settings; system framework features need a reboot). The **Scope** column lists what must be checked in Vector besides System UI.

### Lock screen

| Feature | What it does | Scope / needs |
| --- | --- | --- |
| Lock screen media player spacing | Spaces the media player from widgets and notifications on the widget grid's row spacing | |
| Even lock screen shortcut margins | Flashlight and camera buttons sit as far from the bottom as from the sides, and disappear with the rest of the lock screen on unlock | |
| Hide the handle on the lock screen | Hides the gesture handle (the gesture still works) and centers the hint text below the fingerprint sensor | Nothing Launcher |
| Better wake / sleep animations | Lock screen elements rise and fade in on wake (500ms easeOutExpo) and fade out on sleep instead of vanishing. Tuned for AOD off, outside the AOD schedule and always-on | |
| AOD widget crossfade | Widgets crossfade between their normal and AOD styles instead of switching instantly | |
| Unlock zoom animation | The app or home screen zooms from 80% to full screen on a spring on unlock, replacing the slide-up; also when the fingerprint unlocks straight from a dark screen | |
| No black flash on unlock | Keeps the wallpaper behind the lock screen while the home screen is being relaunched (after a theme or system component update) | System framework, reboot |

### Bouncer

| Feature | What it does |
| --- | --- |
| Larger bouncer prompt | "Enter PIN" and similar prompts go from 14sp to 20sp |
| Better PIN pad | Round key backgrounds, even spacing, a narrower pad |
| PIN dots under the prompt | Entered PIN dots sit right below the prompt instead of against the keypad |
| Emergency call aligned with fingerprint | The emergency call button moves down to the fingerprint sensor's height |
| Bouncer follows your finger | Swiping up moves the PIN screen 1:1 with your finger, then settles on a spring carrying your finger's speed |

### Notifications & Quick Settings

| Feature | What it does | Needs |
| --- | --- | --- |
| Frosted notification shade | Turns on AOSP's translucent shade and Quick Settings over the window blur | Restart System UI |
| Blurred notification cards | Heads-up banners and lock screen notifications become translucent over a blur | Frosted shade |
| Heads-up fly-in | Banners fly in from above and land on a spring, and fly back up (easeInExpo), without the clip reveal | |
| Smooth notification → pop-up window | Dragging a notification into a pop-up window resizes it along one path and finishes (or returns) on a spring at your drag's speed, instead of shrinking, overshooting and shrinking again; translucent cards turn opaque on the way | |
| AOSP Quick Settings *(experimental)* | Replaces Nothing's tile layout with Android 17's stock panel: paged grid, large / small tiles and order editable in the AOSP editor | |
| Brightness slider in the collapsed shade | Shows the brightness slider under the first row of tiles; it moves into full QS as you expand | AOSP Quick Settings |
| Quick Settings expand / collapse motion | QQS ↔ QS settles on a smooth spring, carrying your finger's speed after a swipe | |

The system turns window blur off when the phone is hot or in battery saver; the blur features
then fall back to opaque colors.

### Home screen & recents

All of these need Nothing Launcher in the scope.

| Feature | What it does | Needs |
| --- | --- | --- |
| Fluid app windows (iOS 26) | Opening and closing apps move the window on interruptible springs with iOS 26's timings: a swipe home carries your finger's speed, and tapping the app again mid-flight turns it around without stopping | The genie needs [`ksu-rackdefocus`](ksu-rackdefocus/) |
| Smoother app animations | App open, swipe home, recents (including cards closing a gap) and the app drawer run easeOutExpo at your release speed, or the fluid windows' springs when those are on; under a swipe up from an app the home screen stays visible, and the small-window tip flies in and out | |
| Blur for app transitions and recents | Opening and closing apps and entering recents blur the wallpaper and icons (AOSP depth blur) | |
| Lighter launcher main thread | Skips work the launcher redoes on its main thread at each gesture and on every frame the home screen fades | |
| Frosted app drawer | A translucent app drawer over a blurred wallpaper, with translucent cards and search results | |
| App drawer back gesture | No predictive-back shrink, a lighter pull-back when swiping home, and a quick easeOutExpo close | |
| One-handed reach | Swipe up from the right edge of the home screen to pull the icons toward the bottom-right corner; slide onto one and lift to open it | |
| Drag pop-up window to full screen | Keep dragging a mini pop-up window by its bottom handle or corner until it is as large as the screen and it opens full screen on release; stock stops at the medium size and needs a second drag | System framework, reboot |

With fluid windows, app animations and transition blur all on, the launcher's transitions are run
as one: the icon is drawn on its own layer, the home screen dims behind an app as on iOS, and the
recents cards rise when you open recents from the recents key or the home screen.

### Navigation

| Feature | What it does | Scope / needs |
| --- | --- | --- |
| AOSP-width gesture handle | Restores the handle from Nothing's 48dp to stock Android's 108dp | Nothing Launcher |
| Gesture handle follows your finger | The handle follows navigation gestures with the home screen's own resistance and springs back on release | Nothing Launcher |
| AOSP-style back gesture | Adds stock Android's stretchy, theme-colored background to the back gesture, keeping Nothing's dot-matrix arrow, in Pixel's proportions | |
| Hide-keyboard button under the keyboard | Replaces the Essential Voice button under the keyboard with AOSP's hide-keyboard button, both buttons colored by the system's dark mode | Your keyboard app (force-stop it to apply) |

### Theme & wallpaper

| Feature | What it does | Scope / needs |
| --- | --- | --- |
| Light / dark wallpapers | Pick a picture for light mode and one for dark mode on the module's Wallpaper page. SystemUI's wallpaper renderer keeps both decoded on the GPU and redraws when the theme changes, without setting the wallpaper through the system (dynamic colors keep following the system wallpaper). A mode with no picture shows the system wallpaper; Lucent's frosted cards follow the picture shown | Nothing Launcher |
| Lucent: live blur | In the Lucent theme, lock screen and home screen widgets, folders and the search box blur what is behind them live, instead of Nothing's pre-blurred (and sometimes misaligned) wallpaper image | Nothing Launcher |
| Lucent: frosted icons | With the Nothing icon theme, home screen icons sit on the same frosted, translucent plates as folders and widgets instead of opaque circles; icons in folders and the app drawer turn translucent too | Nothing icon theme; live blur needs Lucent: live blur |
| Full-size themed icon glyphs | With the Nothing icon theme, the symbol inside each icon is as large as in the app's normal icon, instead of Nothing's one smaller size | Nothing icon theme |
| Glass rim | A sharpened edge in the style of iOS 27 glass (dark outer hairline, light inner hairline lit at the corners) on blurred cards: notification cards and panel, QS tiles and brightness slider, volume panels, app drawer cards and Essential Search panels, Lucent widgets / folders / search box | The element's own blur feature |

### Display

| Feature | What it does | Scope / needs |
| --- | --- | --- |
| Faster refresh rate drop | Drops the screen from 120Hz back to 60Hz sooner once nothing moves: stock waits 1050ms after the last frame, the module's Display page sets 100–1000ms (default 300, applies at once). Games that keep 120Hz are left alone. 60Hz is this panel's lowest real refresh rate | System framework, reboot |

### Sound & haptics

| Feature | What it does | Scope / needs |
| --- | --- | --- |
| Blurred volume dialog | Translucent volume panels over a blur | |
| Volume dialog motion | Slides in on a smooth spring and out with easeInExpo | |
| "Use AOSP sounds" switch | A switch in Settings → Sound & vibration → System sounds & vibration that swaps the lock, charging, low battery, dock and screenshot sounds for stock Android's, with a choice of which | Settings, [`ksu-aosp-sounds`](ksu-aosp-sounds/), "Umount modules" off for System UI |
| No lost haptics on fast taps | Removes Nothing's 65ms throttle on key haptics, so fast typing vibrates on every key | System framework, reboot |

### Font

| Feature | What it does | Scope / needs |
| --- | --- | --- |
| Custom system fonts | Adds two options to Settings → Display → Default font: Sarasa Gothic (Sarasa Gothic SC) and Vellum (Geist Serif + Noto Serif SC) | Settings, [`ksu-sarasa-font`](ksu-sarasa-font/), reboot |

### Debug

Off by default.

| Feature | What it does |
| --- | --- |
| Injection probe | Logs a line when System UI starts, to confirm the module is injected |
| Allow capturing the bouncer | Clears the bouncer's screenshot protection to help debug layouts; turn it off afterwards |
| SurfaceFlinger frame overlay | A floating graph of SurfaceFlinger's recent frame rate and frame times (system framework, reboot) |

## Requirements

- A Nothing phone on Nothing OS 5.x (see the note at the top)
- Root with Zygisk: KernelSU (needed for the companion modules) or Magisk
- Vector or LSPosed 2 with libxposed API 101 or newer. Old LSPosed builds that only support the
  legacy `de.robv` API are **not** compatible.

## Install

1. Install the APK from [Releases](https://github.com/kev1nweng/NothingKit/releases).
2. Enable it in Vector and check the recommended scope: System UI, Nothing Launcher, Settings and
   System framework.
3. Reboot, then turn features on in the NothingKit app.

## Companion KernelSU modules

Optional; each one goes with a feature. KernelSU 3.x needs a metamodule (for example
[Hybrid Mount](https://github.com/Hybrid-Mount/meta-hybrid_mount)) to mount module files.

| Module | For | Notes |
| --- | --- | --- |
| [`ksu-aosp-sounds`](ksu-aosp-sounds/) | "Use AOSP sounds" | Also adds AOSP ringtones, notification sounds and alarms |
| [`ksu-sarasa-font`](ksu-sarasa-font/) | Custom system fonts | Reboot after choosing a font |
| [`ksu-rackdefocus`](ksu-rackdefocus/) | All blur, fluid app windows' genie | Replaces SurfaceFlinger's window blur with a lens-defocus blur and adds the shader that draws the app window's genie, by patching the phone's own SurfaceFlinger. A prebuilt zip only matches the firmware it was built for; build your own with `build.sh` |

## Build

Needs JDK 17+ and the Android SDK (compileSdk 37.2; Gradle downloads it if missing).

```bash
./gradlew :app:assembleDebug
```

The APK lands in `app/build/outputs/apk/debug/`. Release builds read their signing key from
`release.storeFile` / `release.storePassword` / `release.keyAlias` in `local.properties`, and
fall back to the debug key.

## Development

Logs are in the Vector manager, or:

```bash
adb logcat -s NothingKit
```

Restart System UI after installing a new build:

```bash
adb shell su -c 'killall com.android.systemui'
```

Debug builds can flip a feature from adb, even while the phone is locked:

```bash
adb shell am broadcast -n io.github.kev1nweng.nothingkit/.debug.DebugPrefsReceiver -a io.github.kev1nweng.nothingkit.SET_FEATURE --es key bouncer_message_size --ez enabled true
```

### Project layout

```
app/src/main/
├── resources/META-INF/xposed/   # module metadata: entry class, API version, recommended scope
└── kotlin/io/github/kev1nweng/nothingkit/
    ├── shared/                  # feature definitions and pref keys, used by both UI and hooks
    ├── xposed/                  # code injected into target processes
    │   ├── NothingKitModule.kt  # entry: dispatch by package, read switches, install hooks
    │   ├── Hook.kt              # Hook interface and HookContext helpers
    │   ├── HookRegistry.kt      # every hook, registered
    │   ├── dex/                 # DexKit queries for Nothing's obfuscated code
    │   └── hooks/<target>/      # hooks, one directory per target app
    └── ui/                      # the module's own settings app (Compose)
```

The settings app writes switches to framework-managed remote preferences through the libxposed
service; hooks read the same group in the target process.

### Adding a feature

1. Add a `Feature` to `shared/Features.kt` (never rename a key once shipped) and list it in
   `Features.all`. Titles and summaries go in both `res/values` and `res/values-zh`.
2. Implement a `Hook` under `xposed/hooks/<target>/`. Obfuscated targets get a query in
   `xposed/dex/DexQueries`.
3. Register it in `HookRegistry.hooks`.
4. For a new target app, add its package to `META-INF/xposed/scope.list` and `Packages`.

## License

NothingKit is licensed under the [GNU General Public License v3.0](LICENSE).
