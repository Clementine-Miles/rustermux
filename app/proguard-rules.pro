# Keep class and method names in support diagnostics.
-dontobfuscate

# The current non-launcher APK has no presenter to reference these in-process contracts.
-keep class com.termux.app.TermuxService$LocalBinder { public *; }
-keep interface com.termux.app.TermuxService$SessionObserver { public *; }
-keep interface com.termux.app.TermuxService$Observation { public *; }
-keep class com.termux.app.TermuxService$SessionState { public *; }
-keep class com.termux.app.TermuxService$SessionEvent { public *; }
-keep class com.termux.app.TermuxService$SessionEventKind { public *; }
-keep class com.termux.app.TermuxService$LaunchResult { public *; }
-keep class com.termux.app.TermuxService$LaunchStatus { public *; }
-keep class com.termux.app.TermuxService$BootstrapStatus { public *; }
-keep class com.termux.app.terminal.SessionRegistry$SessionInfo { public *; }
-keep class com.termux.terminal.TerminalViewport { public *; }
-keep class com.termux.terminal.TerminalViewport$* { public *; }
