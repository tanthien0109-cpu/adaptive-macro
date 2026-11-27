# Changelog

All notable changes to **Adaptive Macro** are documented in this file. The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/) and [Semantic Versioning](https://semver.org/).

## [0.9.0-beta.1] - 2026-11-27

Public Beta release introducing the hardware-tiered on-device vision engine, Material 3 workflow, dual `play`/`sideload` distribution flavors, and Google Play policy hardening.

### Added
- **Normalized State-Graph & Compiler:** Device-independent `[0.0..1.0]` UI anchor schemas (`AdaptiveMacroProfile`, `ScreenStateNode`, `TargetAnchor`) and `ProfileCompiler` clustering via global `pHash`, patch `pHash`, spatial proximity, and averaged L2 embeddings.
- **Hardware-Tiered 4-Stage Vision Engine:**
  - Tier 0 fast grayscale `dHash` change gate and post-tap animation settle guard.
  - Tier 1 OpenCV ORB + lighting-tolerant grayscale/Sobel `TM_CCOEFF_NORMED` + bounded multi-scale fallback.
  - Tier 2 isolated LiteRT thread with bundled `MobileNetV3-Small` (`mobilenet_v3_small_embed.tflite`, 1024-D) and synchronous `GpuDelegateCrashSentinel` fallback protection.
  - Tier 3 on-device ML Kit cropped-ROI OCR gating (`>`, `>=`, `<`, `<=`, `=`, `CONTAINS`, `REGEX`).
- **Material 3 Workflow & Overlay Controls:** Dark-mode-first M3 Dashboard, translucent collapsible `FloatingOverlayHud` (`IDLE`, `REC`, `PLAYING`, `PAUSED`, `SAFE`), `SessionReviewScreen` (`64×64` PNG anchor thumbnails, prune/reorder/label), and `ProfileInspectScreen`.
- **Google Play Compliance, Security & Privacy Hardening:**
  - Separated `play` (100% pure public Android SDK, zero Shizuku/`ProcessBuilder` bytecode) and `sideload` (hardened `ShizukuInputDriver` with `ShellCommandAllowlist`, zero `sh -c`) build flavors.
  - Tapjacking-protected **AccessibilityService API Prominent Disclosure** (`AccessibilityProminentDisclosureDialog`) and **Privacy & Safety** sheet with consent reset and one-tap profile/patch deletion (`deleteAllProfiles`).
  - `ForegroundAppSafetyPolicy` auto-suspending capture and autonomous gestures over Adaptive Macro, OS settings/permissions/installers/Play Store, password managers, home launchers, and non-target apps.
  - Least-privilege `accessibility_service_config.xml` (`canRetrieveWindowContent="false"`), Android 12+ `backup_rules.xml` & `data_extraction_rules.xml`, `START_NOT_STICKY` single-use `MediaProjection` guards, ReDoS timeout guards, ORB deserialization bounds, and path-traversal checks.
- **Verification & CI:** Multi-flavor unit/benchmark/security test suite (`20/20` tests passing across `play` and `sideload`), zero-error Android Lint checks, and `.github/workflows/android-ci.yml`.

---

## Roadmap to v1.0.0 GA

- [ ] **Physical ARM64 `GPU_FP16` Verification:** Field-verify flagship Adreno/Mali GPU delegate acceleration (`GpuDelegate` + `GpuDelegateCrashSentinel`) and thermal stability during extended 3D gameplay on physical ARM64 devices.
- [ ] **Production Release Signing & R8 Shrinking:** Sign release `.aab` / `.apk` artifacts with a production upload keystore (`keystore.properties` / CI secrets) and validate `isMinifyEnabled = true` on ARM64 hardware.
- [ ] **Compose UI Editors:** Expose UI controls for `SWIPE` / `LONG_PRESS` recording, Tier 3 OCR ROI rules, Watchdog customization, and JSON profile import/export.
- [ ] **Compose UI & Accessibility Instrumentation Tests:** Add automated `src/androidTest` UI regression coverage alongside existing JVM and scripted AVD tests.

---

## Engineering Timeline (`v0.9.0-beta.1` Commit Sequence)

| Stage | Timestamp (`+07:00`) | Milestone |
|---|---|---|
| 1 | `09:00` | Gradle wrapper, Kotlin 2.0.21 / AGP 8.7.2 catalog, `.editorconfig`, `LICENSE`, ProGuard rules |
| 2 | `09:40` | Normalized profile schema, atomic JSON repository, and `ProfileCompiler` |
| 3 | `10:30` | 4-stage OpenCV, LiteRT `MobileNetV3-Small`, crash sentinel, and OCR vision pipeline |
| 4 | `11:20` | Single-flight `MediaProjection` capture, gesture humanizer, and `play` / `sideload` input drivers |
| 5 | `12:05` | Material 3 theme tokens, lifecycle owner, floating translucent HUD, and touch replay controller |
| 6 | `12:50` | `ForegroundAppSafetyPolicy` and `MacroOrchestratorService` state machine & watchdog |
| 7 | `13:35` | Material 3 screens, Prominent Disclosure & Privacy sheet, adaptive icons, and backup rules |
| 8 | `14:10` | Hardware tier, ReDoS/ORB/path security tests, and hot-path JVM micro-benchmarks |
| 9 | `14:35` | Multi-flavor GitHub Actions CI, `README.md`, `USER_GUIDE.md`, `PRIVACY_POLICY.md`, `SECURITY.md`, `CHANGELOG.md` |
