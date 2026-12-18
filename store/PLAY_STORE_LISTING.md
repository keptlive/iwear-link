# Google Play Store Listing — iWear Link Pro

## App Identity
- **App Name (<=30 chars):** `iWear Link Pro`
- **Package ID:** `com.iwearlink.watch`
- **Version:** `2.0.0` (`versionCode 2`)
- **Category:** Tools (Wear OS Standalone)
- **Recommended Price:** `$4.99` one-time purchase (zero subscriptions, zero ads, zero accounts)
- **Companion Sister App:** `OffGrid Watch` (`com.iwearlink.offgrid`) — separate standalone LoRa BLE watch app linked from Setup.

## Short Description (<=80 chars)
`Connect Wear OS watches to iPhone: alerts, calls, media, shutter, fit & memos.`

## Full Description
Use your Wear OS smartwatch (Galaxy Watch 4/5/6/7, Pixel Watch, and Wear OS 3/4/5 watches) with an iPhone — **no iOS companion app, no account, and no cloud servers required.**

**iWear Link Pro** is the complete standalone iPhone independence suite built specifically for round AMOLED Wear OS screens:

### 1. Live iPhone Notifications & Incoming Calls (Apple ANCS)
- Receive instant iPhone messages, calls, calendar reminders, email, and app alerts right on your wrist.
- Answer or decline incoming calls directly from the watch, or dismiss notifications on your iPhone with one tap.
- Per-app mute list, overnight Quiet Hours (with optional call breakthrough), and customizable wrist haptics.
- Hardened Galaxy Watch BLE auto-reconnect with automatic GATT cache recovery and **Find My iPhone** ping.

### 2. Apple Media & Podcast Controls (Apple AMS)
- See live track title, artist, album, and player name from Apple Music, Spotify, Podcasts, and more.
- Play/Pause, skip tracks, and adjust iPhone volume directly from your wrist.

### 3. Zero-App iPhone Camera Shutter & Presentation Remote (Bluetooth HID)
- Trigger your iPhone's native Camera shutter and start/stop Video over standard Bluetooth HID — zero iPhone app needed.
- Built-in `3s / 5s / 10s` haptic self-timer and `3x / 5x` burst mode for group shots.
- Includes a Keynote / PowerPoint / Google Slides presentation clicker (`Next`, `Previous`, `Black Screen`).

### 4. Standalone Fitness Tracker + iPhone Safari GPX/CSV Exporter
- Record walks, runs, cycles, and hikes independently using watch Heart Rate, Steps, and optional GPS.
- Tap **Export to iPhone (Wi-Fi QR)** to scan a QR code with your iPhone Camera and download Apple-Health-ready `.gpx` and `.csv` workout files straight into iPhone Safari — 100% over your local Wi-Fi with a one-time session token.

### 5. Offline Wrist Voice Memos & Quick Checklists
- Record crisp `.m4a` voice memos right on your wrist with live level meter and speaker playback.
- Jot quick tap checklists or voice-dictated notes and transfer audio + checklists straight to iPhone Safari via QR code.

### 6. Native Wear OS Tile & Watch Face Complication
- Swipe to the **iWear Link Pro Tile** for live iPhone battery status and 1-tap access to Alerts, Shutter, Media, Fit, and Memo.
- Add the **iPhone Battery Complication** (`SHORT_TEXT`, `RANGED_VALUE`, `LONG_TEXT`) directly to any Wear OS watch face.

### Honest Compatibility Notes
- Uses Apple's standard Bluetooth ANCS, AMS, Battery, and HID protocols over direct Bluetooth.
- Because iOS does not expose two-way SMS reply text input to third-party ANCS watches, iWear Link Pro focuses on fast reading, call answer/decline, dismissing alerts, media control, camera shutter, and local Wi-Fi workout/memo export.
- Works standalone on Wear OS 3, 4, and 5 watches (API 30–35). Does not require an Android phone after initial watch setup.

### Privacy First
- **Zero cloud servers, zero analytics, zero ads, zero accounts.**
- Local Wi-Fi transfer runs strictly on your home LAN only while you have it turned on, protected by a random per-session token and automatic 10-minute shutdown.

*Disclaimer: iWear Link Pro is an independent app and is not affiliated with, endorsed by, or sponsored by Apple Inc. or Samsung Electronics.*

## Play Console Checklist
- **Form Factor:** Opt into **Wear OS** only (`android.hardware.type.watch required=true`, `com.google.android.wearable.standalone=true`).
- **App Bundle:** Upload `iwear-link-pro-2.0.0-release.aab` (targets API 35, validated with `bundletool`).
- **Icon:** Upload `store/icon-512.png` (512×512 PNG).
- **Screenshots:** Capture at least 2 circular Wear OS screenshots (min 384×384, recommended 450×450 PNG) showing:
  1. Alerts inbox (use Setup → *Preview sample alert*)
  2. Camera Shutter & Countdown
  3. Media Now Playing
  4. Fitness Tracker / Wi-Fi QR Export
  5. Voice Memo & Checklist
- **Data Safety:** Select **No, this app does not collect or share user data.**
- **Permissions Justification (if asked by Play reviewer):**
  - `BLUETOOTH_*`: Direct BLE ANCS/AMS bridge and Bluetooth HID camera shutter with iPhone.
  - `BODY_SENSORS` / `ACTIVITY_RECOGNITION` / `ACCESS_FINE_LOCATION`: Optional, requested only when the user starts a standalone Fitness workout.
  - `RECORD_AUDIO`: Optional, requested only when the user records a wrist Voice Memo.
  - `INTERNET` / `ACCESS_WIFI_STATE`: Used exclusively to bind a local-LAN HTTP server on the watch's own Wi-Fi interface when the user explicitly toggles "Export to iPhone (Wi-Fi QR)". Zero outbound network requests are made.
