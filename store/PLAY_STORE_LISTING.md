# Google Play Store Release Kit — iWear Link (Wear OS)

## Store Listing Copy (Play Policy Safe — No Apple Trademark Impersonation)

- **App Name (max 30 chars):** `iWear Link`
- **Short Description (max 80 chars):**
  `Connect your Wear OS watch to iOS for notifications, calls & media over BLE.`
- **Full Description:**
  **iWear Link** lets you use your Wear OS smartwatch (Galaxy Watch 4/5/6/7, Pixel Watch, and other Wear OS 3+ watches) alongside an iOS device — with **no iOS companion app required** and **zero cloud servers**.

  ### Key Features
  - **iOS Notifications on Your Wrist (ANCS):** Receive texts, messages, emails, calendar reminders, and app alerts directly on your watch with full-message view and one-tap **Dismiss on iPhone**.
  - **Incoming Call Alerts:** See who is calling and tap **Answer** or **Decline** straight from your watch.
  - **Media & Podcast Controls (AMS):** View the active track and artist, play/pause, skip forward/back, and adjust volume from your wrist.
  - **iPhone Battery Indicator:** Glance at your iOS device's live battery percentage right in the status bar.
  - **Per-App Mute & Quiet Hours:** Silence noisy apps with one tap, set overnight Quiet Hours (with optional incoming-call breakthrough), and choose Crisp, Strong, or Silent haptics.
  - **100% Private & Offline:** Requests zero Internet and zero Location permissions. Everything stays on your local encrypted Bluetooth LE link.

  ### Requirements & Honest Notes
  - Requires a Wear OS 3.0+ watch (API 30+) that has already completed initial setup.
  - Requires Bluetooth pairing on your iOS device with **"Share System Notifications"** enabled.
  - Due to iOS platform limits, third-party Bluetooth accessories can read, answer/decline calls, and dismiss notifications, but cannot send text replies back into Apple Messages.

  *Independent utility — not affiliated with Apple Inc. or Samsung Electronics.*

---

## Google Play Console Checklist (Pass Review on First Try)

1. **Track & Form Factor:**
   - Create app in Google Play Console → **Advanced settings › Form factors › Add Wear OS**.
   - Upload `build/iwear-link-release.aab` (signed with your permanent upload keystore!).
2. **Data Safety Form:**
   - "Does your app collect or share any of the required user data types?" → **No** (no `INTERNET` permission!).
3. **Foreground Service Declaration (`connectedDevice`):**
   - Purpose: Maintaining a continuous local Bluetooth Low Energy (BLE) connection to a paired iOS device to receive real-time ANCS notifications, incoming call alerts, and AMS media updates while the watch screen is off.
   - Short screen recording (< 30s) showing tapping **Pair iPhone** → ongoing "iWear Link" notification appearing.
4. **Store Assets Needed:**
   - **App Icon:** `512 × 512 px` PNG (`store/icon-512.png` — generated automatically by `scripts/render-assets.py`!)
   - **Wear OS Screenshots:** At least 2 circular `450 × 450 px` PNG screenshots (no transparent corners — pure `#000000` background! Capture live from your Galaxy Watch 4 via `adb exec-out screencap -p > shot.png`!).
   - **Privacy Policy URL:** Host `store/PRIVACY_POLICY.md` on GitHub Pages or your website (`https://...`).
5. **Pricing:**
   - Recommended launch price: **`$4.99`** (or `$5.99`–`$7.99` once reviews come in; one-time purchase converts way better than subscriptions on Wear OS!).
