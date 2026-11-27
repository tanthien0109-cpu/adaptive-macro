package com.adaptivemacro.ui

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.adaptivemacro.ui.theme.AdaptiveSpacing

/**
 * Persists affirmative user consent for the Google Play Prominent Disclosure
 * required before enabling an Android [android.accessibilityservice.AccessibilityService].
 */
class AccessibilityDisclosureStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )

    fun hasAcceptedAccessibilityDisclosure(): Boolean {
        return prefs.getBoolean(KEY_CONSENT_ACCEPTED, false) &&
            prefs.getInt(KEY_CONSENT_VERSION, 0) >= CURRENT_DISCLOSURE_VERSION
    }

    fun recordAccessibilityDisclosureAccepted(nowMs: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putBoolean(KEY_CONSENT_ACCEPTED, true)
            .putInt(KEY_CONSENT_VERSION, CURRENT_DISCLOSURE_VERSION)
            .putLong(KEY_CONSENT_TIMESTAMP_MS, nowMs)
            .apply()
    }

    fun revokeAccessibilityDisclosureConsent() {
        prefs.edit()
            .putBoolean(KEY_CONSENT_ACCEPTED, false)
            .remove(KEY_CONSENT_TIMESTAMP_MS)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "privacy_disclosures"
        const val KEY_CONSENT_ACCEPTED = "accessibility_disclosure_accepted"
        const val KEY_CONSENT_VERSION = "accessibility_disclosure_version"
        const val KEY_CONSENT_TIMESTAMP_MS = "accessibility_disclosure_timestamp_ms"
        const val CURRENT_DISCLOSURE_VERSION = 1
    }
}

/**
 * Google Play-compliant Prominent Disclosure and affirmative consent dialog presented
 * before directing the user to Android Accessibility Settings.
 */
@Composable
fun AccessibilityProminentDisclosureDialog(
    onAcceptAndOpenSettings: () -> Unit,
    onDecline: () -> Unit
) {
    val dialogView = LocalView.current
    DisposableEffect(dialogView) {
        val previousFilter = dialogView.filterTouchesWhenObscured
        dialogView.filterTouchesWhenObscured = true
        onDispose {
            dialogView.filterTouchesWhenObscured = previousFilter
        }
    }

    AlertDialog(
        onDismissRequest = onDecline,
        properties = DialogProperties(
            dismissOnBackPress = false,
            dismissOnClickOutside = false
        ),
        icon = {
            Icon(
                imageVector = Icons.Rounded.AccessibilityNew,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text("AccessibilityService API Disclosure")
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
            ) {
                Text(
                    text = "Adaptive Macro uses Android's AccessibilityService API solely for user-initiated macro automation after your explicit permission:",
                    style = MaterialTheme.typography.bodyMedium
                )
                DisclosureBulletCard(
                    title = "1. Touch & Gesture Execution",
                    body = "Replays the taps you record and performs visual macro taps/swipes (dispatchGesture) when matching on-screen buttons."
                )
                DisclosureBulletCard(
                    title = "2. Foreground App Safety Guard",
                    body = "Listens only for top-level app transitions (TYPE_WINDOW_STATE_CHANGED) so macros automatically pause outside your target app and over sensitive system, settings, installer, permission, or Play Store screens."
                )
                DisclosureBulletCard(
                    title = "3. Zero Window Scraping & 100% Offline",
                    body = "Window content retrieval is strictly disabled (canRetrieveWindowContent = false). Adaptive Macro never reads passwords, text inputs, or personal messages, and the APK removes INTERNET permissions at build time."
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onAcceptAndOpenSettings,
                shape = CircleShape
            ) {
                Text("Agree & Continue to Settings")
            }
        },
        dismissButton = {
            TextButton(onClick = onDecline) {
                Text("Decline")
            }
        }
    )
}

@Composable
private fun DisclosureBulletCard(title: String, body: String) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/**
 * In-app Privacy, Disclosures, Safety Policy & Data Deletion control sheet.
 */
@Composable
fun PrivacyAndSafetySheet(
    hasAcceptedDisclosure: Boolean,
    profileCount: Int,
    isProDriverSupported: Boolean,
    onResetDisclosureConsent: () -> Unit,
    onDeleteAllProfiles: () -> Unit,
    onClose: () -> Unit
) {
    var confirmWipePending by remember { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = AdaptiveSpacing.md)
            .padding(bottom = AdaptiveSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Rounded.Shield,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text("Privacy & Safety", style = MaterialTheme.typography.titleLarge)
            }
            TextButton(onClick = onClose) { Text("Done") }
        }

        DisclosureBulletCard(
            title = "100% On-Device & Offline",
            body = if (isProDriverSupported) {
                "INTERNET and ACCESS_NETWORK_STATE permissions are stripped at manifest merge time. Sideload build optionally supports local Shizuku shell input."
            } else {
                "INTERNET and ACCESS_NETWORK_STATE permissions are stripped at manifest merge time. Standard Play build contains zero privileged shell drivers."
            }
        )

        DisclosureBulletCard(
            title = "MediaProjection & Screen Data",
            body = "Live screen frames are processed in volatile memory and discarded immediately. Only small local 64×64 thumbnails and visual anchor patches for saved profiles are written inside app-private storage, excluded from cloud backup and device-to-device transfers."
        )

        DisclosureBulletCard(
            title = "Sensitive Screen Auto-Protection",
            body = "Recording and autonomous taps automatically suspend whenever Adaptive Macro, System Settings, Permission Controller, Package Installer, Play Store, System UI, password managers, or non-target apps come to the foreground."
        )

        HorizontalDivider()

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Accessibility Disclosure Consent",
                    style = MaterialTheme.typography.titleSmall
                )
                Text(
                    text = if (hasAcceptedDisclosure) {
                        "Accepted (canRetrieveWindowContent = false)"
                    } else {
                        "Not yet accepted"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (hasAcceptedDisclosure) {
                OutlinedButton(
                    onClick = onResetDisclosureConsent,
                    shape = CircleShape
                ) {
                    Text("Reset Consent")
                }
            }
        }

        if (!confirmWipePending) {
            FilledTonalButton(
                onClick = { confirmWipePending = true },
                shape = CircleShape,
                enabled = profileCount > 0,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Icon(Icons.Rounded.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    if (profileCount > 0) {
                        "Delete All Saved Profiles & Screen Data ($profileCount)"
                    } else {
                        "No Saved Profiles to Delete"
                    }
                )
            }
        } else {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(AdaptiveSpacing.sm),
                    verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
                ) {
                    Text(
                        text = "Permanently delete all $profileCount saved profile${if (profileCount == 1) "" else "s"}, anchor templates, and Tier 2 embeddings?",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        fontWeight = FontWeight.Medium
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
                    ) {
                        OutlinedButton(
                            onClick = { confirmWipePending = false },
                            shape = CircleShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Cancel")
                        }
                        Button(
                            onClick = {
                                confirmWipePending = false
                                onDeleteAllProfiles()
                            },
                            shape = CircleShape,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Delete All")
                        }
                    }
                }
            }
        }
    }
}
