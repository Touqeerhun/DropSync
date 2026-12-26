# DropSync

DropSync is a beta Android app for direct file transfer between devices on a local Wi-Fi network. Files are not uploaded to a DropSync cloud service.

## Current build

- Application ID: `com.touqeer.dropsync`
- Minimum Android: 8.0 (API 26)
- Target Android: 14 (API 34)
- Version: 1.4 (`versionCode` 5)
- Received files: `Downloads/DropSync`
- Files are streamed with a bounded 256 KiB buffer and checked with SHA-256 before the receiver publishes them.

## Install

1. Open the repository's **Actions** tab and choose a successful **Android APK** workflow run.
2. Download the `DropSync-debug` artifact and extract `app-debug.apk`.
3. Install the APK on both Android devices.

## Transfer files

1. Connect both devices to the same trusted Wi-Fi network.
2. On the receiving device, open DropSync and turn **Receiving ON**.
3. On the sending device, open **Send**, choose a file category, and select one or more files.
4. Use **Find Nearby Device** on Home, then tap **Beam Queue**.
5. The receiver stores verified files in `Downloads/DropSync`.

The queue and transfer log are kept locally on the device. Failed files remain in the queue; successful items are removed. The file picker must grant persistent access for queued items to remain readable after an app restart.

## Security and current limitations

**The current `DROPSYNC2` TCP protocol is not encrypted or authenticated.** SHA-256 detects accidental or malicious content changes during transfer, but does not provide confidentiality or prove the sender's identity. Only use a trusted private Wi-Fi network; do not send sensitive files. Do not interpret the local-network-only design as a secure channel.

Not implemented in this beta:

- Authenticated encryption, PIN/QR pairing, trusted devices, or transfer approval.
- Wi-Fi Direct, hotspot fallback, NFC pairing, or reliable discovery across networks that block UDP broadcast.
- True pause/resume, interrupted-transfer recovery, or queue recovery of transient (non-persistable) picker URIs.
- Clipboard transfer, installed-app extraction, split APK handling, thermal throttling, and persistent receive-side transfer history.
- Signed release APK configuration or real-device verification.

The receiver accepts one transfer at a time. Screen-off reception depends on Android and manufacturer battery-management behavior; allow unrestricted battery use where available and test on target devices. The debug build and CI compilation are not a substitute for device testing.

## Build

The project uses Android Gradle Plugin 8.7.3, Kotlin 2.0.21, Java 17, and compile SDK 35. With Android SDK 35 and Gradle 8.9 installed:

```sh
gradle assembleDebug
```

The GitHub Actions workflow builds and uploads the debug APK. No signing key is included in this repository.

## Test status

Automated build status is available in GitHub Actions. No real-device test results are claimed by this repository; test both transfer directions, screen-off reception, large files, and network interruption before relying on the app.
