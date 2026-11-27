package com.adaptivemacro.vision

import com.adaptivemacro.accessibility.GestureHumanizer
import com.adaptivemacro.capture.ScreenCaptureManager
import com.adaptivemacro.model.ActionPayload
import com.adaptivemacro.model.GestureType
import com.adaptivemacro.model.NormalizedRect
import com.adaptivemacro.model.PixelBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HardwareTierAndVisionTest {

    @Test
    fun deviceCapabilityProfile_classifiesAllThreeHardwareTiers() {
        val emulator = DeviceCapabilityProfile.classify(
            isEmulatorOrX86 = true,
            totalRamBytes = 6L * 1024L * 1024L * 1024L,
            cpuCores = 6,
            supportedAbis = listOf("x86_64", "x86")
        )
        assertEquals(HardwareTier.EMULATOR_X86, emulator.tier)
        assertEquals(LiteRtDelegatePreference.XNNPACK_CPU, emulator.delegatePreference)
        assertEquals(4, emulator.cpuThreads)
        assertEquals(2f, emulator.idleFps)
        assertEquals(4f, emulator.activeBurstFps)
        assertEquals(540, emulator.workingShortEdgePx)
        assertTrue(emulator.tier0ChangeGateEnabled)
        assertTrue(emulator.tier2StateTransitionOnly)
        assertFalse(emulator.highPrecisionHudVerification)

        val midRange = DeviceCapabilityProfile.classify(
            isEmulatorOrX86 = false,
            totalRamBytes = 8L * 1024L * 1024L * 1024L,
            cpuCores = 8,
            supportedAbis = listOf("arm64-v8a")
        )
        assertEquals(HardwareTier.MID_RANGE_ARM64, midRange.tier)
        assertEquals(LiteRtDelegatePreference.XNNPACK_CPU, midRange.delegatePreference)
        assertEquals(3f, midRange.idleFps)
        assertEquals(6f, midRange.activeBurstFps)
        assertEquals(720, midRange.workingShortEdgePx)
        assertTrue(midRange.tier2StateTransitionOnly)

        val flagship = DeviceCapabilityProfile.classify(
            isEmulatorOrX86 = false,
            totalRamBytes = 12L * 1024L * 1024L * 1024L,
            cpuCores = 8,
            supportedAbis = listOf("arm64-v8a")
        )
        assertEquals(HardwareTier.FLAGSHIP_ARM64, flagship.tier)
        assertEquals(LiteRtDelegatePreference.GPU_FP16_WITH_XNNPACK_FALLBACK, flagship.delegatePreference)
        assertEquals(3f, flagship.idleFps)
        assertEquals(10f, flagship.activeBurstFps)
        assertEquals(720, flagship.workingShortEdgePx)
        assertFalse(flagship.tier2StateTransitionOnly)
        assertTrue(flagship.highPrecisionHudVerification)
    }

    @Test
    fun parsePossibleCpuCount_handlesLinuxCpuRangeFormatsSafely() {
        assertEquals(8, DeviceCapabilityProfile.parsePossibleCpuCount("0-7"))
        assertEquals(8, DeviceCapabilityProfile.parsePossibleCpuCount("0-3,4-7\n"))
        assertEquals(1, DeviceCapabilityProfile.parsePossibleCpuCount("0"))
        assertNull(DeviceCapabilityProfile.parsePossibleCpuCount(""))
        assertNull(DeviceCapabilityProfile.parsePossibleCpuCount("7-0"))
        assertNull(DeviceCapabilityProfile.parsePossibleCpuCount("abc"))
    }

    @Test
    fun gpuCrashSentinel_blacklistsAfterSimulatedNativeCrashAndAllowsAfterSuccess() {
        val store = InMemorySentinelStore()
        val sentinel = GpuDelegateCrashSentinel(store)

        // First boot: allowed.
        assertTrue(sentinel.shouldAttemptGpu())
        sentinel.markGpuAttemptStarted()
        assertTrue(store.getBoolean(GpuDelegateCrashSentinel.KEY_GPU_INIT_IN_PROGRESS, false))

        // Clean first inference clears dirty guard -> next launch still allows GPU.
        sentinel.markGpuInferenceSucceeded()
        assertFalse(store.getBoolean(GpuDelegateCrashSentinel.KEY_GPU_INIT_IN_PROGRESS, false))
        assertTrue(sentinel.shouldAttemptGpu())

        // Simulated process crash during GpuDelegate() before inference succeeds:
        sentinel.markGpuAttemptStarted()
        val nextSessionSentinel = GpuDelegateCrashSentinel(store)
        assertFalse(nextSessionSentinel.shouldAttemptGpu())
        assertTrue(store.getBoolean(GpuDelegateCrashSentinel.KEY_GPU_BLACKLISTED, false))
        assertFalse(nextSessionSentinel.shouldAttemptGpu())
        assertEquals(
            "Tripped (XNNPACK Fallback)",
            nextSessionSentinel.statusLabel(LiteRtDelegatePreference.GPU_FP16_WITH_XNNPACK_FALLBACK)
        )

        val cleanStore = InMemorySentinelStore()
        val cleanSentinel = GpuDelegateCrashSentinel(cleanStore)
        assertEquals(
            "CPU-Locked (Standby)",
            cleanSentinel.statusLabel(LiteRtDelegatePreference.XNNPACK_CPU)
        )
        assertEquals(
            "Armed (Healthy)",
            cleanSentinel.statusLabel(LiteRtDelegatePreference.GPU_FP16_WITH_XNNPACK_FALLBACK)
        )
        cleanSentinel.markGpuAttemptStarted()
        assertEquals(
            "Guarding GPU Init",
            cleanSentinel.statusLabel(LiteRtDelegatePreference.GPU_FP16_WITH_XNNPACK_FALLBACK)
        )
    }

    @Test
    fun normalizedCoordinates_mapCleanlyAcross16By9And20By9AspectRatios() {
        val anchorRect = NormalizedRect(left = 0.25f, top = 0.40f, right = 0.35f, bottom = 0.55f)

        val bounds16x9 = anchorRect.toPixelBounds(1920, 1080)
        val bounds20x9 = anchorRect.toPixelBounds(2400, 1080)

        assertEquals(480f, bounds16x9.left, 0.5f)
        assertEquals(432f, bounds16x9.top, 0.5f)
        assertEquals(672f, bounds16x9.right, 0.5f)
        assertEquals(594f, bounds16x9.bottom, 0.5f)

        assertEquals(600f, bounds20x9.left, 0.5f)
        assertEquals(432f, bounds20x9.top, 0.5f)
        assertEquals(840f, bounds20x9.right, 0.5f)
        assertEquals(594f, bounds20x9.bottom, 0.5f)

        repeat(200) {
            val pt16 = GestureHumanizer.sampleTapCoordinates(
                bounds16x9.left, bounds16x9.top, bounds16x9.right, bounds16x9.bottom, 0.15f
            )
            assertPointInsideBounds(pt16.x, pt16.y, bounds16x9)
            val pt20 = GestureHumanizer.sampleTapCoordinates(
                bounds20x9.left, bounds20x9.top, bounds20x9.right, bounds20x9.bottom, 0.15f
            )
            assertPointInsideBounds(pt20.x, pt20.y, bounds20x9)
        }

        // Verify short-edge downscaling preserves both 16:9 and 20:9 aspect ratios with even dims.
        assertEquals(960 to 540, ScreenCaptureManager.computeDownscaledByShortEdge(1920, 1080, 540))
        assertEquals(1200 to 540, ScreenCaptureManager.computeDownscaledByShortEdge(2400, 1080, 540))
    }

    @Test
    fun gestureHumanizer_enforcesTapVariance50To110MsAndSettle350To600Ms() {
        val payload = ActionPayload(
            gestureType = GestureType.TAP,
            tapDurationMeanMs = 68L,
            tapDurationStdDevMs = 18L
        )
        repeat(200) {
            val pressMs = GestureHumanizer.sampleGestureDurationMs(payload)
            assertTrue("Expected tap duration in 50..110ms, got $pressMs", pressMs in 50L..110L)

            val settleMs = GestureHumanizer.samplePostTapSettleWindowMs()
            assertTrue("Expected settle window in 350..600ms, got $settleMs", settleMs in 350L..600L)
        }
    }

    @Test
    fun dHash_detectsChangeDeterministically() {
        val gradientA = IntArray(9 * 8) { idx -> (idx % 9) * 28 }
        val gradientSame = IntArray(9 * 8) { idx -> (idx % 9) * 28 + 3 }
        val inverted = IntArray(9 * 8) { idx -> (8 - (idx % 9)) * 28 }

        val hashA = PerceptualHash.computeDHashFromGray9x8(gradientA)
        val hashSame = PerceptualHash.computeDHashFromGray9x8(gradientSame)
        val hashInverted = PerceptualHash.computeDHashFromGray9x8(inverted)

        assertEquals(hashA, hashSame)
        assertNotEquals(hashA, hashInverted)
        assertTrue(PerceptualHash.hammingDistance(hashA, hashInverted) > 32)
    }

    private fun assertPointInsideBounds(x: Float, y: Float, bounds: PixelBounds) {
        assertTrue("x=$x outside [${bounds.left}, ${bounds.right}]", x in bounds.left..bounds.right)
        assertTrue("y=$y outside [${bounds.top}, ${bounds.bottom}]", y in bounds.top..bounds.bottom)
    }

    private class InMemorySentinelStore : SentinelStore {
        private val map = mutableMapOf<String, Boolean>()
        override fun getBoolean(key: String, defaultValue: Boolean): Boolean = map[key] ?: defaultValue
        override fun putBooleanSync(key: String, value: Boolean): Boolean {
            map[key] = value
            return true
        }
    }
}
