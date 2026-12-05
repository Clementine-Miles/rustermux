# Rustermux

[Simplified Chinese translation](README.zh-CN.md)

Rustermux provides the infrastructure for a local Android terminal and a Termux-compatible APT userland on ARM64 devices running Android 14 or later.

## Current status

This development build has no launcher entry or interactive terminal frontend. It retains the Java terminal state engine, PTY and background process management, checksum-verified Bootstrap, Android API commands, and system document pickers.

Rust handles TOML v1 configuration and the authenticated Activity Manager Unix socket. The in-process session backend supports Userland and Android Native Shell launches. Root sessions, clipboard writes initiated by the terminal, and inbound shares that require confirmation await a trusted frontend. The project keeps its configuration keys, Gruvbox palettes, and licensed fonts for that frontend.

## Build

Install JDK 25, the pinned Rust toolchain, and the Android SDK and NDK described in the development guide. Build the staged APK from the repository root.

```sh
./gradlew :app:stageReleaseApk
```

The task stages the APK for development and integration at `app/build/verified/rustermux-arm64-release.apk`. The application ID remains `com.termux`. Updating an existing installation requires the original signing key and a compatible APK version.

## Documentation

[Build and backend contracts](docs/development.md) · [Frontend compatibility contract](docs/frontend-contract.md) · [Android API commands](docs/android-api.md) · [Licenses](LICENSE.md)
