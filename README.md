# iWear Link Pro (`com.iwearlink.watch` v2.0.0)

Standalone Wear OS smartwatch suite for iPhone users — **zero iOS companion app, zero accounts, zero cloud servers.**

## Features
- **Apple ANCS Notifications & Incoming Calls**: Real-time alerts, Answer/Decline calls, Dismiss on iPhone, per-app mute list, overnight Quiet Hours, customizable wrist haptics, Galaxy Watch Broadcom BLE cache recovery, exponential backoff reconnect, and **Find My iPhone** ping.
- **Apple AMS Media Controls**: Live Now Playing track/artist/player, Play/Pause, Next/Prev, and volume bar.
- **Bluetooth HID Camera Shutter & Slide Clicker**: Native iPhone Camera shutter (`Volume Up`), `3s/5s/10s` haptic countdown, `3x/5x` burst, and Keynote/PowerPoint slide remote.
- **Standalone Fitness Tracker + Wi-Fi Safari Exporter**: Watch Heart Rate, Steps, and optional GPS tracks exported directly to iPhone Safari as `.gpx` & `.csv` via a pure-Java scannable QR code and token-protected local-LAN HTTP server.
- **Offline Voice Memos & Wrist Checklists**: `.m4a` AAC recorder with live level meter, playback, checklists, and 1-scan Wi-Fi transfer to iPhone Safari.
- **Native Wear OS Tile & Watch Face Complication**: Live iPhone battery % complication (`SHORT_TEXT`, `RANGED_VALUE`, `LONG_TEXT`) and round AMOLED quick-launch Tile.
- **Sister App Integration**: Seamless 1-tap launcher / Play Store link to companion app **OffGrid Watch** (`com.iwearlink.offgrid`).

## Build & Verify (Zero Gradle)
```bash
# 1. Fetch Jetpack Wear OS Tiles + Watch Face Complications JARs
./scripts/fetch-wear-libs.sh

# 2. Build signed standalone Wear OS APK (for direct ADB sideloading)
./build-apk.sh

# 3. Build & validate signed Google Play App Bundle (.aab)
./build-aab.sh
```

## Keystore Reminder
Back up `/root/.android/iwear-link-upload.keystore` (`alias=iwear-upload`) safely before uploading your `.aab` to Google Play Console.
