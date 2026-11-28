# Xposed entry classes are loaded by name from META-INF/xposed/java_init.list.
-keep class * extends io.github.libxposed.api.XposedModule { <init>(); }
-adaptresourcefilecontents META-INF/xposed/java_init.list

# Hook features are referenced from the registry only; keep their names readable in logs.
-keepnames class io.github.kev1nweng.nothingkit.xposed.hooks.** { *; }
