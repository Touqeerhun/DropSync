# DropSync

DropSync transfers files directly between Android devices on the same local Wi-Fi network. Files are not uploaded to a DropSync cloud server.

## Current build

- Package: `com.touqeer.dropsync`
- Minimum Android: 8.0 (API 26)
- Version: 1.2 (debug build)
- Large files: streamed in 256 KB chunks; no app-level 1 GB / 5 GB cap.
- Received files: `Downloads/DropSync`
- Receiver: foreground service with Wi-Fi and CPU wake locks.
- Receiver notification shows transfer progress while a file is being received.
- Android 8–9 requests storage permission before starting the receiver.

## Install

1. Open the repository's **Actions** tab.
2. Open the latest successful **Android APK** run.
3. Under **Artifacts**, download `DropSync-debug`.
4. Extract the ZIP and install `app-debug.apk` on both Android devices. Allow installation from the browser/files app if Android asks.

## Send a file

1. Connect both devices to the same Wi-Fi network. Guest Wi-Fi or router client isolation may block discovery.
2. On the receiving device, open DropSync and tap **Start receiving on this device**. Keep its notification visible.
3. On the sending device, tap **Find receiving device**.
4. When found, tap **Choose file and send**, or use Android Share and choose DropSync.
5. Wait for **Transfer complete**.

## Screen-off receiving

On the receiving device:
- Keep Wi-Fi enabled.
- In Android Settings > Apps > DropSync > Battery, choose **Unrestricted** / **Don't optimize**, if available.
- Do not force-stop DropSync.
- The device must remain powered on; a powered-off device cannot receive.
- Test a long transfer with the screen off on the actual tablet before relying on unattended reception.

## Limitations and safety

This remains a beta/test release, not a security-audited production app:
- Transfer data is **not encrypted** and there is no pairing PIN. Only use it on a trusted private Wi-Fi network.
- There is no resume after interruption. Restart a transfer if Wi-Fi disconnects or either app stops.
- Only one incoming transfer is processed at a time to prevent simultaneous filename collisions.
- Automatic discovery uses local UDP broadcast; some mesh, guest, or isolated networks block it.
- The workflow creates a debug APK, not a Play Store release signed with a private release key.
- A successful build confirms compilation, not real-device reliability. Test screen-off reception and multi-gigabyte files on your own devices.
