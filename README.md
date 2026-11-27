# Adaptive Macro

> **100% offline, non-rooted Android context-aware macro & computer vision automation engine**  
> Built with **Kotlin**, **Jetpack Compose (Material Design 3)**, **OpenCV 4.10**, **LiteRT (MobileNetV3-Small)**, and **ML Kit On-Device OCR**.
>
> **[User Guide](USER_GUIDE.md)** · **[Privacy Policy](PRIVACY_POLICY.md)** · **[Security Policy](SECURITY.md)** · **[Changelog](CHANGELOG.md)** · **[Apache-2.0 License](LICENSE)**

- **Zero Network Access:** `INTERNET` and `ACCESS_NETWORK_STATE` permissions are explicitly stripped at manifest merge time (`tools:node="remove"`), and app-private storage is excluded from cloud backup and device-to-device extraction (`backup_rules.xml` & `data_extraction_rules.xml`).
- **Google Play Store Compliance & Security Hardening:**
  - **In-App Prominent Disclosure & Data Controls:** Requires explicit affirmative consent via a tapjacking-protected modal before opening Accessibility Settings, plus an in-app **Privacy & Safety** sheet with consent reset and one-tap wipe of all saved profiles/thumbnails ([PRIVACY_POLICY.md](PRIVACY_POLICY.md)).
  - **Least-Privilege Accessibility (`canRetrieveWindowContent="false"`):** Uses only `TYPE_WINDOW_STATE_CHANGED` package-transition events and `dispatchGesture()`—zero view-hierarchy or text-field scraping.
  - **Foreground App Safety Guard (`ForegroundAppSafetyPolicy`):** Automatically suspends touch interception and autonomous taps over `Adaptive Macro`, System Settings, Permission Controller, Package Installer, Play Store, System UI, password/authenticator apps, home launchers, and any non-target app.
  - **Flavor Isolation (`play` vs `sideload`):** The **`play`** flavor uses 100% public Android SDK APIs (`AccessibilityInputDriver` only, zero Shizuku or `ProcessBuilder` bytecode); the **`sideload`** flavor optionally enables **Shizuku Pro** with strict command-argument allowlisting (zero `sh -c`).
- **Cross-Device Portability:** Every UI anchor bounding box, search ROI, and tap target uses normalized `[0.0..1.0]` coordinates so recorded profiles generalize across device aspect ratios (`16:9`, `20:9`) and screen densities.

---

## Workflow (`Record → Analyze & Compile → Play`)

1. **Dashboard (`MainActivity`):** Dark-mode-first Material 3 dashboard showing live hardware tier detection, active LiteRT delegate, bundled MobileNetV3-Small status, GPU Crash Sentinel state, permission readiness checklist, **`New Recording`** CTA, and **Saved Profiles** (`Launch Overlay`, `Inspect/Edit`, `Delete`).
2. **Translucent Floating Overlay Pill (`FloatingOverlayHud`):** Stays out of the way of 3D game HUDs with three crisp states:
   - **`IDLE`:** `Record` / `Play` controls + collapsible `52dp` bubble.
   - **`REC`:** Pulsing live indicator, captured tap badge, and **`Stop & Return`** CTA.
   - **`PLAYING`:** `Pause` / `Stop` controls plus live **`T0` / `T1` / `T2`** active tier pill and match confidence telemetry.
3. **Session Review & Compiler (`SessionReviewScreen`):** Automatically opens after **`Stop & Return`**, displaying chronological `64×64` PNG anchor thumbnails, normalized `(x, y)` positions, timestamp deltas, `T2 AI` badges, tap pruning, reordering, anchor labeling, and **`Analyze & Compile Profile`** progress.

---

## Hardware-Tiered 4-Stage Vision Architecture

```mermaid
flowchart LR
    MP["MediaProjection<br/>RGBA_8888 / maxImages=2<br/>Single-Flight Conflated"] --> T0["Tier 0: dHash Change Gate<br/>+ Post-Tap Settle Cooldown"]
    T0 -->|"Static / Settling"| Skip["Skip Heavy Pass"]
    T0 -->|"Frame Changed"| T1["Tier 1: Global pHash + ROI-First ORB<br/>+ Grayscale / Sobel Edge NCC"]
    T1 -->|"Ambiguous / Transition"| T2["Tier 2: LiteRT MobileNetV3-Small<br/>1024-D Cosine Similarity (Isolated Thread)"]
    T1 -->|"Matched"| T3["Tier 3: ML Kit Cropped-ROI OCR<br/>(Optional Numeric/Text Gate)"]
    T2 --> T3
    T3 -->|"Passed"| Input["GestureHumanizer -> InputDriver<br/>(Accessibility / Shizuku)"]
```

### Runtime Hardware Profiles (`DeviceCapabilityProfile`)

| Profile | Detection Rule | LiteRT Delegate | Capture Pacing (Idle / Burst) | Working Short Edge | Vision Policy |
|---|---|---|---|---|---|
| **`EMULATOR_X86`** | `x86_64` or QEMU `ranchu`/`goldfish` | `XNNPACK_CPU` (4 threads) | `2 / 4 FPS` | `540px` | Tier 0 + Tier 1 + Tier 2 on state transitions |
| **`MID_RANGE_ARM64`** | Physical ARM64 `< 10 GB` RAM | `XNNPACK_CPU` (4 threads) | `3 / 6 FPS` | `720px` | Tier 0 + Tier 1 + Tier 2 on state transitions |
| **`FLAGSHIP_ARM64`** | Physical ARM64 `>= 10 GB` RAM & `>= 8` cores | `GPU_FP16` (crash-sentinel guarded → `XNNPACK_CPU` fallback) | `3 / 10 FPS` | `720px` | Tier 0 + Tier 1 + Tier 2 + high-precision HUD verification |

### Bundled Tier 2 Model (`app/src/main/assets/mobilenet_v3_small_embed.tflite`)

- **Model:** Google MediaPipe `MobileNetV3-Small` image feature extractor (`4,117,670` bytes / `3.93 MiB`, uncompressed in APK assets).
- **Input Tensor:** `[1, 224, 224, 3]` (`FLOAT32`), normalized RGB `[0.0, 1.0]` (`mean = 0.0`, `std = 255.0`).
- **Output Tensor:** `[1, 1024]` (`FLOAT32`), 1024-dimensional L2-normalized embedding vector.
- **Crash Safety:** `GpuDelegateCrashSentinel` synchronously commits a `SharedPreferences` flag before `GpuDelegate()` initialization and clears it only after the first verified GPU inference completes, preventing native GPU driver boot loops.

---

## Measured Performance & Packaging

### Hot-Path Micro-Benchmarks (`PerformanceBenchmarkTest`, JVM)

| Operation | Measured Latency |
|---|---|
| Tier 0 `9×8` grayscale `dHash` | **`0.336 µs`** |
| Normalized coordinate decode + humanized tap + duration sampling | **`1.147 µs`** |
| `1024-D` cosine similarity | **`8.775 µs`** |
| `ProfileCompiler.compile` (20 interactions × `1024-D` state + anchor embeddings) | **`1.743 ms`** |
| JSON serialization round-trip (`751 KB` profile w/ `1024-D` embeddings) | **`9.719 ms`** |

### End-to-End Runtime Telemetry (Android 35 x86_64 AVD, `EMULATOR_X86` / `XNNPACK_CPU` 4 threads)

Measured live across **Clock** (`com.google.android.deskclock`) and **Shattered Pixel Dungeon** (`com.shatteredpixel.shatteredpixeldungeon`, OpenGL ES game canvas):

- **Tier 2 (`MobileNetV3-Small` 1024-D) Latency:** `42–101 ms` cold warmup → **`6–34 ms`** steady state during recording and live gameplay (`6–10 ms` Clock; `7–34 ms` OpenGL dungeon).
- **Tier 0 / Tier 1 Latency:** Tier 0 static `dHash` gate `1–9 ms` (skips Tier 1/2 completely when UI is unchanged); live OpenGL match (`pHash + Sobel NCC + full-frame fallback`) dispatched tap at `0.99–1.00` confidence.
- **Memory Footprint (`dumpsys meminfo com.adaptivemacro`):**
  - Baseline idle overlay: `25,176 KB` Native Heap / `139,473 KB` Total PSS.
  - Post recording, compile & live OpenGL playback: `28,280 KB` Native Heap / `159,270 KB` Total PSS (`0` leaks, `0` crashes, `0` ANRs).

### APK Packaging & Size Breakdown

Full clean multi-flavor Gradle build (`clean testPlayDebugUnitTest testSideloadDebugUnitTest lintPlayRelease lintSideloadDebug assemblePlayDebug assemblePlayRelease assembleSideloadDebug assembleSideloadRelease`): **`155 s`** (`20/20` unit tests passed per flavor, `0` lint errors).

| Artifact | ABIs | Total Size | Breakdown |
|---|---|---|---|
| **Play Release APK** (`app-play-release.apk`) | `arm64-v8a` only | **`86.42 MiB`** (`90,616,929 B`) | Native libs `36.79 MiB` (`arm64-v8a`) · DEX `43.49 MiB` · Assets `5.35 MiB` |
| **Sideload Release APK** (`app-sideload-release.apk`) | `arm64-v8a` only | **`86.50 MiB`** (`90,698,937 B`) | Native libs `36.79 MiB` (`arm64-v8a`) · DEX `43.56 MiB` · Assets `5.35 MiB` |
| **Sideload Debug APK** (`app-sideload-debug.apk`) | `arm64-v8a`, `x86_64` | **`173.54 MiB`** (`181,966,914 B`) | Native libs `107.96 MiB` (`arm64-v8a` + `x86_64`) · DEX `59.35 MiB` · Assets `5.34 MiB` |

> Play, Sideload, and Debug APK binaries plus `SHA256SUMS.txt` are packaged in `dist/` (excluded from Git via `.gitignore`).

---

## Build, Test & Sideload

### Prerequisites
- **JDK 17** (Temurin 17 recommended)
- **Android SDK** (`compileSdk = 35`, `minSdk = 29`)

### Commands

```bash
# Run unit tests + security hardening tests + micro-benchmarks + Android Lint across both flavors
./gradlew testPlayDebugUnitTest testSideloadDebugUnitTest lintPlayRelease lintSideloadDebug

# Build Google Play-compliant ARM64 release APK (pure public Android SDK)
./gradlew assemblePlayRelease

# Build Sideload debug (arm64-v8a + x86_64) & release (arm64-v8a) APKs with optional Shizuku Pro driver
./gradlew assembleSideloadDebug assembleSideloadRelease

# Sideload ARM64 release build onto a physical phone
adb install -r app/build/outputs/apk/play/release/app-play-release.apk
```

---

## Project Structure

```text
app/src/
├── main/
│   ├── assets/mobilenet_v3_small_embed.tflite   # Bundled MobileNetV3-Small 1024-D feature extractor
│   └── java/com/adaptivemacro/
│       ├── accessibility/   # GestureHumanizer & least-privilege MacroAccessibilityService
│       ├── capture/         # Zero-leak single-flight MediaProjection ScreenCaptureManager
│       ├── engine/          # MacroOrchestratorService (recording, review state machine, playback, watchdog)
│       ├── input/           # Abstract InputDriver & AccessibilityInputDriver
│       ├── model/           # Normalized schemas (AdaptiveMacroProfile, ScreenStateNode, TargetAnchor)
│       ├── overlay/         # Draggable translucent M3 FloatingOverlayHud & touch-replay controller
│       ├── repository/      # Atomic JSON repository & ProfileCompiler (clustering + Tier 2 averaging)
│       ├── security/        # ForegroundAppSafetyPolicy (sensitive-screen & target-package guard)
│       ├── ui/              # Material 3 Dashboard, Prominent Disclosure, Privacy Sheet, SessionReview & Inspect
│       └── vision/          # DeviceCapabilityProfile, GpuDelegateCrashSentinel, ContextVisionEngine, OpenCV & LiteRT
├── play/                    # Pure-SDK ProInputPlatform stub (zero Shizuku / ProcessBuilder)
└── sideload/                # Hardened ShizukuInputDriver (strict argument allowlist, zero sh -c)
```

---

## Documentation & License

- **[User Guide & Game Playbook](USER_GUIDE.md)** — Setup, floating HUD controls, Session Review workflow, and game playbook
- **[Privacy Policy](PRIVACY_POLICY.md)** — AccessibilityService API prominent disclosure, MediaProjection handling, and data wipe controls
- **[Security Policy](SECURITY.md)** — Threat boundaries, flavor isolation, parser/storage hardening, and disclosure process
- **[Changelog & Timeline](CHANGELOG.md)** — `v0.9.0-beta.1` release notes, chronological engineering milestones, and `1.0.0` roadmap
- **[License (Apache-2.0)](LICENSE)** — Open-source licensing terms
