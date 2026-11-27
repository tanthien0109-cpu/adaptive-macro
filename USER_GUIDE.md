# Adaptive Macro — User Guide & Gameplay Playbook

**Adaptive Macro** is a **100% offline, non-rooted** Android automation assistant built with Material Design 3 and hardware-tiered on-device vision (**OpenCV + LiteRT MobileNetV3-Small + ML Kit OCR**). Instead of blindly replaying fixed coordinates on a timer, it learns each screen state and button visual signature so gestures only fire when the right UI target is actually present.

---

## 1. Privacy & Offline Guarantee

- **Zero network access:** `INTERNET` and `ACCESS_NETWORK_STATE` permissions are explicitly removed at manifest merge time (`tools:node="remove"`), and app storage is excluded from cloud backup and device-to-device extraction.
- **100% on-device execution:** `MediaProjection` capture, OpenCV feature/template matching, bundled LiteRT (`mobilenet_v3_small_embed.tflite`) embeddings, and cropped-ROI OCR all execute locally on your device.
- **Play vs Sideload Flavors:** The **`play`** flavor uses standard non-rooted `MediaProjection`, `WindowManager` overlays, and `AccessibilityService.dispatchGesture` (`canRetrieveWindowContent="false"`) with zero privileged shell code. The **`sideload`** flavor optionally enables **Shizuku Pro** raw shell input with strict command allowlisting.
- **Foreground Safety Guard (`SAFE`):** Recording and autonomous playback automatically pause whenever Adaptive Macro, System Settings, Permission Controller, Package Installer, Play Store, System UI, password managers, home launchers, or non-target apps appear in the foreground.

---

## 2. Dashboard, Consent & Privacy Controls (`Record → Analyze & Compile → Play`)

Adaptive Macro launches in a dark-mode-first Material 3 interface centered on three cards plus a top-bar **Privacy & Safety** shield:

1. **Hardware & Tier 2 AI Card:** Shows your detected hardware tier (`FLAGSHIP_ARM64`, `MID_RANGE_ARM64`, or `EMULATOR_X86`), active LiteRT delegate (`GPU_FP16` or `XNNPACK_CPU`), **MobileNetV3 AI** status (`Loaded (1024-D)` + last inference latency), and **GPU Sentinel** health.
2. **Permission Readiness Checklist & Prominent Disclosure:**
   - **Accessibility Service:** Presents a dedicated **AccessibilityService API Disclosure** dialog requiring affirmative consent (`Agree & Continue to Settings`) before opening Settings. Enables tap recording/replay and foreground package safety detection without reading screen text (`canRetrieveWindowContent="false"`).
   - **Display Over Other Apps:** Displays the translucent floating control pill above games.
   - **Notifications:** Keeps the foreground capture service alive while playing.
3. **Privacy & Safety Sheet (Shield Icon):** Review offline/backup guarantees, reset Accessibility disclosure consent, or permanently wipe all saved profiles, anchor PNGs, and embeddings in one action.
4. **New Recording CTA:** Requests Android screen capture (`Entire screen → Start`), starts the compact translucent overlay pill, and minimizes the dashboard automatically so you can open your game right away.

---

## 3. Floating Overlay Pill Controls

A compact, draggable translucent Material 3 pill (`IDLE` / `REC` / `PLAYING`) stays out of the way of 3D game HUDs. Drag via the grip (`⋮⋮`) or collapse (`↘↖`) into a `52dp` bubble anytime:

| State Pill | Controls & Telemetry | Purpose |
|---|---|---|
| **IDLE** | `Record` · (`Play` if a profile is loaded) | Start capturing a new game workflow or run the selected profile. |
| **REC** | Pulsing dot · `N taps` badge · **`Stop & Return`** | Tap game buttons normally (~1.5–2s apart). Tap **`Stop & Return`** to jump straight into Session Review. |
| **PLAYING** | `Pause` · `Stop` + `T0`/`T1`/`T2` tier chip & `% • Anchor` | Live autonomous execution with real-time vision tier and confidence telemetry. |
| **PAUSED** | `Record` · `Play` | Safely paused by user, `ForegroundAppSafetyPolicy` (`SAFE`), or 15s Watchdog; shows alert banner when auto-protected. |

---

## 4. Session Review, Compilation & Profile Editing

Tapping **`Stop & Return`** opens **Review & Compile** automatically:

1. **Review Captured Anchors:** Inspect each chronological tap with its cropped **`64×64` PNG thumbnail**, normalized `(x, y)` coordinates, `+Δms` timestamp delta, and `T2 AI` embedding status badge.
2. **Prune, Reorder & Label:** Delete accidental taps, reorder steps with **Up / Down**, label anchors (`"Clear to Land"`, `"Dispatch Stand"`), and name your profile.
3. **Analyze & Compile Profile:** Runs OpenCV descriptor packaging (`pHash` + `ORB` + grayscale/Sobel templates) alongside LiteRT Tier 2 embeddings for both **screen states** and **target anchors**, then transitions to the **Compiled Profile Summary** with one-tap **`Launch Overlay & Play`**.
4. **Inspect / Edit Anytime:** From any card in **Saved Profiles**, tap **`Inspect/Edit`** to inspect saved anchor thumbnails, rename anchors or the profile, or tap **`Launch Overlay`** directly.

---

## 5. How Context-Awareness Works (4-Tier Vision + Humanization)

- **Tier 0 (`dHash` Change Gate):** Fast grayscale difference check (`~1–3 ms`) plus **350–600 ms** post-tap animation settle guard skips redundant heavy work while frames are static or animating.
- **Tier 1 (Lighting-Tolerant OpenCV Matching):** Matches global screen states (`pHash`), searches expanded ROIs with ORB features and **grayscale + Sobel edge `TM_CCOEFF_NORMED`**, and falls back to bounded multi-scale search if HUD panels shift.
- **Tier 2 (`MobileNetV3-Small` 1024-D Embeddings):** Runs on an isolated `AdaptiveMacro-LiteRT` executor thread (crash-guarded GPU FP16 on flagships; `XNNPACK_CPU` 4 threads on mid-range/emulators) to disambiguate ambiguous UI overlays and screen state transitions.
- **Tier 3 (Cropped-ROI OCR):** Evaluates optional numeric or text gates (`>`, `<`, `CONTAINS`, `REGEX`) using offline ML Kit OCR.
- **Humanized Input:** Bounded Gaussian spatial jitter (`spatialJitterRatio`), `50–110 ms` randomized tap press durations, per-anchor cooldowns, and a 15-second static-screen Watchdog.

---

## 6. *World of Airports* (`com.haugland.woa`) Playbook

1. Open your airport in landscape and settle the camera at a consistent zoom showing the aircraft queue / ATC strip.
2. Start **`New Recording`**, switch to *World of Airports*, tap **`Record`** on the top pill, and deliberately step through **Queue Card → Primary Action (`Clear to Land` / `Start Handling` / `Pushback`) → Claim/Confirm**, waiting ~1.5–2s between taps.
3. Tap **`Stop & Return`**, prune any mis-taps in **Session Review**, label key buttons clearly, and tap **`Analyze & Compile Profile`**.
4. Tap **`Launch Overlay & Play`** to automate repetitive turnarounds while pausing cleanly via the overlay pill whenever panning across the airfield.
