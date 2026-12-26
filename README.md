# DropSync

DropSync is a beta Android app for direct file transfer between devices on a local Wi-Fi network. Files are not uploaded to a DropSync cloud service.

## Current build

- Application ID: `com.touqeer.dropsync`
- Minimum Android: 8.0 (API 26)
- Target Android: 14 (API 34)
- Version: 1.6 (`versionCode` 7)
- Received files: `Downloads/DropSync`
- Files are streamed with a bounded 256 KiB buffer and checked with SHA-256 before the receiver publishes them.

## Install

1. Open the repository's **Actions** tab and choose a successful **Android APK** workflow run.
2. Download the `DropSync-debug` artifact and extract `app-debug.apk`.
3. Install the APK on both Android devices.

## Transfer files

1. Connect both devices to the same trusted Wi-Fi network, or start the local-only hotspot in **Control Center** and join it from the other device.
2. On the receiving device, open DropSync and turn **Receiving ON**.
3. Pair by scanning a QR code in **Control Center → Pairing & Trusted Devices**, or set the same 6–12 digit PIN on both devices.
4. On the sending device, open **Send**, choose a file category, and select one or more files.
5. Use **Find Nearby Device** on Home, select the receiver by name/model, then tap **Beam Queue**. The receiver asks for approval by default.
6. Verified files are saved to `Downloads/DropSync` unless a custom folder is selected in Control Center.

The sender queue and combined sent/received history are kept locally on the device. Failed outgoing files remain queued and can be retried; successful items are removed. Queue order can be changed before sending, and an active file can be paused or cancelled.

## Security and implemented features

The current `DROPSYNC3` transfer protocol performs an ephemeral ECDH key exchange authenticated with the shared PIN, derives per-session keys, and protects each frame with AES-GCM. Pairing PINs are stored encrypted using Android Keystore; repeated failed PIN attempts are rate-limited. QR codes contain the local address, shared PIN, and public identity key; treat them as credentials and show them only to the intended device. Trusted-device auto-approval also verifies a file-request signature from the paired identity key. SHA-256 verifies the complete file before publication. This beta has not had an independent security audit.

The sender queue supports pause and resume: acknowledged chunks are retained in app-private receiver storage and matched to the source by SHA-256. Received clipboard text requires sender preview and receiver approval before it is copied. Installed apps can be exported as ZIP bundles containing the base APK and split APKs. Home periodically scans for actual UDP discovery replies; Wi-Fi Direct discovery/connection is available in Control Center. Thermal status uses Android's thermal API and throttles transfers under elevated thermal load.

## Current limitations

- NFC pairing is not implemented. QR pairing requires both devices to be on the same local network; the hotspot fallback can provide that network.
- Wi-Fi Direct availability, permissions, peer visibility, and negotiated network addresses vary by Android device; verify on the target devices.
- Resuming requires the sender to retain access to the same source file. Temporary, non-persistable file-provider URIs may not survive process death.
- Installed app exports are ZIP files; Android does not silently install received APKs. Users must extract and install them through Android's normal confirmation flow.
- Clipboard transfer requires both apps to be open/available for approval and does not change the receiver clipboard automatically.
- The receiver handles one transfer at a time. Screen-off behavior, hotspot availability, and thermal status depend on Android and device manufacturer policies.
- No signed release build or real-device verification is provided.

## Build

The project uses Android Gradle Plugin 8.7.3, Kotlin 2.0.21, Java 17, compile SDK 35, and ZXing Android Embedded 4.3.0. With Android SDK 35 and Gradle 8.9 installed:

```sh
gradle assembleDebug
```

The GitHub Actions workflow runs unit tests and builds/uploads the debug APK. No signing key is included in this repository.

## Test status

CI build and unit-test status are available in GitHub Actions. No real-device test results are claimed by this repository; test both transfer directions, PIN rejection, Wi-Fi Direct, clipboard approval, resume after interruption, screen-off reception, large files, and thermal behavior before relying on the app.
