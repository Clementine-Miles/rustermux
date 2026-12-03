# Development

## Release build and verification

Use a stable JDK 25, Android SDK Platform 36, Build Tools 35.0.0, and NDK 29.0.14206865. Set `JAVA_HOME` and `ANDROID_HOME`. The Release workflow uses Eclipse Temurin 25 and the same SDK versions as Gradle. [Build configuration](../gradle.properties) · [Dependency and plugin versions](../gradle/libs.versions.toml)

| Layer | Production setting |
| --- | --- |
| Gradle wrapper and host JVM | Gradle 9.2.1 with JDK 25 LTS |
| Android build and dexing | AGP 8.13.2, bundled D8/R8 8.13.19 |
| Java compiler and host tests | JDK 25, including Robolectric 4.18.1 |
| Java source and generated class files | Java 17, class-file major 61 |
| Android app and native target | Compile SDK 36, minimum SDK 34, target SDK 28, ARM64-only native API 34 |

Gradle's pinned distribution checksum is in the wrapper properties. CI also verifies the wrapper JAR. `ndk-build` drives all four native artifacts using the selected NDK Clang toolchain and shared flags. A Gradle task stages the API client PIE under the APK name `libtermux-api-client.so` so the package manager installs it with the native libraries. The client remains an executable with the Android dynamic linker. The other three artifacts are JNI shared libraries. The versioned upstream bootstrap is checksum-verified before embedding.

From the checkout root, run these commands.

```bash
./gradlew clean :app:assembleRelease testReleaseUnitTest lintRelease :termux-shared:assembleReleaseAndroidTest
apk=app/build/outputs/apk/release/app-release-unsigned.apk
python3 tools/verify_apk.py "$apk"
python3 tools/test_api_transport.py   # Linux host, with a C compiler and Python 3
```

The verifier checks package identity, SDK levels, the ABI, the application debug flag, the embedded AArch64 bootstrap, ELF hardening, 16 KiB ELF and ZIP alignment, and the packaged commands and component boundaries. It verifies the signature when the APK is signed. The Linux transport tests run the real client source with a host Activity Manager fixture. The instrumentation APK is a separate artifact signed by the local Android test tooling. Building it does not execute its tests. A later device pass can use `./gradlew :termux-shared:connectedReleaseAndroidTest` with a booted ARM64 Android 14+ device.

When Maven Central rate limits dependency downloads, `-PcentralAlternate=true` selects its `repo1.maven.org` endpoint for project dependencies. Dependency coordinates stay pinned in the same catalog. CI retries only after detecting a Maven Central HTTP 429. [Maven Central endpoints](https://central.sonatype.org/consume/)

### Java 28 migration

Gradle 9.2.1 documents JDK 25 host and toolchain support. AGP 8.13.2 requires JDK 17 or later. Each module compiles Java 17 source and emits Java 17 class files, even when `javac` runs on a newer host. Android library availability comes from the Android SDK and Lint checks the API 34 runtime floor. [Gradle compatibility](https://docs.gradle.org/9.2.1/userguide/compatibility.html) · [AGP release notes](https://developer.android.com/build/releases/agp-8-13-0-release-notes) · [JDK configuration for Android](https://developer.android.com/build/jdks)

Isolated host probes accepted Java 21 and 25 class files in D8 and R8. A separate Java 21 build with `--configuration-cache -PjavaLanguageVersion=21` passed the full host Release suite, including APK verification. Java 17 remains the production source and class target. The baseline Robolectric 4.14.1 tests failed on JDK 25 because its ASM 9.7.1 could not read JDK 25 classes. Robolectric 4.18.1 uses ASM 9.11.1 and passes the JDK 25 suite. [Robolectric's pinned ASM](https://github.com/robolectric/robolectric/blob/robolectric-4.18.1/gradle/libs.versions.toml)

For an optional Java 28 EA probe, keep the production `JAVA_HOME`. Set `JDK28_EA` to an isolated EA install and `AGP_BUILDER` to the resolved AGP `builder-8.13.2.jar` in the Gradle cache. From a temporary directory, run the following.

```bash
printf 'public class Probe {}\n' > Probe.java
"$JDK28_EA/bin/javac" --release 28 Probe.java
"$JAVA_HOME/bin/java" -cp "$AGP_BUILDER" com.android.tools.r8.D8 \
  --min-api 34 --lib "$ANDROID_HOME/platforms/android-36/android.jar" Probe.class
```

Temurin 28 EA build 26 generated class-file major 72, which D8 and R8 8.13.19 rejected. A future upgrade requires a released JDK, Gradle host and toolchain support, compatible dexing and host test tools, and a complete Release run at the proposed source and class target. JNI remains the native boundary. [OpenJDK builds](https://github.com/openjdk/jdk/tags)

The app's minimum SDK and native API are 34, its compile SDK is 36, and its target SDK is 28. The target preserves the existing userland's ability to execute files from the app's writable private prefix. The upstream `apt-android-7` name identifies the userland archive that the build verifies and embeds.

Android 10 introduced the writable-app-directory executable restriction for applications targeting API 29 or later. Rustermux currently distributes through sideloaded APKs because its target is below the Google Play submission requirement. Future Android versions can also tighten sideloading requirements. Raising the target requires a separately validated userland execution architecture. [Android 10 execution change](https://developer.android.com/about/versions/10/behavior-changes-10#execute-permission) · [Google Play target requirements](https://support.google.com/googleplay/android-developer/answer/11926878)

## Signing and installation

For a signed Release APK, give Gradle the path to the private keystore and its credentials through `RUSTERMUX_KEYSTORE`, `RUSTERMUX_KEYSTORE_PASSWORD`, `RUSTERMUX_KEY_ALIAS`, and `RUSTERMUX_KEY_PASSWORD`. Supply them through the build environment or a secret store. With all four set, the output is `app/build/outputs/apk/release/app-release.apk`. Without them the output is an unsigned build artifact, which Android requires you to sign before installation.

Keep the same private signer for subsequent updates. APKs historically installed with the public development signer require users to export their data before moving to a separately signed installation. The manifest's `sharedUserMaxSdkVersion=32` makes fresh supported installs private while preserving the shared UID of a compatible same-signer upgrade. The application ID and prefix stay `com.termux` and `/data/data/com.termux/files/usr`. [Android manifest documentation](https://developer.android.com/guide/topics/manifest/manifest-element#uid)

Storage permissions and the legacy storage declaration support the target-28 shell's public storage links. The app also needs network access for the userland, wake locks and a foreground service for sessions, file install permission for opening APKs, and platform notification and vibration permissions. The Activity Manager bridge checks the Android background-launch allowance when starting activities or services. The API receiver and the terminal service are private. The exported document provider requires Android's document-management permission, and file sharing uses per-URI grants.

For a device smoke test, install a privately signed APK and open a shell. Run `printf 'rustermux OK\n'`, `apt list --installed`, and `termux-battery-status`. Exercise session tabs, resize the window, reload a TOML setting, and verify clipboard and notification commands. For an in-place upgrade check, create a file and change an appearance setting first, then upgrade with the same signing identity and check the file, packages, and settings.

## Configuration

The app creates `~/.config/rustermux/config.toml` when it is missing. The [bundled defaults](../termux-shared/src/main/assets/rustermux/default-config.toml) list schema version 1 and every supported key. This example uses one of the eight bundled palettes.

```toml
version = 1

[fonts]
family = "jetbrains-mono"

[colors]
palette = "gruvbox-light"

[sessions]
show-tab-bar = true

[shortcuts]
toggle-control = "ctrl+alt+shift+space"
```

The `terminal`, `fonts`, and `colors` tables control the terminal. The `interface` table controls app colors and window presentation. Input and extra keys have separate tables, with `sessions` and `shortcuts` for session controls. The `preferences` table holds diagnostics and integration switches. The `icons` table maps Android interface actions to code points in the bundled Hack Nerd Font Mono. Android notifications use compiled drawable resources.

On first use the app imports supported values from the existing properties, custom appearance files, and app preferences, then reads the TOML file on subsequent loads. It leaves the originals in place. Runtime consumers read typed values from an immutable snapshot. Missing keys inherit the bundled defaults, and a tested compiled fallback covers bundle-loading failure. Settings writes preserve unknown keys and comments where practical. An invalid file keeps the last valid snapshot when available. Use a readable TrueType or OpenType file inside the Termux home directory for `fonts.custom-path`.

Run `termux-reload-settings` after editing. Most settings apply in place, and a theme change may recreate the Activity while the service keeps its sessions. A terminal palette change affects terminal colors, while an unrelated setting leaves OSC color changes in running sessions alone. An explicit reload also resets temporary presentation overrides. Working directory and transcript size apply to new sessions. Restart the app process after changing `terminal.am-socket`.

Settings changes are serialized off the UI thread. The UI consumes an immutable result from each operation, including its snapshot, diagnostic, and reload generation. Font gestures preview in memory and commit at the end of the gesture. The writer checks for external edits around the atomic replacement, and reports detected conflicts. An unrelated editor can still write outside the app's advisory lock. The app-private `rustermux_state` store owns operational counters and initialization markers, and Android owns permissions, component enablement, and notification settings.

## Session controls

Tap a tab to switch and swipe horizontally to reach more sessions. Long-press a tab to rename it, move it, or end the process. An exited tab keeps its transcript until you close it. The eight-session cap includes exited tabs. The empty screen allows you to open a new shell. The service owns the live sessions and selection across Activity recreation. Android process death ends those processes.

**Ctrl+Alt+Shift+Space** enters or leaves session-control mode on a hardware keyboard. The session-control button provides a touch entry point. In that mode, use `n` for a new session, Left and Right to switch, Shift+Left and Shift+Right to reorder, `r` to rename, `x` to terminate, `c` to close an exited session, and `b` to toggle tabs. Escape leaves the mode. To show hidden controls by touch, long-press the terminal and choose **More → Show session tabs**. Ordinary terminal keystrokes reach the PTY while session-control mode is off. The configuration accepts different shortcuts and can disable an individual binding.

## Architecture

| Module | Responsibility | Project dependencies |
| --- | --- | --- |
| `app` | Android Activity views, service-owned sessions, staged bootstrap installation, and integrated Android APIs | `terminal-view`, `termux-shared` |
| `terminal-emulator` | Terminal parser, screen buffers, Sixel, and the PTY JNI layer | None |
| `terminal-view` | Canvas rendering, keyboard input, selection, and accessibility | `terminal-emulator` |
| `termux-shared` | Configuration, file and process helpers, and local socket and Activity Manager transport | `terminal-view` |

Layout hierarchies are built in Java. The Android manifests and resource XML carry package components, localized strings, themes, launcher art, notification drawables, and platform shortcuts and declarations. Android manages permission grants and access to protected hardware. The integrated API uses a private receiver and verifies Unix socket peers. [Retained and removed Android commands](android-api.md)

The app and shared library use Android framework activities, dialogs, themes, color handling, and notifications. Night mode uses Android's package-local configuration and the `values-night` theme resources. The only external production runtime library declared directly is `tomlj` in `termux-shared`; its ANTLR parser runtime and Checker Framework annotations appear in the resolved graph. AndroidX Annotation remains compile-only for nullability and resource checks. JUnit, Robolectric, and AndroidX Test remain in the test configurations.

`ExecutionRequest` owns immutable launch arguments, mode, environment overrides, and the requested working directory. `TermuxShellEnvironment` gathers Android identity and defaults. Portable `CommandPreparation` resolves the executable and directory off the UI thread. Request-specific environment values take precedence, and `PWD` reflects the resolved launch directory. An explicit invalid directory fails a userland launch. New sessions opened from an active terminal use its working directory when available. The first session and other interactive launches without a directory use the configured default. Background notification actions default to the Termux home directory.

Failsafe uses `/system/bin/sh` and the Android PATH. It can use the app's files directory when the requested directory is unavailable and skips Termux shebang translation. It can start before Bootstrap and retains Termux metadata for compatibility. Future Android Native Shell and explicitly authorized Root Shell profiles can supply their own environment and authorization policies to the same command preparation and PTY layers.

`SessionRegistry` owns ordered interactive session identities and selection. `TerminalSession` owns each PTY's asynchronous startup, I/O, process identity, and lifecycle. After child exit, it allows up to 500 ms for the PTY reader to drain, renders the output accepted into its queue, and can discard bytes still unread from the PTY. This bounds shutdown when a descendant holds the slave open. The Android service stays alive across ordinary Activity recreation and releases its sessions when it stops. Non-interactive notification actions use a separate process runner with `/dev/null` streams because these actions have no terminal or output consumer.

Low-level launch and filesystem operations preserve exceptions and their causes. The surviving numeric compatibility errors are immutable and scoped to filesystem and local-socket boundaries. The local diagnostic viewer displays bounded plain text and can copy it on request. The app keeps the latest crash record in private storage for up to 14 days. It omits terminal transcripts, configuration files, and process environments from automatic records.

### Rust migration boundaries

| Replacement candidate | Contract to preserve |
| --- | --- |
| TOML parsing, validation, and migration | Decoded snapshots, diagnostics, atomic replacement, and last-known-good recovery. Android supplies paths, assets, and legacy preferences. |
| Terminal parser, Unicode, and screen buffers | Byte input, terminal state updates, and bounded storage. Android Canvas rendering, input methods, and accessibility remain in the View. |
| Launch preparation and PTY process handling | Immutable executable, argv, cwd, and environment. The native layer reports startup errno and child identity. Java retains session order, selection, and lifetime policy. |
| Local sockets and API CLI | Unix peer credentials, request framing, timeouts, and wire-level output and exit status. Android dispatch, permissions, and notifications remain on the platform side. |
| Bootstrap validation and filesystem operations | The pinned archive, explicit installation roots, staged publication, and guarded deletion. Android owns app storage discovery and progress presentation. |

Use the NDK's `aarch64-linux-android` toolchain for future native work. Java calls JNI with UTF-8 buffers and primitive fields. Path and argument buffers are borrowed for the call only. On successful launch the caller adopts the master PTY descriptor once. The session controls startup cancellation, signaling, draining, and final close. The process waiter keeps the child identity valid until the synchronized reap. For local IPC, the listener closes its descriptor after shutdown wakes `accept`. Each accepted descriptor is closed by its connection handler. The Activity Manager socket accepts one UTF-8 request of at most 1 MiB and replies once using the existing status, stdout, and stderr framing.

Keep future native handles opaque and their ownership explicit. JNI calls run on Java-attached threads. A future native callback thread must attach before calling Java and release its references and attachment when it finishes. Return structured errors or surface a pending Java exception at JNI. Rust panics must be contained before returning through JNI or a C ABI. Keep Android objects on the Java side of the boundary.

## Upstream sources

| Source | Pinned revision |
| --- | --- |
| [Termux app](https://github.com/termux/termux-app) | `8629e632fcb95da272221be327db653fb24befe9` |
| [Termux:Styling](https://github.com/termux/termux-styling) appearance assets | `79338cb19f4b86cae4d2e81e6de60ba7f613bb9b` |
| [Nerd Fonts v3.5.1](https://github.com/ryanoasis/nerd-fonts) Hack Nerd Font Mono | `b894ea7803af6aade63d60a4381e006098ec9c4d` |
| [Termux:API](https://github.com/termux/termux-api) Android implementation and resources | `fc26ce17e3badf85d4df191af364fcf7798047f1` |
| [Termux API Package v0.60.0](https://github.com/termux/termux-api-package) shell and native client | `9e7f1531e1aa4a9c1e261a2dbde4de93653c366e` |
| [Termux AM Library v2.0.0](https://github.com/termux/termux-am-library) Activity Manager commands | `d979ee308d52c59c6265ed9d9e254c97702ee4fb` |

See the [root license](../LICENSE.md) and the bundled Java, Android API, shell, font, and palette notices.
