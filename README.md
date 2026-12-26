# DropSync

DropSync is a beta Android app for direct file transfer between devices on a local Wi-Fi network. Files are not uploaded to a DropSync cloud service.

## Current build

- Application ID: `com.touqeer.dropsync`
- Minimum Android: 8.0 (API 26)
- Target Android: 14 (API 34)
- Version: 1.5 (`versionCode` 6)
- Received files: `Downloads/DropSync`
- Files are streamed with a bounded 256 KiB buffer and checked with SHA-256 before the receiver publishes them.

## Install

1. Open the repository's **Actions** tab and choose a successful **Android APK** workflow run.
2. Download the `DropSync-debug` artifact and extract `app-debug.apk`.
3. Install the APK on both Android devices.

## Transfer files

1. Connect both devices to the same trusted Wi-Fi network.
2. On the receiving device, open DropSync and turn **Receiving ON**.
3. On both devices, set the same 6–12 digit PIN in **Control Center → Set / Change Pairing PIN**.
4. On the sending device, open **Send**, choose a file category, and select one or more files.
5. Use **Find Nearby Device** on Home, select the receiver, then tap **Beam Queue**.
6. The receiver stores verified files in `Downloads/DropSync`.

The queue and transfer log are kept locally on the device. Failed files remain in the queue; successful items are removed. The file picker must grant persistent access for queued items to remain readable after an app restart.

## Security and implemented features

The current `DROPSYNC3` transfer protocol performs an ephemeral ECDH key exchange authenticated with the shared PIN, derives per-session keys, and protects each frame with AES-GCM. Pairing PINs are stored encrypted using Android Keystore; repeated failed PIN attempts are rate-limited. SHA-256 verifies the complete file before publication. This beta has not had an independent security audit, so keep both devices on a trusted local network.

The sender queue supports pause and resume: acknowledged chunks are retained in app-private receiver storage and matched to the source by SHA-256. Received clipboard text requires sender preview and receiver approval before it is copied. Installed apps can be exported as ZIP bundles containing the base APK and split APKs. Home periodically scans for actual UDP discovery replies; Wi-Fi Direct discovery/connection is available in Control Center. Thermal status uses Android's thermal API and throttles transfers under elevated thermal load.

## Current limitations

- QR pairing, hotspot fallback, and NFC are not implemented. PIN pairing requires manually entering the same PIN on both devices.
- Wi-Fi Direct availability, permissions, peer visibility, and negotiated network addresses vary by Android device; verify on the target devices.
- Resuming requires the sender to retain access to the same source file. Temporary, non-persistable file-provider URIs may not survive process death.
- Installed app exports are ZIP files; Android does not silently install received APKs. Users must extract and install them through Android's normal confirmation flow.
- Clipboard transfer requires both apps to be open/available for approval and does not change the receiver clipboard automatically.
- The receiver handles one transfer at a time. Screen-off behavior and thermal throttling depend on Android and device manufacturer policies.
- No signed release build or real-device verification is provided.

## Build

The project uses Android Gradle Plugin 8.7.3, Kotlin 2.0.21, Java 17, and compile SDK 35. With Android SDK 35 and Gradle 8.9 installed:

```sh
gradle assembleDebug
```

The GitHub Actions workflow runs unit tests and builds/uploads the debug APK. No signing key is included in this repository.

## Test status

CI build and unit-test status are available in GitHub Actions. No real-device test results are claimed by this repository; test both transfer directions, PIN rejection, Wi-Fi Direct, clipboard approval, resume after interruption, screen-off reception, large files, and thermal behavior before relying on the app.
