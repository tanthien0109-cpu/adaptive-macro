package com.adaptivemacro.security

import com.adaptivemacro.model.AdaptiveMacroProfile
import com.adaptivemacro.model.ComparisonOp
import com.adaptivemacro.model.NormalizedRect
import com.adaptivemacro.model.OcrCondition
import com.adaptivemacro.model.RecordedInteraction
import com.adaptivemacro.repository.AdaptiveProfileRepository
import com.adaptivemacro.repository.ProfileCompiler
import com.adaptivemacro.vision.OcrContextReader
import com.adaptivemacro.vision.OrbFeatureMatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64

class SecurityAndPolicyHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun safetyPolicy_blocksOwnAppSensitiveScreensLaunchersAndMismatchedApps() {
        // Own app in foreground must block both recording and autonomous execution.
        assertTrue(
            ForegroundAppSafetyPolicy.canCaptureOrRecord(
                foregroundPackage = "com.adaptivemacro",
                isOwnAppInForeground = true
            ) is SafetyDecision.Blocked
        )
        assertTrue(
            ForegroundAppSafetyPolicy.canDispatchAutonomousGesture(
                foregroundPackage = "com.shatteredpixel.shatteredpixeldungeon",
                isOwnAppInForeground = true,
                expectedTargetPackage = "com.shatteredpixel.shatteredpixeldungeon"
            ) is SafetyDecision.Blocked
        )

        // Sensitive OS/installer/permission/store/password packages must be blocked.
        val sensitive = listOf(
            "com.android.settings",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.android.systemui",
            "com.android.vending",
            "com.x8bit.bitwarden"
        )
        for (pkg in sensitive) {
            assertTrue(ForegroundAppSafetyPolicy.isSensitivePackage(pkg))
            assertTrue(
                ForegroundAppSafetyPolicy.canCaptureOrRecord(pkg, false) is SafetyDecision.Blocked
            )
            assertTrue(
                ForegroundAppSafetyPolicy.canDispatchAutonomousGesture(pkg, false, pkg) is SafetyDecision.Blocked
            )
        }

        // Launchers are blocked during autonomous playback when not explicitly targeted.
        assertTrue(
            ForegroundAppSafetyPolicy.canDispatchAutonomousGesture(
                foregroundPackage = "com.google.android.apps.nexuslauncher",
                isOwnAppInForeground = false,
                expectedTargetPackage = ""
            ) is SafetyDecision.Blocked
        )

        // Mismatched foreground app is blocked when profile specifies a target package.
        assertTrue(
            ForegroundAppSafetyPolicy.canDispatchAutonomousGesture(
                foregroundPackage = "com.google.android.deskclock",
                isOwnAppInForeground = false,
                expectedTargetPackage = "com.shatteredpixel.shatteredpixeldungeon"
            ) is SafetyDecision.Blocked
        )

        // Matching target game with app backgrounded is allowed.
        assertEquals(
            SafetyDecision.Allowed,
            ForegroundAppSafetyPolicy.canDispatchAutonomousGesture(
                foregroundPackage = "com.shatteredpixel.shatteredpixeldungeon",
                isOwnAppInForeground = false,
                expectedTargetPackage = "com.shatteredpixel.shatteredpixeldungeon"
            )
        )
    }

    @Test
    fun ocrRegex_blocksNestedQuantifiersAndTimeoutsCatastrophicBacktracking() {
        val dummyRoi = NormalizedRect(0f, 0f, 1f, 1f)

        val startNested = System.currentTimeMillis()
        val nestedResult = OcrContextReader.evaluateText(
            rawText = "a".repeat(48) + "!",
            condition = OcrCondition(
                roi = dummyRoi,
                operator = ComparisonOp.REGEX,
                regexPattern = "(a+)+$"
            )
        )
        val nestedElapsed = System.currentTimeMillis() - startNested
        assertFalse(nestedResult.passed)
        assertTrue("Nested quantifier guard took ${nestedElapsed}ms", nestedElapsed < 200L)

        // Overlapping alternation bypasses simple nested-quantifier syntax check, so timeout must stop it.
        val startAlt = System.currentTimeMillis()
        val altResult = OcrContextReader.evaluateText(
            rawText = "a".repeat(40) + "!",
            condition = OcrCondition(
                roi = dummyRoi,
                operator = ComparisonOp.REGEX,
                regexPattern = "(a|aa)+$"
            )
        )
        val altElapsed = System.currentTimeMillis() - startAlt
        assertFalse(altResult.passed)
        assertTrue("Timeout guard took ${altElapsed}ms", altElapsed < 350L)

        // Oversized pattern rejected.
        val oversized = OcrContextReader.evaluateText(
            rawText = "Ready 42",
            condition = OcrCondition(
                roi = dummyRoi,
                operator = ComparisonOp.REGEX,
                regexPattern = "a".repeat(129)
            )
        )
        assertFalse(oversized.passed)

        // Legitimate short regex still works cleanly.
        val valid = OcrContextReader.evaluateText(
            rawText = "Wave Ready 12",
            condition = OcrCondition(
                roi = dummyRoi,
                operator = ComparisonOp.REGEX,
                regexPattern = "(?i)ready\\s+\\d+"
            )
        )
        assertTrue(valid.passed)
    }

    @Test
    fun orbDeserialization_rejectsOversizedOrMalformedHeadersBeforeNativeAllocation() {
        val matcher = OrbFeatureMatcher()

        // Oversized Base64 (> 65_536 chars)
        assertNull(matcher.deserializeDescriptors("A".repeat(65_537)))

        // Malformed Base64
        assertNull(matcher.deserializeDescriptors("%%%not_base64%%%"))

        // Invalid dimensions encoded cleanly (no native Mat invocation happens before validation)
        fun encodeHeader(rows: Int, cols: Int, payloadBytes: Int): String {
            val buf = ByteBuffer.allocate(8 + payloadBytes).order(ByteOrder.BIG_ENDIAN)
            buf.putInt(rows)
            buf.putInt(cols)
            return Base64.getEncoder().encodeToString(buf.array())
        }

        // Huge row count (> 500)
        assertNull(matcher.deserializeDescriptors(encodeHeader(rows = 10_000, cols = 32, payloadBytes = 32)))
        // Zero / negative rows
        assertNull(matcher.deserializeDescriptors(encodeHeader(rows = 0, cols = 32, payloadBytes = 0)))
        assertNull(matcher.deserializeDescriptors(encodeHeader(rows = -1, cols = 32, payloadBytes = 32)))
        // Wrong ORB descriptor column width (!= 32)
        assertNull(matcher.deserializeDescriptors(encodeHeader(rows = 2, cols = 16, payloadBytes = 32)))
    }

    @Test
    fun repository_enforcesStrictIdsTemplateContainmentAndFullWipe() = runTest {
        val dir = tempFolder.newFolder("profiles_hardening")
        val repo = AdaptiveProfileRepository(dir)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        // Path traversal / invalid IDs rejected
        val invalidIds = listOf("", " ", "../escape", "a/b", "a\\b", "id with spaces", "a".repeat(65))
        for (bad in invalidIds) {
            val failed = runCatching { repo.saveTemplatePatch(bad, "anchor_1", pngBytes) }.isFailure
            assertTrue("Expected failure for invalid id '$bad'", failed)
        }

        // Unsafe template paths rejected
        assertNull(AdaptiveProfileRepository.resolveSafeTemplateFile(dir, "../secret.png"))
        assertNull(AdaptiveProfileRepository.resolveSafeTemplateFile(dir, "templates/../../secret.png"))
        assertNull(AdaptiveProfileRepository.resolveSafeTemplateFile(dir, "templates\\a\\b.png"))
        assertNull(AdaptiveProfileRepository.resolveSafeTemplateFile(dir, "/data/local/tmp/x.png"))
        assertNull(AdaptiveProfileRepository.resolveSafeTemplateFile(dir, "templates/p1/a1.txt"))
        assertNotNull(
            AdaptiveProfileRepository.resolveSafeTemplateFile(dir, "templates/profile_1/state_1_anchor_1.png")
        )

        // Oversized JSON (> 4 MiB) ignored on loadProfile
        val hugeFile = File(dir, "too_large.json")
        hugeFile.outputStream().use { out ->
            val chunk = ByteArray(1024 * 1024) { ' '.code.toByte() }
            repeat(5) { out.write(chunk) }
        }
        assertNull(repo.loadProfile("too_large"))

        // Save valid compiled profile and verify deleteAllProfiles wipes JSONs & templates
        val compiled: AdaptiveMacroProfile = ProfileCompiler.compile(
            name = "Hardening Test",
            targetPackage = "com.example.game",
            interactions = listOf(
                RecordedInteraction(
                    timestampMs = 1000L,
                    rawX = 100f,
                    rawY = 200f,
                    screenWidth = 1080,
                    screenHeight = 1920,
                    patchPHash = 0x1111L,
                    orbDescriptorsBase64 = "ZGVzYw==",
                    orbKeypointCount = 5,
                    globalPHash = 0x2222L,
                    templatePatchPngBytes = pngBytes
                )
            ),
            existingProfileId = "profile_wipe_test",
            templateWriter = { profileId, anchorId, bytes ->
                repo.saveTemplatePatch(profileId, anchorId, bytes)
            }
        )
        repo.saveProfile(compiled)
        assertEquals(1, repo.listProfiles().size)

        val deletedCount = repo.deleteAllProfiles()
        assertEquals(2, deletedCount)
        assertFalse(hugeFile.exists())
        assertTrue(repo.listProfiles().isEmpty())
        assertFalse(File(dir, "templates").exists())
    }
}
