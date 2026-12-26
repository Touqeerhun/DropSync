# DropSync

DropSync is an Android-to-Android file transfer app for devices on the same local Wi-Fi network. It transfers file bytes directly between the devices; files are not uploaded to a DropSync cloud server.

## Current build

- Package: `com.touqeer.dropsync`
- Minimum Android: 8.0 (API 26)
- Current version: 1.1 (debug build)
- Large files: streamed in chunks; no app-level 1 GB / 5 GB cap.
- Received files on Android 10+: `Downloads/DropSync`
- Screen-off receiving: foreground service plus Wi-Fi and CPU wake locks; OEM battery controls may still affect reliability.

## Install the APK

1. Open the repository's **Actions** tab.
2. Open the latest successful **Android APK** run.
3. Under **Artifacts**, download `DropSync-debug`.
4. Extract the ZIP and install `app-debug.apk` on both Android devices. Allow installation from the browser/files app if Android asks.

## Send a file

1. Connect both devices to the same Wi-Fi network. They must be on the same local network; guest Wi-Fi or router client isolation can block discovery.
2. On the receiving device, open DropSync and tap **Start receiving on this device**. Keep the notification visible.
3. On the sending device, tap **Find receiving device**.
4. When the receiver is found, tap **Choose file and send** and select a file. You can also use Android's Share menu and choose DropSync.
5. Wait for the sender to show **Transfer complete**.

## Screen-off receiver setup

On the receiving tablet, after starting the receiver:
- Keep Wi-Fi enabled.
- In Android Settings > Apps > DropSync > Battery, choose **Unrestricted** / **Don't optimize** if the device offers it.
- Do not force-stop DropSync. A force-stopped app cannot keep receiving.
- The tablet must be powered on. A powered-off device cannot receive files.

Some Android manufacturers apply extra background restrictions. Test a long transfer with the screen off on the actual devices before relying on unattended reception.

## Important limitations

This is an early test release, not a security-audited production release:
- Transfer traffic is currently unencrypted and there is no pairing PIN. Use only on a trusted private Wi-Fi network.
- There is no resume after interruption. If Wi-Fi disconnects or either app stops, restart that transfer.
- Automatic discovery depends on Wi-Fi broadcast support. Some mesh, guest, or isolated networks block it.
- The current workflow produces a debug APK. It is not a Play Store release and is not signed with a private release key.
- Build success proves compilation only. Real-device testing is still required for large files, screen-off reception, and manufacturer-specific battery behavior.
