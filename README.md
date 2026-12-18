# iWear Link — Standalone Wear OS ↔ iOS Bridge

Connect your **Wear OS 3/4/5 smartwatch** (Samsung Galaxy Watch 4/5/6/7, Pixel Watch, etc.) directly to an **iPhone** over Bluetooth Low Energy — with **zero iOS companion app**, **zero Internet permission**, and **zero cloud servers**.

## Features (v1.0.0)
- **Apple ANCS v1.1 (Notifications & Calls):** Mirrors iOS texts, messages, emails, and app alerts onto your watch with full-text view, one-tap **Dismiss on iPhone**, and full-screen **Incoming Call Answer / Decline**.
- **Apple AMS v1.0 (Media & Podcasts):** Shows active track, artist, album, and player on your wrist with Play/Pause, Next/Previous, and Volume controls.
- **iPhone Battery Indicator:** Reads standard BLE Battery Service (`0x180F`) live into the status bar.
- **Per-App Mute & Quiet Hours:** Silence noisy iOS apps individually, schedule overnight Quiet Hours (with optional incoming-call breakthrough), and pick Crisp, Strong, or Off haptics.
- **Persistent Auto-Reconnect:** Foreground `connectedDevice` service + `BOOT_COMPLETED` receiver keep your watch linked across screen sleep and reboots.

## Build & Test

```bash
# 1. Run pure-Java host protocol unit tests (ANCS, AMS, Quiet Hours & Filter)
javac -d /tmp/iwt src/com/iwearlink/watch/AncsProtocol.java \
  src/com/iwearlink/watch/AmsProtocol.java \
  src/com/iwearlink/watch/BridgeFilter.java \
  tests/ProtocolTest.java && java -cp /tmp/iwt ProtocolTest

# 2. Build signed Wear OS APK (for wireless ADB install to Galaxy Watch)
./build-apk.sh

# 3. Build & validate signed Google Play App Bundle (.aab)
./build-aab.sh

# 4. Generate 512x512 Play Store icon
python3 scripts/render-assets.py
```

## Publishing to Google Play
See [store/PLAY_STORE_LISTING.md](store/PLAY_STORE_LISTING.md) and [store/PRIVACY_POLICY.md](store/PRIVACY_POLICY.md) for the complete Play Console checklist, store copy, Data Safety answers (`No data collected`), and Wear OS track setup.
