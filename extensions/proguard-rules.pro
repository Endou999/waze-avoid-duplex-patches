-dontwarn android.**
-dontwarn androidx.**

# Keep all entry points and config stubs called from injected smali / reflection.
-keep class io.github.endou999.waze.extension.duplex.** { *; }

# Prevent renaming collisions when multiple extensions are merged into Waze.
-dontobfuscate
