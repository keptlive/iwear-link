# Privacy Policy — iWear Link Pro

**Effective Date:** December 18, 2026
**App:** iWear Link Pro (`com.iwearlink.watch`)

## Summary
**iWear Link Pro does not collect, transmit, sell, or share any personal data.** Everything runs 100% locally on your Wear OS smartwatch, your paired iPhone over direct Bluetooth, and (only when you explicitly activate Wi-Fi export) your own local Wi-Fi network.

## Data Processed Strictly On-Device
- **Bluetooth Notifications, Call Alerts, Media & Battery (ANCS / AMS):** Received directly from your paired iPhone over encrypted Bluetooth Low Energy to display alerts, answer/decline calls, show iPhone battery level, and control media playback. Notification text is kept temporarily in memory (up to 50 recent items) and is never uploaded anywhere.
- **Bluetooth HID Camera Shutter:** Sends standard local Bluetooth HID Volume-Up and slide keystrokes to your paired iPhone or host device. No photos or camera streams are accessed by the watch.
- **Fitness Workouts (Heart Rate, Steps, Optional GPS):** Only collected when you explicitly start a workout. Saved locally in private app storage on the watch as JSON and GPX files so you can export them to your own iPhone.
- **Voice Memos & Checklists (Microphone):** Only recorded when you explicitly tap Record. Audio clips (`.m4a`) and checklists stay strictly in private app storage on the watch until you delete them or export them.
- **Local Wi-Fi Safari Export:** When you explicitly tap *Export to iPhone (Wi-Fi QR)*, the watch starts a temporary local-LAN HTTP server bound on your local Wi-Fi network protected by a random per-session token, and automatically shuts it down after 10 minutes of inactivity or when you tap Stop. **No data ever leaves your local Wi-Fi network and zero outbound internet connections are made.**

## Third Parties, Ads & Analytics
- **Zero cloud servers**
- **Zero analytics or crash-reporting SDKs**
- **Zero advertising SDKs**
- **Zero user accounts**

## Data Deletion
You can clear cached alerts, delete individual workouts, voice memos, or checklists inside the app at any time, clear paired Bluetooth state via *Setup → Forget*, or uninstall the app to permanently remove all on-device data.

## Contact
For support or privacy questions, contact the developer via the support email listed on the Google Play Store page for **iWear Link Pro**.
