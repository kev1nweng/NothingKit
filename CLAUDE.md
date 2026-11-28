# NothingKit

Xposed module for Nothing OS (Nothing / CMF phones), built on the **modern libxposed API** (`io.github.libxposed:api`, API 101–102). Targets Vector / LSPosed 2. The legacy `de.robv.android.xposed` API is intentionally not used.

## Build

- `./gradlew :app:assembleDebug` — debug APK. `./gradlew :app:assembleRelease` — R8-minified, debug-signed for now.
- AGP 9.5 with built-in Kotlin (do not add `org.jetbrains.kotlin.android`), Gradle 9.6.1 wrapper, versions in `gradle/libs.versions.toml`.
- compileSdk is 37.2 because libxposed 102 and Compose BOM 2026.11 require it; minSdk 34, targetSdk 36.
- No tests or device in CI; verify hooks on a real device via `adb logcat -s NothingKit`.

## Architecture

- `META-INF/xposed/java_init.list` names the entry class `xposed.NothingKitModule`. If it is renamed or moved, update that file; R8 rewrites it via `-adaptresourcefilecontents`.
- `module.prop`: minApiVersion/targetApiVersion. Don't call API 102-only methods (`HookHandle.getId`, hot reload, `HookBuilder.setId`) unless `minApiVersion` is raised to 102.
- `scope.list` is the recommended scope; every package a hook targets must be listed there and in `shared.Packages`.
- A feature = a `shared.Feature` (metadata, pref key, target packages) + a `xposed.Hook` implementation registered in `HookRegistry`. The entry class filters by `isFirstPackage` and target package, reads the toggle from remote preferences (group `ModulePrefs.GROUP`), and installs each hook inside `runCatching` so one broken hook cannot take down the process.
- `shared/` must stay free of Xposed and UI imports: it is used both in the module app and in hooked processes.
- `libxposed:api` is `compileOnly` (the framework provides it); `libxposed:service` is bundled and only used by the settings UI.

## Conventions

- Kotlin, official code style. Hooks live in `xposed/hooks/<target>/`, one feature per file, named `<Something>Hook`.
- Nothing OS classes are obfuscated or change between releases: resolve them with `findClassOrNull` and degrade gracefully; log with `HookContext.log`/`logError` (tag `NothingKit`).
- Pref keys are a stable contract with users' saved settings — never rename a shipped key.
