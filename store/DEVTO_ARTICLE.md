---
title: "Pairing a Samsung Galaxy Watch 4 to an iPhone Without an iOS App (Using Raw BLE ANCS, AMS, HID & a Local Wi-Fi QR Portal)"
published: false
description: "How we built iWear Link Pro and OffGrid Watch — two standalone, zero-Gradle, zero-cloud Wear OS apps that bridge Wear OS 3/4/5 watches directly to iPhones and off-grid LoRa radios."
tags: wearos, android, bluetooth, ios
---

Samsung dropped official iPhone support starting with the **Galaxy Watch 4** (Wear OS 3). That left millions of people with an annoying gap: you can pick up a refurbished OLED Galaxy Watch 4 for around **$40**, yet if you carry an iPhone, it feels locked out of your pocket.

I ran straight into this wall while building a community off-grid LoRa mesh network for my town using $35 Heltec V4 radios and refurbished Galaxy Watch 4s. Half the people I wanted to onboard carry iPhones.

Instead of telling half the town to buy an Android phone — or asking them to sideload an unapproved iOS companion app — we asked a narrower engineering question:

> **How far can a standalone Wear OS app go talking directly to an unmodified iPhone over standard Bluetooth and local Wi-Fi — with zero iOS app, zero cloud servers, and zero Gradle?**

The answer turned into a linked two-app Wear OS suite we're preparing for Google Play:

1. **`iWear Link Pro`** (`com.iwearlink.watch`) — a standalone iPhone independence suite for Wear OS 3/4/5 (notifications, incoming call actions, Apple media controls, zero-app Bluetooth HID camera shutter & slide remote, standalone HR/GPS workout exporter, offline voice memos & checklists, plus a native Wear OS Tile and Watch Face Complication).
2. **`OffGrid Watch`** (`com.iwearlink.offgrid`) — a separate standalone LoRa BLE messenger for Heltec V4 / RNode hardware (FCC Part 15.247 DTS `918.5 MHz SF12/500 kHz`), cleanly linked from `iWear Link Pro`'s setup screen for our off-grid community without cluttering the mainstream iPhone bridge.

Here is how the stack actually works under the hood — including the Bluetooth traps that broke our first assumptions, and how we built validated Google Play `.aab` bundles directly on ARM64 Linux without Gradle.

---

## 1. Talking to an Unmodified iPhone Over BLE (No iOS App)

Apple actually ships two remarkably clean BLE GATT services inside iOS itself:

- **ANCS (Apple Notification Center Service, `7905F431-B5CE-4E99-A40F-4B1E122D00D0`)** — streams every iOS notification (calls, Messages, WhatsApp, Calendar, Mail, etc.) and accepts `Positive` / `Negative` actions (Answer / Decline / Dismiss on iPhone).
- **AMS (Apple Media Service, `89D3502B-0F36-433A-8EF4-C502AD55F8DC`)** — streams live track title, artist, album, player name, and volume, and accepts Play/Pause, Skip, and Volume commands.
- **Standard BLE Battery Service (`0x180F` / `0x2A19`)** — exposes the iPhone's live battery percentage.

The catch? **iOS will never expose ANCS or AMS unless the watch acts as BOTH a BLE Peripheral AND a Reverse GATT Client on the exact same connection:**

```text
  [ Wear OS Watch ]                                      [ Unmodified iPhone ]
         |                                                         |
         |--- 1. BLE Advertise (ANCS Service Solicitation UUID) -->|
         |--- 2. Local GATT Server (Encrypted Characteristic) ---->|
         |                                                         |
         |<== 3. User taps Watch in Settings > Bluetooth =========>|
         |       iOS prompts: "Pair" + "Share System Notifications"|
         |                                                         |
         |--- 4. Reverse BluetoothGatt Client on same ACL link --->|
         |<-- 5. Subscribe ANCS Data Source -> Notification Src ---|
         |<-- 6. Subscribe AMS Entity Update + Battery Level ------|
```

### Three Real-World ANCS / Galaxy Watch Traps

Getting ANCS to survive more than five minutes on a real Galaxy Watch requires handling three specific quirks:

1. **Subscription order matters.** You *must* enable CCCD notifications on ANCS **Data Source** (`22EAC6E9-...`) *before* subscribing to **Notification Source** (`9FBF120D-...`). Subscribe in the reverse order and iOS fires initial notification bursts before you can read their attributes.
2. **Strict Control Point attribute requests.** Never ask iOS for `PositiveActionLabel (0x06)` or `NegativeActionLabel (0x07)` unless the notification's `EventFlags` bitmask actually sets `0x08` or `0x10`. Requesting an unavailable label makes iOS reject the Control Point command.
3. **The Broadcom / Galaxy Watch GATT Cache & RPA Race.** Android's BLE stack caches stale GATT service tables across iPhone reconnects and rotated private addresses (RPAs), producing infamous disconnect statuses (`133`, `8`, `19`, `22`, `62`) or `GATT_INSUFFICIENT_AUTHENTICATION (5)` / `GATT_INSUFFICIENT_ENCRYPTION (15)`.

To survive that cleanly in `IosBridgeEngine.java`, we wrapped every GATT read, write, and descriptor subscription in a serialized callback-driven queue with a watchdog timer, reflected `BluetoothGatt.refresh()` automatically on Broadcom cache errors, retried discovery after `1200 ms` on auth/encryption races, and added capped exponential backoff (`2s -> 4s -> 8s -> 15s -> 30s` with jitter) so an out-of-range iPhone doesn't drain watch battery.

---

## 2. Zero-App iPhone Camera Shutter & Slide Clicker via Bluetooth HID

One of the most useful tricks on an unmodified iPhone doesn't need ANCS at all: **iOS's native Camera app snaps a photo (and starts/stops Video recording) whenever a paired Bluetooth HID device presses Consumer Control `Volume Up` (`0xE9`).**

Using Android's `BluetoothHidDevice` API (available on Wear OS 3+), we wrote an **82-byte pure-Java composite USB HID 1.11 report descriptor** (`HidDescriptor.java`) declaring two Report IDs:

- **Report ID 1 — Consumer Control (1 byte bitmask):**
  - Bit 0 (`0x01`): `Volume Increment (0xE9)` — native iPhone Camera shutter
  - Bit 1 (`0x02`): `Volume Decrement (0xEA)` — alternate shutter
  - Bits 2–4: `Play/Pause`, `Next Track`, `Prev Track` + 3-bit constant padding
- **Report ID 2 — Boot Keyboard (8 bytes):**
  - `KEY_RIGHT (0x4F)`, `KEY_LEFT (0x50)`, `KEY_B (0x05)` — instant Keynote / PowerPoint / Google Slides presentation clicker right from your wrist.

```java
// Report ID 1: Consumer Control (5 x 1-bit usages + 3-bit padding = 1 byte)
public static final int CONSUMER_VOLUME_UP   = 0x01; // Usage 0xE9 -> iOS Camera Shutter
public static final int CONSUMER_VOLUME_DOWN = 0x02; // Usage 0xEA
public static final int CONSUMER_PLAY_PAUSE  = 0x04; // Usage 0xCD
public static final int CONSUMER_NEXT_TRACK  = 0x08; // Usage 0xB5
public static final int CONSUMER_PREV_TRACK  = 0x10; // Usage 0xB6
```

Holding the virtual `Volume Up` bit for `80 ms` and sending a zero release report snaps a clean shot. Layering a `3s / 5s / 10s` haptic countdown timer and `3x / 5x` burst spacing (`550 ms`) turns a $40 refurbished watch into a reliable group-photo remote with zero software installed on the iPhone.

---

## 3. Crossing the "No Samsung Health Sync" Wall With Pure-Java QR + Local Wi-Fi Safari

When you pair a Galaxy Watch to an iPhone, the biggest missing piece isn't just notifications — it's **getting your workouts and wrist voice memos off the watch** without building a cloud backend or a paid iOS companion app.

Our solution uses **zero cloud servers** and **zero iOS apps**:

1. **On-Watch Recording:**
   - `FitnessTrackerEngine` records standalone walks, runs, cycles, and hikes using `SensorManager` (`TYPE_HEART_RATE`, `TYPE_STEP_COUNTER`) and optional `LocationManager` GPS tracks, generating standards-compliant **GPX 1.1 XML** (with Garmin `gpxtpx:hr` heart-rate extensions) and **CSV**.
   - `VoiceMemoEngine` records offline mono `.m4a` (44.1 kHz AAC) voice clips with a live amplitude meter and quick-tap wrist checklists (`checklists.txt`).
2. **Pure-Java ISO/IEC 18004 QR Encoder (`QrMatrix.java`):**
   - Instead of dragging in ZXing, we wrote a compact, zero-dependency QR encoder supporting Byte Mode Versions 1–5 (up to 106 UTF-8 bytes) with real GF(256) (`0x11D`) Reed-Solomon error correction, ISO 4-rule mask scoring across masks `0..7`, and BCH(15,5) format bits.
3. **Token-Protected Local Wi-Fi Safari Portal (`LocalWifiPortalServer.java`):**
   - When you tap **Export to iPhone (Wi-Fi QR)**, the watch binds a lightweight `ServerSocket` on your local Wi-Fi with a fresh `SecureRandom` 6-hex-char session token (`http://192.168.x.x:8787/?t=a1b2c3`), displays the scannable QR code on the watch face, and auto-shuts down after 10 minutes of inactivity.
   - Point your iPhone Camera at your wrist → tap the Safari banner → download `.gpx` / `.csv` workouts straight into Apple Files / Health Shortcuts, or stream `.m4a` voice memos inline in Safari (we even implemented HTTP `206 Partial Content` byte-range responses because iOS Safari `<audio>` strictly requires range requests!).

---

## 4. Native Wear OS Tile, Watch Face Complication & Zero-Gradle Play `.aab` Builds

Most Android tutorials assume you need a 2 GB Gradle setup to ship Jetpack Wear OS Tiles, Watch Face Complications, and Google Play `.aab` bundles. You don't.

We fetched just the exact Jetpack AAR `classes.jar` files (`tiles-1.3.0`, `protolayout-1.1.0`, `watchface-complications-data-source-1.1.1` and their transitive JARs) with a 70-line shell script (`scripts/fetch-wear-libs.sh`) and compiled the entire stack with:

1. `aapt2 compile` + `aapt2 link --proto-format`
2. `javac` (Java 17)
3. `d8 --release --min-api 30`
4. Google's official `bundletool-all-1.17.2.jar build-bundle` + `jarsigner` + `bundletool validate`

Because every protocol engine (`AncsProtocol`, `AmsProtocol`, `BridgeFilter`, `HidDescriptor`, `QrMatrix`, `MemoStore`, `LoraKissCodec`) is pure Java with zero Android runtime dependencies, our entire host JVM test suite runs in under two seconds:

| Test Suite | Scope | Checks |
|---|---|---:|
| `ProtocolTest` | ANCS 8-byte LE framing, MTU chunk reassembly, stray-chunk recovery, UTF-8 emoji, AMS, Quiet Hours | **65** |
| `CoreHardeningTest` | 31-byte ADV/scan-response fit, reconnect backoff/jitter, Broadcom cache statuses, RPA auth retry, cold-process Tile/Complication safety | **97** |
| `HidShutterTest` | 82-byte HID descriptor balance, Report IDs 1 & 2, Classic vs BLE-only device filtering, burst bounds | **45** |
| `FitnessAndQrTest` | ISO QR Versions 1–5 (verified 0-mismatch across 200 payloads), multi-client HTTP concurrency, LAN IP scoring, GPX `<trkseg>` pause splits | **2,715** |
| `MemoStoreTest` | Hand-rolled JSON escaping/UTF-8 round-trip, `.m4a.part` safe recording, checklists, `.tmp` cleanup, path traversal guard | **77** |
| `LoraKissTest` (`OffGrid Watch`) | KISS `FEND/FESC` escape/reassembly, oversized frame drop, Reticulum chat/DM/channel filtering, FCC DTS config | **68** |
| **Total** | **Both Wear OS Apps** | **3,067** |

Final validated Google Play App Bundle sizes:
- **`iWear Link Pro v2.0.0`:** `2.1 MB` `.aab` (includes Jetpack Tiles + Watch Face Complications)
- **`OffGrid Watch v1.0.0`:** `1.3 MB` `.aab` (zero `INTERNET` and zero `LOCATION` permissions)

And because both manifests declare `<queries>` for each other (`com.iwearlink.watch` ↔ `com.iwearlink.offgrid`), users who install both apps (or pick up a preloaded community watch) get 1-tap launching straight between their everyday iPhone bridge and their off-grid LoRa radio — while mainstream iPhone users get a clean, focused Play Store app.

---

## 5. Honest Limitations (No Hype)

Because iOS guards certain frameworks strictly for Apple Watch, it is important to be upfront about what BLE ANCS/AMS/HID **cannot** do on an unmodified iPhone:

- **No two-way SMS typing from the watch:** Apple's ANCS exposes read, dismiss, and positive/negative actions (like Answer/Decline on calls), not arbitrary keyboard reply injection into iMessage.
- **One-time Wear OS activation:** Wear OS still requires an Android device once during initial watch factory setup (which is why pre-activated refurbished watches are such a handy option for local community rollouts).
- **Local Wi-Fi transfer needs shared LAN:** The QR Safari exporter only runs when both watch and iPhone are on the same Wi-Fi network (by design — zero cloud servers means zero data ever leaves your house).

---

## Try It Now on F-Droid & GitHub (MIT Open Source)

Both apps are open-source and available right now via our signed F-Droid repository (works with **F-Droid**, **Droid-ify**, **Neo Store**, and **Obtainium**) while we prepare the Google Play Wear OS listings:

- **F-Droid Repository Page (with QR code & 1-tap add):** [https://keptlive.github.io/iwear-fdroid/](https://keptlive.github.io/iwear-fdroid/)
- **F-Droid Repo URL:** `https://keptlive.github.io/iwear-fdroid/repo`
- **SHA-256 Fingerprint:** `57CF9202718690C424103C15DC8D52260E67A9E2087E4070EBB14B0F4875988B`
- **iWear Link Pro Source & APK Release (`v2.1.0`):** [https://github.com/keptlive/iwear-link](https://github.com/keptlive/iwear-link)
- **OffGrid Watch Source & APK Release (`v1.1.0`):** [https://github.com/keptlive/offgrid-watch](https://github.com/keptlive/offgrid-watch)

---

## What's Next

Next up is live field testing both APKs on Galaxy Watch 4 hardware with iOS 18 and our 3-node Heltec V4 LoRa mesh, submitting our `fdroid/*.yml` recipes to the main F-Droid / IzzyOnDroid indexes, and publishing our validated `.aab` bundles on Google Play.

**If you use a Wear OS watch with an iPhone (or build standalone Wear OS / LoRa mesh projects):**
- What's the #1 feature you've missed most when trying to pair a Galaxy Watch or Pixel Watch to an iPhone?
- Try the F-Droid repo above and drop a comment with what watch model + iOS version you're running!
