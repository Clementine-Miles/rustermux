# Android API command surface

Rustermux bundles 20 Android commands for terminal workflows. The app-private command directory comes before the package prefix on the shell's PATH. All retained commands use the bundled ARM64 client and the same private `TermuxApiReceiver`. Notification shell actions also use the private `TermuxService`.

| Installed command | Dispatcher and implementation | Android surface and resources |
| --- | --- | --- |
| `termux-battery-status` | `BatteryStatus`, `BatteryStatusAPI` | System battery status and manager. No additional permission. |
| `termux-clipboard-get`, `termux-clipboard-set` | `Clipboard`, `ClipboardAPI` | System clipboard. Android's foreground policy still applies. |
| `termux-notification`, `termux-notification-channel`, `termux-notification-remove` | `Notification`, `NotificationChannel`, `NotificationRemove`, `NotificationAPI` | `POST_NOTIFICATIONS` for posting, an explicitly mapped drawable set from `NotificationIcons`, app-prefixed channels, and optional shell actions. Media notification templates are retired. |
| `termux-share` | `Share`, `ShareAPI` | Android chooser, private `ShareAPI.ContentProvider` and per-URI read grants, with the chooser title resource. |
| `termux-storage-get` | `StorageGet`, `StorageGetAPI` | A private picker activity and an Android-provided document URI. Copy errors are reported locally because this command starts the picker asynchronously. |
| `termux-saf-create`, `termux-saf-dirs`, `termux-saf-ls`, `termux-saf-managedir`, `termux-saf-mkdir`, `termux-saf-read`, `termux-saf-rm`, `termux-saf-stat`, `termux-saf-write` | `SAF`, `SAFAPI` | Android Storage Access Framework, a private picker activity, URI-based grants and streaming reads and writes. The platform document API replaces the AndroidX DocumentFile wrapper. |
| `termux-toast` | `Toast`, `ToastAPI` | Android toast with platform-managed display policy. No additional permission. |
| `termux-vibrate`, `termux-volume` | `Vibrate`, `Volume`, `VibrateAPI`, `VolumeAPI` | Lightweight system feedback for shell scripts. Vibration uses the existing `VIBRATE` permission and checks the available hardware. Android audio and ringer policy still applies. |

The launch intent carries addresses for request-specific Unix sockets through the existing activity-manager integration. The receiver is non-exported and checks the sender UID when Android provides it. Each side validates socket peer credentials. Standard output remains ordinary text or binary, and the bundled client reads a separate completion status so an incomplete stream or unsupported method yields a nonzero exit code. The receiver still supports a two-socket request from an older client that actually targets this receiver, with error JSON where applicable. The time limit configured by `TERMUX_API_TIMEOUT` applies to connection and response idle periods.

An APT-installed upstream `termux-api` package targets its companion app and is outside this integration contract. App upgrades leave package-managed executables and user files alone. The upgrade recognizes prior bundled wrapper content by SHA-256 and removes those retired files only in the private command directory, including the retired USB callback. It preserves unrecognized content and symlinks. Direct calls to a removed method on the bundled receiver return an unsupported-method error.

## Receiving files and links

The Android share target accepts text and content URIs. Send attachments using an Android URI read grant. The receiver rejects external `file://` input. The user confirms a shared URL before it is passed as one argument to `~/bin/termux-url-opener`. For an attachment, the user chooses a single filename in `~/downloads`. The receiver stages the import privately and publishes only a complete file. An existing filename, including a symlink, is a collision. Choose another name to keep both files. The editor hook receives the saved path as one argument.

The receiver admits two concurrent provider operations with no waiting queue. Name metadata and file copying run off the UI thread. The streamed attachment limit is 128 MiB. Text sent in the intent is capped at 1 Mi UTF-16 code units before encoding. The user can cancel from the progress dialog, and a transfer has a 120-second cancellation deadline before publication. A provider operation blocked in Android may hold its slot until it actually returns. Cancellation before publication leaves the destination untouched. Android process death can leave a hidden staging file in `~/downloads`.

## Retired functionality

| Removed commands | Former implementation and removed support |
| --- | --- |
| `termux-api-start`, `termux-api-stop` | `KeepAliveService` and its description. The private receiver handles on-demand requests. |
| `termux-audio-info`, `termux-brightness`, `termux-wifi-connectioninfo`, `termux-wifi-enable`, `termux-wifi-scaninfo` | `AudioAPI`, `BrightnessAPI`, `WifiAPI`. Removed Wi-Fi and system-settings permissions. These device settings are outside the retained feedback commands. |
| `termux-call-log`, `termux-contact-list`, `termux-sms-inbox`, `termux-sms-list`, `termux-sms-send`, `termux-telephony-call`, `termux-telephony-cellinfo`, `termux-telephony-deviceinfo` | `CallLogAPI`, `ContactListAPI`, `SmsInboxAPI`, `SmsSendAPI`, `TelephonyAPI`. Removed call, contacts, SMS, and phone-state permissions. |
| `termux-camera-info`, `termux-camera-photo`, `termux-torch`, `termux-infrared-frequencies`, `termux-infrared-transmit`, `termux-nfc`, `termux-sensor`, `termux-location` | `CameraInfoAPI`, `CameraPhotoAPI`, `TorchAPI`, `InfraredAPI`, `NfcAPI`, `SensorAPI`, `LocationAPI`. Removed hardware and location permissions, corresponding services, NFC activity, and NFC discovery resource. |
| `termux-dialog`, `termux-fingerprint`, `termux-keystore` | `DialogAPI`, `FingerprintAPI`, `KeystoreAPI`. Removed dialog and biometric activities and resources, AndroidX Biometric and the biometric permission. |
| `termux-media-player`, `termux-media-scan`, `termux-microphone-record`, `termux-speech-to-text`, `termux-tts-engines`, `termux-tts-speak`, `termux-wallpaper` | `MediaPlayerAPI`, `MediaScannerAPI`, `MicRecorderAPI`, `SpeechToTextAPI`, `TextToSpeechAPI`, `WallpaperAPI`. Removed associated services, audio-recording and wallpaper permissions, and AndroidX Media. |
| `termux-download`, `termux-job-scheduler`, `termux-notification-list`, `termux-usb` | `DownloadAPI`, `JobSchedulerAPI`, `NotificationListAPI`, `UsbAPI`. Removed the job, notification listener, and USB services, USB descriptors and callback transport. Terminal downloads and ordinary shell scheduling are separate workflows. |

The retired API permission activity and its permission-request flow were also removed. Core shell commands such as `termux-open`, `termux-reload-settings`, and `termux-setup-storage` remain separate from this command inventory.

The Release manifest removes 25 permission declarations compared with `cf0b6a3`. Android permission names below omit the `android.permission.` prefix.

| Area | Removed permissions |
| --- | --- |
| Location and connectivity | `ACCESS_BACKGROUND_LOCATION`, `ACCESS_COARSE_LOCATION`, `ACCESS_FINE_LOCATION`, `ACCESS_WIFI_STATE`, `CHANGE_WIFI_STATE` |
| Phone and messages | `CALL_PHONE`, `READ_CALL_LOG`, `READ_CONTACTS`, `READ_PHONE_STATE`, `READ_SMS`, `SEND_SMS` |
| Hardware and media | `BODY_SENSORS`, `CAMERA`, `NFC`, `RECORD_AUDIO`, `SET_WALLPAPER`, `TRANSMIT_IR`, `USE_BIOMETRIC`, `USE_FINGERPRINT` |
| Scheduling, settings, and diagnostics | `DUMP`, `PACKAGE_USAGE_STATS`, `READ_LOGS`, `RECEIVE_BOOT_COMPLETED`, `WRITE_SETTINGS`, `com.android.alarm.permission.SET_ALARM` |

The dialog-only JVM test was removed along with its API. The Release JVM suite exercises the notification icon allowlist, storage and share safety, and byte-identified wrapper cleanup. `python3 tools/test_api_transport.py` exercises the real client on Linux with a fixture for Activity Manager, including binary I/O, exact argument boundaries, unsupported-command status, and missing-status timeout. The APK verifier checks the packaged command and manifest surfaces.
