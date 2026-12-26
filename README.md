# DropSync

DropSync transfers files directly between Android devices over a local Wi-Fi network. Files are not uploaded to a DropSync cloud server.

## Current build

- Package: `com.touqeer.dropsync`
- Minimum Android: 8.0 (API 26)
- Version: 1.3 (debug beta)
- New Apex-style interface with radar home, floating navigation, receiver power control, file categories, multi-select and sequential transfer queue.
- Received files: `Downloads/DropSync`
- Large files are streamed in chunks; there is no app-level 1 GB / 5 GB cap.

## Install

1. Open the repository's **Actions** tab.
2. Open the latest successful **Android APK** run.
3. Under **Artifacts**, download `DropSync-debug`.
4. Extract the ZIP and install `app-debug.apk` on both Android devices.

## Basic transfer

1. Install the same APK on both Android devices.
2. Connect both devices to the same trusted Wi-Fi network.
3. On the receiving device, open DropSync and turn **Receiving ON**.
4. On the sending device, open **Send**, choose a category, select one or more files, then tap **Beam Queue**.
5. Wait for the receiver to save the files in `Downloads/DropSync`.

## Current limitations — important

This is still a beta build and is not security-audited:
- The current file-transfer protocol is **not encrypted** and has no pairing PIN. Use only a trusted private Wi-Fi network; do not send sensitive files.
- Clipboard beam is intentionally not enabled until an encrypted authenticated transport exists.
- QR pairing, Wi-Fi Direct/hotspot fallback, NFC, true pause/resume, interrupted-transfer resume, SHA-256 verification, thermal throttling, ZIP batching, and automatic installed-app extraction are not implemented yet.
- The APK category currently lets the user pick an existing APK file; automatic extraction/sharing of installed apps is not yet implemented.
- The queue sends selected files sequentially. If a transfer fails, remaining queue items are not sent automatically.
- Screen-off reception depends on Android manufacturer battery management. Set DropSync battery usage to Unrestricted where available and test on the actual devices.
- The build is a debug APK, not a Play Store release signed with a private release key.

A successful GitHub Actions build confirms compilation, not real-device reliability. Test on both target devices before relying on large or unattended transfers.
