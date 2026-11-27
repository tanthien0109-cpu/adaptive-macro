package com.adaptivemacro.security

import java.util.Locale

sealed interface SafetyDecision {
    data object Allowed : SafetyDecision
    data class Blocked(val reason: String) : SafetyDecision
}

/**
 * Pure-Kotlin safety guard preventing macro recording or autonomous gesture dispatch over
 * Adaptive Macro itself, OS security/permission/installer UIs, password managers, or unintended apps.
 */
object ForegroundAppSafetyPolicy {

    const val OWN_APP_PACKAGE = "com.adaptivemacro"

    private val SENSITIVE_PACKAGES = setOf(
        OWN_APP_PACKAGE,
        "com.android.settings",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.miui.packageinstaller",
        "com.miui.securitycenter",
        "com.miui.permcenter",
        "com.coloros.safecenter",
        "com.oplus.safecenter",
        "com.samsung.android.lool",
        "com.android.vpndialogs",
        "com.android.certinstaller",
        "com.android.keychain",
        "com.android.managedprovisioning",
        "com.android.systemui",
        "com.android.vending",
        "com.google.android.gms",
        "com.google.android.apps.authenticator2",
        "com.authy.authy",
        "com.onepassword.android",
        "com.agilebits.onepassword",
        "com.x8bit.bitwarden",
        "keepass2android.keepass2android",
        "com.lastpass.lpandroid",
        "com.dashlane",
        "com.microsoft.azureauthenticator"
    )

    private val LAUNCHER_PACKAGES = setOf(
        "com.google.android.apps.nexuslauncher",
        "com.android.launcher",
        "com.android.launcher3",
        "com.miui.home",
        "com.sec.android.app.launcher",
        "com.oppo.launcher",
        "com.oneplus.launcher"
    )

    fun isSensitivePackage(packageName: String): Boolean {
        val normalized = packageName.trim().lowercase(Locale.US)
        return normalized.isNotEmpty() && normalized in SENSITIVE_PACKAGES
    }

    fun isKnownLauncherPackage(packageName: String): Boolean {
        val normalized = packageName.trim().lowercase(Locale.US)
        return normalized.isNotEmpty() && normalized in LAUNCHER_PACKAGES
    }

    fun canCaptureOrRecord(
        foregroundPackage: String,
        isOwnAppInForeground: Boolean
    ): SafetyDecision {
        if (isOwnAppInForeground) {
            return SafetyDecision.Blocked("Paused — Adaptive Macro is in foreground")
        }
        val fg = foregroundPackage.trim()
        if (isSensitivePackage(fg)) {
            return SafetyDecision.Blocked("Paused — sensitive system screen protected")
        }
        return SafetyDecision.Allowed
    }

    fun canDispatchAutonomousGesture(
        foregroundPackage: String,
        isOwnAppInForeground: Boolean,
        expectedTargetPackage: String
    ): SafetyDecision {
        val baseDecision = canCaptureOrRecord(foregroundPackage, isOwnAppInForeground)
        if (baseDecision is SafetyDecision.Blocked) {
            return baseDecision
        }

        val fg = foregroundPackage.trim()
        val expected = expectedTargetPackage.trim()

        if (isKnownLauncherPackage(fg) && !fg.equals(expected, ignoreCase = true)) {
            return SafetyDecision.Blocked("Paused — Home screen is open")
        }

        if (expected.isNotEmpty() && fg.isNotEmpty() && !fg.equals(expected, ignoreCase = true)) {
            return SafetyDecision.Blocked("Paused — waiting for $expected")
        }

        return SafetyDecision.Allowed
    }
}
