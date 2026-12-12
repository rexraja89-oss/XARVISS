# Room entities and DAOs are handled by Room's own consumer rules.

# Shizuku starts the Call Keeper's shell helper by its class name in another process (calls/ShellAudioService).
-keep class com.xarvis.ai.calls.ShellAudioService { *; }
-keep class rikka.shizuku.** { *; }
