# Development

## Release build and verification

Use a stable JDK 25, Android SDK Platform 36, Build Tools 36.0.0, and NDK 29.0.14206865. Set `JAVA_HOME` and `ANDROID_HOME`. Install Rust through rustup and run Cargo from the repository root to select the pinned stable toolchain and Android target. The Release workflow uses Eclipse Temurin 25 and the same SDK versions as Gradle. [Build configuration](../gradle.properties) · [Dependency and plugin versions](../gradle/libs.versions.toml) · [Rust toolchain](../rust-toolchain.toml)

| Layer | Production setting |
| --- | --- |
| Gradle wrapper and host JVM | Gradle 9.9.3 with JDK 25 LTS |
| Android build and dexing | AGP 9.5.3 with its bundled D8/R8 |
| Java compiler and host tests | JDK 25, including Robolectric 4.18.1 |
| Java source and generated class files | Java 17, class-file major 61 |
| Rust compiler and target | Rust 1.100.1, `aarch64-linux-android` |
| Android app and native target | Compile SDK 36, minimum SDK 34, target SDK 28, ARM64-only native API 34 |

Gradle's pinned distribution checksum is in the wrapper properties. CI also verifies the wrapper JAR. Gradle drives `ndk-build` for the process library, Bootstrap and API executable, and Cargo for `librustermux.so`. The Rust task uses NDK Clang, the shared linker flags, a locked Cargo resolution, and the AGP generated JNI sources interface. The JVM tests load a separately built host copy of the Rust bridge. A Gradle task stages the API client PIE under the APK name `libtermux-api-client.so` so the package manager installs it with the native libraries. The client remains an executable with the Android dynamic linker. The versioned upstream bootstrap is checksum-verified before embedding. [Rust build task](../gradle/rust.gradle)

From the checkout root, run these commands.

```bash
cargo fmt --all --check
cargo clippy --workspace --locked --all-targets -- -D warnings
cargo test --workspace --locked
./gradlew --configuration-cache clean :app:stageReleaseApk \
  :app:testReleaseUnitTest :termux-shared:testReleaseUnitTest \
  :terminal-emulator:testReleaseUnitTest :process-core:testReleaseUnitTest \
  lintRelease :termux-shared:assembleReleaseAndroidTest
apk=app/build/verified/rustermux-arm64-release.apk
python3 tools/verify_apk.py "$apk"
RUSTERMUX_HOST_LIBRARY="$PWD/build/generated/rust-host/librustermux.so" \
  python3 tools/test_api_transport.py   # Linux host with a C compiler, JDK and Python 3
```

The verifier checks package identity, SDK levels, the ABI, the exact JNI exports, the application debug flag, the embedded AArch64 bootstrap, ELF hardening, 16 KiB ELF and ZIP alignment, and the packaged commands and component boundaries. It verifies the signature when the APK is signed. The Linux transport tests run the real API client source with a host Activity Manager fixture and exercise the PTY JNI and Rust IPC JNI implementations against Linux kernel primitives. The instrumentation APK is a separate artifact signed by the local Android test tooling. Building it does not execute its tests. A later device pass can use `./gradlew :termux-shared:connectedReleaseAndroidTest` with a booted ARM64 Android 14+ device.

When Maven Central rate limits dependency downloads, `-PcentralAlternate=true` selects its `repo1.maven.org` endpoint for project dependencies. Dependency coordinates stay pinned in the same catalog. CI retries only after detecting a Maven Central HTTP 429. [Maven Central endpoints](https://central.sonatype.org/consume/)

### Java 28 migration

The Android modules use JDK 25 for compilation and emit Java 17 class files. Java 28 remains a future migration candidate once a released JDK and the Android and host test pipeline pass the full Release checks. [Gradle compatibility](https://docs.gradle.org/current/userguide/compatibility.html) · [AGP 9.5 release notes](https://developer.android.com/build/releases/agp-9-5-0-release-notes)

The app's minimum SDK and native API are 34, its compile SDK is 36, and its target SDK is 28. Gradle treats the minimum SDK, target SDK, native API and ARM64 ABI as production invariants. The APK verifier checks them independently of Gradle property overrides. Toolchain revisions remain explicit configuration. The Release runtime graph has no external Maven runtime libraries. Check it with `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`. Gradle retains build tool and test dependency verification entries where applicable. Cargo uses the checked-in lockfile for exact crate versions and checksums. The Gradle distribution and the upstream Bootstrap have separate checksum pins. Bootstrap integrity is checked on every build that consumes the archive. The target preserves the existing userland's ability to execute files from the app's writable private prefix. The upstream `apt-android-7` name identifies the userland archive that the build verifies and embeds.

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

On first use the app imports supported values from the existing properties, custom appearance files, and app preferences. It leaves the originals in place. The Rust schema uses serde for typed values and toml_edit for TOML documents and source-preserving edits. Missing keys inherit the compiled Rust defaults. The editable asset is verified against those defaults when a new file is created. Settings writes preserve unknown keys and comments outside the edited setting. An invalid file keeps the last valid snapshot when available. Use a readable TrueType or OpenType file inside the Termux home directory for `fonts.custom-path`.

The initial native adapter accepts one bounded, versioned frame per JNI call. It copies standard UTF-8 bytes and returns typed immutable values and operation diagnostics. It retains no JVM references across the call. The configuration core reads at most 128 KiB, opens the configuration below a trusted app-private directory using descriptor-relative no-follow operations, and checks a conditional edit against the persisted value. A POSIX record lock coordinates writers. Replacement syncs the temporary file before a same-directory rename and attempts to sync the directory afterwards. An unrelated external writer can still race publication after the final check. The private checkpoint is only refreshed from a snapshot that still matches the persisted source. [v1 schema parity](configuration-schema.md)

Run `termux-reload-settings` after editing. Most settings apply in place, and a theme change may recreate the Activity while the service keeps its sessions. A terminal palette change affects terminal colors, while an unrelated setting leaves OSC color changes in running sessions alone. An explicit reload also resets temporary presentation overrides. Working directory and transcript size apply to new sessions. Restart the app process after changing `terminal.am-socket`.

Terminal output can request a clipboard write using OSC 52. `terminal.osc52-clipboard` defaults to `"disabled"`. Choose `"confirm"` in the settings or TOML file to allow one request at a time from the focused, selected and running session. Each write requires a fresh confirmation within 15 seconds. A session change, focus loss or Activity pause discards the request. The parser accepts the default or explicit clipboard selector, with up to 100 KiB of Base64 and 75 KiB of decoded UTF-8. Clipboard-read requests receive no reply. User selection, paste and the explicit `termux-clipboard-*` commands keep their existing paths.

Asynchronous settings changes serialize I/O. An operation completion describes that operation's persistence or reload attempt, including its immutable snapshot, diagnostic, and generation. A delayed operation can complete after a newer sequence is published. Views read the latest `state()` or check `isCurrent(update)` before applying operation-specific results. Observers read the latest state and receive isolated notifications on successful, current asynchronous publications. Initial loading publishes process-wide settings before integrations start. The default asset is read when it is needed to create a config, and the startup copy of a valid file to last-known-good storage is deferred to the configuration worker. Custom font loading resolves and validates the real path under the home directory again before creating the typeface. Working directories have their own path policy. Font gestures preview in memory and commit at the end of the gesture. The writer checks for external edits around the atomic replacement, and reports detected conflicts. An unrelated editor can still write outside the app's advisory lock. The app-private `rustermux_state` store owns operational counters and initialization markers, and Android owns permissions, component enablement, and notification settings.

## Session controls

Tap a tab to switch and swipe horizontally to reach more sessions. Long-press a tab to rename it, move it, or end the process. An exited tab keeps its transcript until you close it. The eight-tab cap includes exited tabs. A separate eight-owner cap counts starting and running processes and any cleanup still pending after a tab is dismissed. The empty screen allows you to open a new shell. The service owns live sessions and selection across Activity recreation. Process death loses the app’s session handles and transcripts and closes its PTYs.

**Ctrl+Alt+Shift+Space** enters or leaves session-control mode on a hardware keyboard. The session-control button provides a touch entry point. In that mode, use `n` for a new session, Left and Right to switch, Shift+Left and Shift+Right to reorder, `r` to rename, `x` to terminate, `c` to close an exited session, and `b` to toggle tabs. Escape leaves the mode. To show hidden controls by touch, long-press the terminal and choose **More → Show session tabs**. Ordinary terminal keystrokes reach the PTY while session-control mode is off. The configuration accepts different shortcuts and can disable an individual binding.

## Architecture

| Module | Responsibility | Project dependencies |
| --- | --- | --- |
| `app` | Android Activity views, service-owned sessions, staged bootstrap installation, and integrated Android APIs | `terminal-view`, `termux-shared` |
| `terminal-emulator` | Terminal parser, screen buffers, Sixel, and the terminal-side PTY adapter | `process-core` |
| `process-core` | Launch inputs, process and PTY ownership, encoding, and native process JNI | None |
| `terminal-view` | Canvas rendering, keyboard input, selection, and accessibility | `terminal-emulator` |
| `termux-shared` | Configuration, Userland policy, filesystem helpers and local IPC | `process-core` |

Layout hierarchies are built in Java. The Android manifests and resource XML carry package components, localized strings, themes, launcher art, notification drawables, and platform shortcuts and declarations. Android manages permission grants and access to protected hardware. The integrated API uses a private receiver and verifies Unix socket peers. [Retained and removed Android commands](android-api.md)

The app and shared library use Android framework activities, dialogs, themes, color handling, and notifications. Night mode uses Android's package-local configuration and the `values-night` theme resources. AndroidX Annotation remains compile-only for nullability and resource checks. JUnit, Robolectric, and AndroidX Test remain in the test configurations. The production Rust workspace separates configuration policy and persistence in `config-core` from JNI marshalling in `android-bridge`.

### Launch and subprocess ownership

`ExecutionRequest` specifies interaction (PTY or background process), environment (Userland or Android), privilege, executable, argv, environment overrides and working directory. The Android adapter supplies profile values and the portable preparation code produces one executable, distinct PTY `argv[0]`, argument vector, environment and working directory. The background runner uses the same native `execve` startup path with `/dev/null` and keeps no PTY. Four application-scoped workers admit commands directly without a queue or a command runtime deadline. Saturation rejects the command. Stopping the foreground service detaches its callback while the worker retains admission and reaps the direct child. This avoids the implicit shell fallback in platform process launchers. A default Userland login shell gets a login name. Userland translates eligible legacy `/bin` and `/usr/bin` shebangs and preserves their optional argument as one element. Other launches leave interpreter handling to the kernel. Programs that require shell interpretation must request a shell explicitly.

The session menu offers **Android Native Shell**, which runs `/system/bin/sh` as the app UID and SELinux context. It uses an absolute Android system-partition and APEX PATH, the platform's exported directory and runtime classpath variables, an app-private home and an app cache temporary directory. App loader overrides, startup variables, Termux metadata and the Termux prefix stay outside this environment. If the preferred home or temporary path is unavailable, the Native Shell uses accessible app-private directories where possible. It omits unavailable environment paths and can use a system working directory. [Android 14 environment exports](https://github.com/aosp-mirror/platform_system_core/blob/android-14.0.0_r1/rootdir/init.environ.rc.in)

**Authorized Root Shell** requires a one-use confirmation in the resumed Activity. Pausing the Activity discards the confirmation. The app looks for an executable provider at `/system/bin/su` or `/system/xbin/su` and invokes it interactively with a system PATH, terminal type and system working directory. The provider owns its authorization and chosen shell. The label **Root requested** covers provider startup and a running provider whose authorization and effective privilege are unknown. Provider startup errors and process exit status remain visible. The generic contract cannot reliably classify a provider-specific denial or certify effective UID 0. External intents, notification actions, a saved request or an automatic startup cannot invoke this path.

Userland requests that wait for Bootstrap retain their FIFO order. Native Shell may pass requests blocked on Bootstrap. Recreation restores pending ordinary shell profiles and does not restore a privilege confirmation. Closing the pending queue cancels its requests. A failed Bootstrap drops its waiting Userland requests, leaves independent launches available and allows a new Userland request to retry. The application-level installer owns one in-flight installation. It rejects prefix symlinks, duplicate normalized archive paths, oversized archives, and entry size or CRC mismatches before publishing the staging directory.

The PTY startup worker adopts the native master and continues as the only waiter. Process state tracks starting, running, termination requested, exited, and startup failure. PTY state and child reap state are independent. Startup notification, descriptor closure, wait completion, and resource release each have their own event. Native startup uses a ten-second error-pipe deadline and sets up the session and controlling terminal. It transfers the master only on PTY success. Any successful fork transfers its direct-child PID, including when exec or the startup pipe fails. The Java owner reports startup failure and retains its admission slot until reaping. Closing the transport during startup cancels PTY adoption. The process owner drops callbacks when the service relinquishes a tab or when its dispatch queue rejects further events. The Activity can stop observing a session while the service keeps its tab and process. The startup worker closes or adopts the descriptor on all recoverable paths. I/O workers borrow its file descriptor. Shutdown wakes the queues, stops nonblocking I/O, and closes the PTY only after the workers release their borrow. The waiter observes exit with `waitid(WNOWAIT)` and reaps under the same lock used for signaling an owned PID. Cancellation, session removal, signaling, PTY closure and reaping are separate events. Service shutdown closes PTYs and keeps tracking a child until it exits. The app can signal the immediate child if Android permits it. A closed PTY with a direct child still awaiting reap is shown as disconnected, and its tab can be dismissed. Its cleanup slot stays occupied until Process Core releases its resources. PTY hangup can leave provider proxies or descendants alive.

The terminal reader has up to 500 ms after the immediate child exits to drain output. The renderer still receives data accepted into the 64 KiB queue. The cutoff can discard later output and bytes unread in the kernel. Input batches are accepted atomically into a 1 MiB queue, with visible feedback when full. Terminal geometry and scrollback share fixed cell partitions. Each of the eight managed tabs has up to 128 Ki weighted cells for its main buffer and 64 Ki for its alternate buffer, including a per-row metadata allowance. Reflow can temporarily hold one old buffer. Retained Sixel images use up to 8 MiB per buffer and a process-wide cap of 48 MiB and 1,024 images. A separate 24 MiB budget covers in-progress decoding and resize copies. Allocations exceeding the quota are refused while existing visible cells are retained.

### Local IPC

The Rust Activity Manager listener admits up to four active requests with an eight-connection kernel backlog and no application queue. It authenticates with `SO_PEERCRED`. App-UID and UID-0 clients can use the same Activity Manager commands, which run under the Android app identity. The listener opens the app's files directory and walks app-owned directories without following child symlinks. Linux binds through the opened parent at `/proc/self/fd` because there is no descriptor-relative bind call. It only reclaims a socket after refusal plus type, owner, device and inode checks. Inode checks narrow the race with an independent process changing the same directory. Shutdown stops admission, lets admitted work keep its socket deadline and unlinks only this listener's verified entry.

The bridge accepts one strict UTF-8 request of at most 1 MiB, ending at the first NUL or EOF. It ignores bytes after the terminator and replies with a decimal status, stdout and stderr separated by two NUL bytes. Either output stream exceeding 256 KiB produces a failure response. One application-scoped Tokio runtime owns listener and connection tasks. The ten-second deadline applies to the entire connection even when fragments keep arriving. A dispatch already blocked in an Android framework operation keeps the same admission permit until it returns. The connection closes at the deadline and a late result is discarded. Listener restart uses the same runtime and admission pool.

Rust passes the checked request bytes, peer UID and request ID to Java for argument parsing and Android execution. The Java adapter returns bounded stdout and stderr plus a signed binary exit status. Rust normalizes the wire status and owns the socket for its entire lifetime. JNI callback threads attach to the JVM for the operation and use scoped local references. The bridge contains native panics and converts Java exceptions to generic request failures. The integrated Android API and SAF commands still use their separate framework-managed response connections.

Android API responses use four direct-admission workers and verify the app UID on their Unix peers. Duplicate output endpoints are suppressed while active and in a bounded recent-request set. Broadcast responses have an eight-second lifecycle deadline. SAF document transfers run under the existing private foreground service and use the longer response deadline shared with Activity responses. Text input is bounded to 1 MiB and decoded strictly. Binary output stays binary, and incomplete output is reported through the status connection when possible. Saturation or a dead peer may leave the CLI with no status, which is a failure. Once the response deadline expires, Android lifecycle completion runs independently of socket status delivery. The deadline uses Android’s cancellation signal for provider open and stream copy. An in-flight provider call or blocked stream syscall can outlive the deadline. Actual worker completion releases SAF transfer accounting after provider and socket cleanup.

Low-level launch and filesystem operations preserve exceptions and their causes. The surviving numeric compatibility errors are immutable and scoped to filesystem and local-socket boundaries. The local diagnostic viewer displays bounded plain text and can copy it on request. The app keeps the latest crash record in private storage for up to 14 days. It omits terminal transcripts, configuration files, and process environments from automatic records.

### Rust migration boundaries

| Replacement candidate | Contract to preserve |
| --- | --- |
| TOML configuration | `config-core` owns parsing, validation, edits and persistence. Android supplies paths, bundled templates and legacy data, and publishes immutable JNI snapshots to consumers. |
| Terminal parser, Unicode, and screen buffers | Byte input, terminal state updates, and bounded storage. Android Canvas rendering, input methods, and accessibility remain in the View. |
| Launch preparation and PTY process handling | Immutable executable, argv, cwd, and environment. The native layer reports startup errno and child identity. Java retains session order, selection, and lifetime policy. |
| Local sockets and API CLI | `ipc-core` owns the Activity Manager listener and transport. The separate API executable and Android response sockets retain their current contracts. |
| Bootstrap validation and filesystem operations | The pinned archive, explicit installation roots, staged publication, and guarded deletion. Android owns app storage discovery and progress presentation. |

Use the NDK's `aarch64-linux-android` toolchain for future native work. `LaunchSpec` validates UTF-8 conversion and rejects embedded NUL before JNI. The executable and `argv[0]` are separate and every argument occupies its own byte array, including empty arguments. JNI receives byte arrays and primitive fields. The native layer borrows argument memory only during the call, transfers returned descriptors explicitly, and reports socket success as a nonnegative descriptor, byte count, or zero according to the operation. Socket failure returns negative errno, with any pending Java exception taking precedence. The credentials call writes PID, UID and GID into a caller-owned array. Process spawn transfers a PID after any successful fork and a master descriptor after successful PTY startup. Startup failures carry an operation and errno. Wait status distinguishes an exit code, signal, and wait error. UI listeners belong to Java and never cross the native boundary. The Java API owns its Java objects and app permissions. The current modules remain Java, C and C++.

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
