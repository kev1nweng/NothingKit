# Xposed entry classes are loaded by name from META-INF/xposed/java_init.list.
-keep class * extends io.github.libxposed.api.XposedModule { <init>(); }
-adaptresourcefilecontents META-INF/xposed/java_init.list

# Hook features are referenced from the registry only; keep their names readable in logs.
-keepnames class io.github.kev1nweng.nothingkit.xposed.hooks.** { *; }

# Hooks look classes up in the target process by their real names (e.g.
# Class.forName("androidx.compose.ui.Modifier", false, hostLoader)). The module bundles its own
# Compose / Kotlin for the settings UI, so renaming would rewrite those literals to the module's
# obfuscated names (seen as ClassNotFoundException: lc0 in SystemUI). Shrink and optimize only.
-dontobfuscate
