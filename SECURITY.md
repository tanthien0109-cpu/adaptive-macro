# Security Policy — Adaptive Macro

## Supported Versions

| Version | Supported |
|---|---|
| `0.9.x` (`play` & `sideload`) | Yes |

## Architectural Security & Privacy Boundaries

Adaptive Macro is engineered as a **100% offline, on-device** automation engine (`com.adaptivemacro`):

1. **Zero Network Attack Surface:** `android.permission.INTERNET` and `android.permission.ACCESS_NETWORK_STATE` are stripped from the merged Android manifest via `tools:node="remove"`.
2. **Least-Privilege AccessibilityService:** Declares `android:canRetrieveWindowContent="false"`, `android:accessibilityEventTypes="typeWindowStateChanged"`, and `android:accessibilityFlags="flagDefault"`. Window view hierarchies, text fields, and passwords are never inspected.
3. **Foreground App Safety Policy (`ForegroundAppSafetyPolicy`):** Recording touch interception and autonomous gesture dispatch automatically suspend over Adaptive Macro itself, System Settings, Permission Controller, Package Installer, System UI, Play Store, password/authenticator apps, home launchers, and non-target packages.
4. **Flavor Isolation (`play` vs `sideload`):**
   - `play` flavor contains zero privileged Binder/Shizuku dependencies and zero `ProcessBuilder` calls.
   - `sideload` flavor isolates optional Shizuku Pro support behind `ShellCommandAllowlist` (strict `input`/`getevent` argument allowlists, `/dev/input/event\d{1,3}` path regex validation, zero `sh -c` shell interpolation).
5. **Input, Parser & Storage Hardening:**
   - Bounded-deadline `CharSequence` and nested-quantifier rejection prevent OCR `REGEX` ReDoS.
   - ORB descriptor Base64 decoding validates length (`<= 65,536` chars), row bounds (`1..500`), and width (`32` bytes) prior to native `Mat` allocation.
   - Profile IDs match `^[A-Za-z0-9_-]{1,64}$`, JSON reads are capped at `4 MiB`, template PNG paths are canonicalized strictly inside `files/profiles/templates/`, and cloud/device-to-device backups are excluded via `backup_rules.xml` and `data_extraction_rules.xml`.

## Reporting a Vulnerability

Please report suspected vulnerabilities privately rather than opening a public GitHub issue:

- Contact the maintainer via GitHub Security Advisories (**Security → Advisories → Report a vulnerability**) once hosted on GitHub.
- Include reproduction steps, target Android API level / build flavor (`play` or `sideload`), and any relevant `logcat` excerpts (redacting private data).
- Confirmed security fixes are released across both `play` and `sideload` flavors with verification tests in `SecurityAndPolicyHardeningTest`.
