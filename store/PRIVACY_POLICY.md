# Privacy Policy — iWear Link

**Effective date:** December 18, 2026

**iWear Link** is a standalone Wear OS Bluetooth Low Energy (BLE) utility that connects your Wear OS watch directly to your iOS device over local Bluetooth.

## 1. Zero Data Collection
- iWear Link **does not collect, store on any server, sell, or share any personal data**.
- The app **does not request Internet permission** and makes **zero network connections**.
- All iOS notifications, media metadata, and battery readings travel exclusively over an encrypted local Bluetooth Low Energy connection between your iOS device and your watch, and remain strictly in your watch's local memory.

## 2. Permissions Used
- **Bluetooth (`BLUETOOTH_ADVERTISE`, `BLUETOOTH_CONNECT`, `BLUETOOTH_SCAN` with `neverForLocation`):** Required solely to pair with your iOS device and read Apple Notification Center Service (ANCS), Apple Media Service (AMS), and Battery Service data locally.
- **Notifications (`POST_NOTIFICATIONS`) & Vibration (`VIBRATE`):** Required to display mirrored iOS alerts and vibrate your watch.
- **Foreground Service (`FOREGROUND_SERVICE_CONNECTED_DEVICE`) & Boot (`RECEIVE_BOOT_COMPLETED`):** Keeps your local Bluetooth link connected while the watch screen is off and restores it after reboot when Auto-Reconnect is enabled.

## 3. Local Preferences
Your paired device address, Quiet Hours schedule, vibration preference, and per-app mute list are saved locally on your watch in Android `SharedPreferences` and are deleted when you tap **Forget** or uninstall the app.

## 4. Contact
Questions or support requests: update with your support email before publishing on Google Play.
