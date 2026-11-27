package com.adaptivemacro.repository

import com.adaptivemacro.model.ActionPayload
import com.adaptivemacro.model.ComparisonOp
import com.adaptivemacro.model.GestureType
import com.adaptivemacro.model.NormalizedPoint
import com.adaptivemacro.model.NormalizedRect
import com.adaptivemacro.model.OcrCondition
import com.adaptivemacro.model.RecordedInteraction
import com.adaptivemacro.model.Resolution
import com.adaptivemacro.model.TargetAnchor
import com.adaptivemacro.model.TriggerConditions
import com.adaptivemacro.model.WatchdogAction
import com.adaptivemacro.model.WatchdogConfig
import kotlin.math.abs
import kotlin.math.sqrt
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ProfileCompilerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun compile_emptyInteractions_returnsValidEmptyProfile() {
        val profile = ProfileCompiler.compile(
            name = "Empty Macro",
            targetPackage = "com.example.game",
            interactions = emptyList(),
            existingProfileId = "custom-id-123"
        )

        assertEquals("custom-id-123", profile.profileId)
        assertEquals("Empty Macro", profile.name)
        assertEquals("com.example.game", profile.targetPackage)
        assertEquals(Resolution(0, 0), profile.captureResolution)
        assertTrue(profile.states.isEmpty())
        assertTrue(profile.transitions.isEmpty())
    }

    @Test
    fun compile_groupsInteractionsIntoStatesByGlobalPHashThreshold() {
        val baseHash = 0x0000_0000_0000_0000L
        val withinThresholdHash = 0b11111_11111L // 10 bits differ -> same state
        val beyondThresholdHash = 0b11111_11111_1L // 11 bits differ -> new state

        val interactions = listOf(
            interaction(ts = 1000L, rawX = 200f, rawY = 400f, globalPHash = baseHash, patchPHash = 0x1111L),
            interaction(ts = 1500L, rawX = 205f, rawY = 405f, globalPHash = withinThresholdHash, patchPHash = 0x1111L),
            interaction(ts = 2500L, rawX = 800f, rawY = 1200f, globalPHash = beyondThresholdHash, patchPHash = 0x2222L)
        )

        val profile = ProfileCompiler.compile(
            name = "State Clustering",
            targetPackage = "com.example.game",
            interactions = interactions
        )

        assertEquals(2, profile.states.size)
        assertEquals(Resolution(1080, 1920), profile.captureResolution)
        assertEquals("state_1", profile.states[0].stateId)
        assertEquals("state_2", profile.states[1].stateId)
        assertEquals(1, profile.states[0].targetAnchors.size)
        assertEquals(1, profile.states[1].targetAnchors.size)
    }

    @Test
    fun compile_deduplicatesTapsComputesUnionBoundsRepresentativeAndInterTapDelay() {
        val globalHash = 0x1234_5678_9ABC_DEF0L
        val basePatchHash = 0x0F0F_0F0F_0F0F_0F0FL
        val closePatchHash = basePatchHash xor 0xFFL // 8 bits differ (within <= 8 threshold)

        // Screen: 1000 x 2000; patchSizePx = 100 -> halfPatch = (0.05, 0.025)
        // Tap 1 center: (500, 1000) -> norm (0.50, 0.50), box [0.45, 0.475, 0.55, 0.525]
        // Tap 2 center: (530, 1020) -> norm (0.53, 0.51), dist ~ 0.0316 <= 0.08, box [0.48, 0.485, 0.58, 0.535]
        // Merged box: [0.45, 0.475, 0.58, 0.535]
        val interactions = listOf(
            RecordedInteraction(
                timestampMs = 1000L,
                rawX = 500f,
                rawY = 1000f,
                screenWidth = 1000,
                screenHeight = 2000,
                patchPHash = basePatchHash,
                orbDescriptorsBase64 = "low_orb",
                orbKeypointCount = 12,
                globalPHash = globalHash,
                semanticEmbedding = listOf(1f, 0f, 0f),
                patchSizePx = 100
            ),
            RecordedInteraction(
                timestampMs = 1600L,
                rawX = 530f,
                rawY = 1020f,
                screenWidth = 1000,
                screenHeight = 2000,
                patchPHash = closePatchHash,
                orbDescriptorsBase64 = "high_orb",
                orbKeypointCount = 48,
                globalPHash = globalHash,
                semanticEmbedding = listOf(0f, 1f, 0f),
                patchSizePx = 100
            ),
            // Next interaction at t=2600ms gives outgoing delays: 600ms (1600-1000) and 1000ms (2600-1600), avg = 800ms
            RecordedInteraction(
                timestampMs = 2600L,
                rawX = 200f,
                rawY = 300f,
                screenWidth = 1000,
                screenHeight = 2000,
                patchPHash = 0x7777_7777_7777_7777L,
                orbDescriptorsBase64 = "other_orb",
                orbKeypointCount = 20,
                globalPHash = globalHash xor 0xFFFF_0000L, // new state
                semanticEmbedding = null,
                patchSizePx = 100
            )
        )

        val profile = ProfileCompiler.compile(
            name = "Deduplication",
            targetPackage = "com.example.game",
            interactions = interactions
        )

        assertEquals(2, profile.states.size)
        val anchor = profile.states[0].targetAnchors.single()
        assertEquals("high_orb", anchor.orbDescriptorsBase64)
        assertEquals(48, anchor.orbKeypointCount)
        assertEquals(closePatchHash, anchor.patchPHash)
        assertEquals(800L, anchor.actionPayload.postDelayMeanMs)
        assertEquals(0.15f, anchor.actionPayload.spatialJitterRatio, 1e-5f)

        // Merged normalized bounds check
        assertEquals(0.45f, anchor.normalizedBounds.left, 1e-4f)
        assertEquals(0.475f, anchor.normalizedBounds.top, 1e-4f)
        assertEquals(0.58f, anchor.normalizedBounds.right, 1e-4f)
        assertEquals(0.535f, anchor.normalizedBounds.bottom, 1e-4f)

        // Averaged & L2-normalized embedding: (0.5, 0.5, 0) -> (1/sqrt(2), 1/sqrt(2), 0)
        val emb = anchor.semanticEmbedding
        assertNotNull(emb)
        val invSqrt2 = (1.0 / sqrt(2.0)).toFloat()
        assertEquals(3, emb!!.size)
        assertTrue(abs(emb[0] - invSqrt2) < 1e-4f)
        assertTrue(abs(emb[1] - invSqrt2) < 1e-4f)
        assertTrue(abs(emb[2]) < 1e-4f)
    }

    @Test
    fun compile_separatesAnchorsWhenPatchHashOrSpatialDistanceExceedsThreshold() {
        val globalHash = 0x1010_1010_1010_1010L
        val basePatch = 0x0000_0000_0000_0000L

        val interactions = listOf(
            // Anchor 1 at (500, 500)
            interaction(ts = 100L, rawX = 500f, rawY = 500f, globalPHash = globalHash, patchPHash = basePatch),
            // Same location (500, 500), but 9 bits different in patch pHash -> separate anchor
            interaction(ts = 300L, rawX = 500f, rawY = 500f, globalPHash = globalHash, patchPHash = 0b1_1111_1111L),
            // Same patch pHash as Anchor 1, but > 0.08 normalized distance away (500 + 100 = 600 on 1000w -> 0.10) -> separate anchor
            interaction(ts = 500L, rawX = 600f, rawY = 500f, screenW = 1000, screenH = 1000, globalPHash = globalHash, patchPHash = basePatch)
        )

        val profile = ProfileCompiler.compile(
            name = "Anchor Separation",
            targetPackage = "com.example.game",
            interactions = interactions
        )

        assertEquals(1, profile.states.size)
        assertEquals(3, profile.states[0].targetAnchors.size)
    }

    @Test
    fun compile_buildsSequentialTransitionGraphEvenWithUnsortedInput() {
        val stateAHash = 0x0000_0000_0000_0001L
        val stateBHash = 0xFFFF_FFFF_0000_0001uL.toLong() // 32 bits diff

        // Sequence chronologically:
        // t=1000 (State A, anchor 1) -> t=1400 (State B, anchor 1) [400ms]
        // t=2000 (State B, anchor 1) -> t=2500 (State A, anchor 1) [500ms]
        // t=2500 (State A, anchor 1) -> t=3100 (State B, anchor 1) [600ms]
        // Pass unsorted to verify chronological sorting inside compile().
        val interactions = listOf(
            interaction(ts = 3100L, rawX = 700f, rawY = 800f, globalPHash = stateBHash, patchPHash = 0xBBBB),
            interaction(ts = 1400L, rawX = 702f, rawY = 801f, globalPHash = stateBHash, patchPHash = 0xBBBB),
            interaction(ts = 2500L, rawX = 301f, rawY = 402f, globalPHash = stateAHash, patchPHash = 0xAAAA),
            interaction(ts = 1000L, rawX = 300f, rawY = 400f, globalPHash = stateAHash, patchPHash = 0xAAAA),
            interaction(ts = 2000L, rawX = 701f, rawY = 799f, globalPHash = stateBHash, patchPHash = 0xBBBB)
        )

        val profile = ProfileCompiler.compile(
            name = "Transitions",
            targetPackage = "com.example.game",
            interactions = interactions
        )

        assertEquals(2, profile.states.size)
        val aToB = profile.transitions.find { it.fromStateId == "state_1" && it.toStateId == "state_2" }
        assertNotNull(aToB)
        assertEquals("state_1_anchor_1", aToB!!.viaAnchorId)
        assertEquals(2, aToB.observedCount)
        assertEquals(500L, aToB.avgTransitionMs) // (400 + 600) / 2

        val bSelf = profile.transitions.find { it.fromStateId == "state_2" && it.toStateId == "state_2" }
        assertNotNull(bSelf)
        assertEquals(1, bSelf!!.observedCount)
        assertEquals(600L, bSelf.avgTransitionMs)

        val bToA = profile.transitions.find { it.fromStateId == "state_2" && it.toStateId == "state_1" }
        assertNotNull(bToA)
        assertEquals(1, bToA!!.observedCount)
        assertEquals(500L, bToA.avgTransitionMs)
    }

    @Test
    fun repository_saveLoadListDeleteAndJsonRoundTrip() = runTest {
        val dir = tempFolder.newFolder("profiles")
        val repo = AdaptiveProfileRepository(dir)

        val compiled = ProfileCompiler.compile(
            name = "Battle Farm",
            targetPackage = "com.example.rpg",
            interactions = listOf(
                interaction(ts = 1000L, rawX = 540f, rawY = 960f, globalPHash = 0x1111L, patchPHash = 0x2222L),
                interaction(ts = 1750L, rawX = 200f, rawY = 300f, globalPHash = 0xFFFF_1111L, patchPHash = 0x3333L)
            ),
            existingProfileId = "profile-alpha"
        ).copy(
            createdAtEpochMs = 100L,
            updatedAtEpochMs = 200L,
            watchdogConfig = WatchdogConfig(
                staticTimeoutMs = 20_000L,
                staticHammingThreshold = 4,
                action = WatchdogAction.PRESS_BACK
            ),
            fallbackDismissAnchor = TargetAnchor(
                anchorId = "fallback_close",
                label = "Close Popup",
                normalizedBounds = NormalizedRect(0.85f, 0.05f, 0.95f, 0.12f),
                patchPHash = 0x9999L,
                orbDescriptorsBase64 = "ZmFsbGJhY2s=",
                orbKeypointCount = 15,
                triggerConditions = TriggerConditions(
                    minVisualConfidence = 0.90f,
                    ocrCondition = OcrCondition(
                        roi = NormalizedRect(0.1f, 0.2f, 0.4f, 0.3f),
                        operator = ComparisonOp.GTE,
                        numericThreshold = 100.0
                    ),
                    cooldownMs = 2500L,
                    maxConsecutiveFires = 3
                ),
                actionPayload = ActionPayload(
                    gestureType = GestureType.SWIPE,
                    swipeTarget = NormalizedPoint(0.5f, 0.8f)
                ),
                priority = 10
            )
        )

        val newerProfile = compiled.copy(
            profileId = "profile-beta",
            name = "Daily Quest",
            updatedAtEpochMs = 500L
        )

        repo.saveProfile(compiled)
        repo.saveProfile(newerProfile)

        // JSON round-trip check
        val json = repo.toJson(compiled)
        val parsed = repo.fromJson(json)
        assertEquals(compiled, parsed)

        // Load by ID
        val loaded = repo.loadProfile("profile-alpha")
        assertEquals(compiled, loaded)
        assertNull(repo.loadProfile("does-not-exist"))
        assertNull(repo.loadProfile("../escape"))

        // List sorted by updatedAtEpochMs descending
        val listed = repo.listProfiles()
        assertEquals(listOf("profile-beta", "profile-alpha"), listed.map { it.profileId })

        // Atomic overwrite update
        val updatedAlpha = compiled.copy(name = "Battle Farm v2", version = 2, updatedAtEpochMs = 900L)
        repo.saveProfile(updatedAlpha)
        assertEquals(updatedAlpha, repo.loadProfile("profile-alpha"))
        assertEquals(listOf("profile-alpha", "profile-beta"), repo.listProfiles().map { it.profileId })

        // Delete
        assertTrue(repo.deleteProfile("profile-alpha"))
        assertFalse(repo.deleteProfile("profile-alpha"))
        assertNull(repo.loadProfile("profile-alpha"))
        assertEquals(listOf("profile-beta"), repo.listProfiles().map { it.profileId })
    }

    @Test
    fun templatePatchPersistence_savesResolvesAndDeletesRecursivelyWithProfile() = runTest {
        val dir = tempFolder.newFolder("profiles_templates")
        val repo = AdaptiveProfileRepository(dir)
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

        val compiled = ProfileCompiler.compile(
            name = "Template Profile",
            targetPackage = "com.example.game",
            interactions = listOf(
                RecordedInteraction(
                    timestampMs = 1000L,
                    rawX = 540f,
                    rawY = 960f,
                    screenWidth = 1080,
                    screenHeight = 1920,
                    patchPHash = 0x1111L,
                    orbDescriptorsBase64 = "ZGVzYw==",
                    orbKeypointCount = 5,
                    globalPHash = 0x2222L,
                    templatePatchPngBytes = pngBytes,
                    templateReferenceWidthPx = 720,
                    templateReferenceHeightPx = 1280
                )
            ),
            existingProfileId = "profile-tpl",
            templateWriter = { profileId, anchorId, bytes ->
                repo.saveTemplatePatch(profileId, anchorId, bytes)
            }
        )

        repo.saveProfile(compiled)

        val anchor = compiled.states.single().targetAnchors.single()
        assertEquals("templates/profile-tpl/state_1_anchor_1.png", anchor.templatePatchPath)
        assertEquals(720, anchor.templateReferenceWidthPx)
        assertEquals(1280, anchor.templateReferenceHeightPx)
        assertEquals(0.15f, anchor.actionPayload.spatialJitterRatio, 1e-5f)

        val resolvedFile = repo.resolveTemplateFile(anchor.templatePatchPath!!)
        assertTrue(resolvedFile.exists())
        assertArrayEquals(pngBytes, resolvedFile.readBytes())

        // Verify JSON round-trip preserves template metadata and spatialJitterRatio
        val reloaded = repo.loadProfile("profile-tpl")
        assertEquals(compiled, reloaded)

        // Delete profile must also remove templates/profile-tpl recursively
        assertTrue(repo.deleteProfile("profile-tpl"))
        assertFalse(resolvedFile.exists())
        assertFalse(resolvedFile.parentFile!!.exists())
    }

    @Test
    fun recordedInteraction_equalsAndHashCodeUseTemplateBytesContent() {
        val a = RecordedInteraction(
            timestampMs = 100L,
            rawX = 10f,
            rawY = 20f,
            screenWidth = 1080,
            screenHeight = 1920,
            patchPHash = 1L,
            orbDescriptorsBase64 = "abc",
            orbKeypointCount = 3,
            globalPHash = 2L,
            templatePatchPngBytes = byteArrayOf(1, 2, 3)
        )
        val b = a.copy(templatePatchPngBytes = byteArrayOf(1, 2, 3))
        val c = a.copy(templatePatchPngBytes = byteArrayOf(1, 2, 4))

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test
    fun compile_persistsAveragedStateEmbeddingCustomLabelsAndInputOrder() {
        val stateHash = 0x1111_2222_3333_4444L
        val interactions = listOf(
            RecordedInteraction(
                interactionId = "tap-late",
                timestampMs = 5000L,
                rawX = 200f,
                rawY = 300f,
                screenWidth = 1000,
                screenHeight = 2000,
                patchPHash = 0x1111L,
                orbDescriptorsBase64 = "abc",
                orbKeypointCount = 10,
                globalPHash = stateHash,
                semanticEmbedding = listOf(0f, 1f, 0f),
                stateEmbedding = listOf(1f, 0f, 0f),
                customLabel = "Confirm Dispatch",
                patchSizePx = 100
            ),
            RecordedInteraction(
                interactionId = "tap-early",
                timestampMs = 1000L,
                rawX = 700f,
                rawY = 1200f,
                screenWidth = 1000,
                screenHeight = 2000,
                patchPHash = 0xFFFF_0000L,
                orbDescriptorsBase64 = "def",
                orbKeypointCount = 12,
                globalPHash = stateHash,
                semanticEmbedding = listOf(1f, 0f, 0f),
                stateEmbedding = listOf(0f, 1f, 0f),
                customLabel = "Open Hangar",
                patchSizePx = 100
            )
        )

        val compiled = ProfileCompiler.compile(
            name = "Reviewed Session",
            targetPackage = "com.haugland.woa",
            interactions = interactions,
            preserveInputOrder = true
        )

        assertEquals(1, compiled.states.size)
        val state = compiled.states.single()
        val stateEmb = state.stateEmbedding
        assertNotNull(stateEmb)
        val invSqrt2 = (1.0 / sqrt(2.0)).toFloat()
        assertEquals(3, stateEmb!!.size)
        assertTrue(abs(stateEmb[0] - invSqrt2) < 1e-4f)
        assertTrue(abs(stateEmb[1] - invSqrt2) < 1e-4f)
        assertTrue(abs(stateEmb[2]) < 1e-4f)

        assertEquals(2, state.targetAnchors.size)
        assertEquals("Confirm Dispatch", state.targetAnchors[0].label)
        assertEquals("Open Hangar", state.targetAnchors[1].label)
        assertTrue(state.targetAnchors[0].priority > state.targetAnchors[1].priority)
    }

    private fun interaction(
        ts: Long,
        rawX: Float,
        rawY: Float,
        screenW: Int = 1080,
        screenH: Int = 1920,
        globalPHash: Long,
        patchPHash: Long
    ) = RecordedInteraction(
        timestampMs = ts,
        rawX = rawX,
        rawY = rawY,
        screenWidth = screenW,
        screenHeight = screenH,
        patchPHash = patchPHash,
        orbDescriptorsBase64 = "ZGVzYw==",
        orbKeypointCount = 24,
        globalPHash = globalPHash
    )
}
