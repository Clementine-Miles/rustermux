# rustermux

Rustermux is the infrastructure for a local Android terminal and Termux-compatible APT userland on ARM64 Android 14 or later. This intermediate build has no launcher or interactive terminal frontend. It retains the Java terminal state engine, PTY and background process ownership, checksum-verified Bootstrap, Android API commands and system document pickers.

Rust owns TOML v1 configuration and the authenticated Activity Manager Unix socket. Userland and Android Native Shell launch policies remain available through the in-process session backend. Root launch, terminal-driven clipboard writes and inbound shares that need user confirmation await a trusted frontend. Configuration, Gruvbox palettes and licensed fonts are retained for that frontend.

Build with JDK 25, the pinned Rust toolchain and Android SDK/NDK using `./gradlew :app:stageReleaseApk`. The APK is a development and integration artifact. A signed in-place update still requires the existing private signer and a compatible version. The package ID remains `com.termux`.

[Build and backend contracts](docs/development.md) · [Frontend compatibility contract](docs/frontend-contract.md) · [Android API commands](docs/android-api.md) · [Licenses](LICENSE.md)
