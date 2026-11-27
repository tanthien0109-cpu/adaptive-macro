# Privacy Policy — Adaptive Macro

**Effective Date:** 2026-11-27  
**App Package:** `com.adaptivemacro`

Adaptive Macro is designed as a **100% offline, on-device** visual macro automation tool. We do not collect, transmit, sell, share, or process any personal or device data off your device.

---

## 1. Zero Network Access & Zero Data Collection

- **No Network Permissions:** `android.permission.INTERNET` and `android.permission.ACCESS_NETWORK_STATE` are explicitly stripped from the application manifest at build time (`tools:node="remove"`).
- **No Analytics, Telemetry, or Ads:** Adaptive Macro contains zero advertising SDKs, zero analytics trackers, zero crash-reporting uploads, and zero remote servers.
- **No Cloud Backup / Device-to-Device Extraction:** Application storage (`files/`, `shared_prefs/`, `databases/`) is explicitly excluded from Android cloud backup and device-to-device transfers via `android:allowBackup="false"`, `backup_rules.xml`, and `data_extraction_rules.xml`.

---

## 2. AccessibilityService API Prominent Disclosure & Usage

Adaptive Macro requests access to Android's **`AccessibilityService API`** strictly after presenting an in-app prominent disclosure modal and receiving your affirmative consent:

- **What it does:**
  1. Executes user-configured tap, long-press, and swipe gestures (`dispatchGesture`) for recorded workflow replay and autonomous playback.
  2. Listens strictly to top-level window transition events (`TYPE_WINDOW_STATE_CHANGED`) to pause automation automatically whenever you leave your target app or open sensitive screens (Adaptive Macro itself, System Settings, Permission Controller, Package Installer, System UI, Google Play Store, home launchers, or password/authenticator apps).
- **What it does NOT do:**
  - `android:canRetrieveWindowContent` is strictly set to **`false`**.
  - Adaptive Macro **never** inspects UI view hierarchies, screen text fields, typed input, passwords, notifications, or personal communications via the Accessibility API.
  - Adaptive Macro never enables itself programmatically and does not alter device settings without your explicit navigation and consent.

---

## 3. Screen Capture (`MediaProjection`) & On-Device Storage

- **Volatile Frame Processing:** When you grant temporary Android `MediaProjection` consent, screen frames are analyzed locally in volatile memory (OpenCV pHash / ORB / NCC, bundled MobileNetV3-Small LiteRT model, and cropped-ROI ML Kit OCR) and recycled immediately after each pass.
- **Saved Profiles:** When you explicitly tap **Analyze & Compile Profile**, Adaptive Macro stores only the compact compiled state graph JSON (`AdaptiveMacroProfile`), numerical feature embeddings, and small grayscale/color anchor target thumbnails (`64×64` px / `128px` patch PNGs) inside app-private storage (`files/profiles/`).
- **Sensitive Screen Protection:** Recording and overlay touch interception automatically suspend if Adaptive Macro or sensitive OS/installer/permission/Play Store windows come to the foreground.

---

## 4. User Control & Data Deletion

You remain in complete control of all locally stored data:

- **Per-Profile Deletion:** Delete individual macro profiles and their associated template patches from the Dashboard at any time.
- **One-Tap Full Wipe & Consent Reset:** Open **Privacy & Safety** (shield icon in the top bar) to revoke your Accessibility disclosure consent or permanently wipe all saved macro profiles, template PNGs, and embeddings in one action.
- **System Revocation:** You may disable Accessibility access in Android Settings or uninstall the app at any time to immediately erase all private app data.
