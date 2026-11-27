package com.adaptivemacro.vision

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.util.Locale

enum class HardwareTier {
    EMULATOR_X86,
    MID_RANGE_ARM64,
    FLAGSHIP_ARM64
}

enum class LiteRtDelegatePreference {
    XNNPACK_CPU,
    GPU_FP16_WITH_XNNPACK_FALLBACK
}

/**
 * Hardware-tiered runtime configuration classifying the host device into
 * [HardwareTier.EMULATOR_X86], [HardwareTier.MID_RANGE_ARM64], or [HardwareTier.FLAGSHIP_ARM64].
 */
data class DeviceCapabilityProfile(
    val tier: HardwareTier,
    val delegatePreference: LiteRtDelegatePreference,
    val cpuThreads: Int,
    val idleFps: Float,
    val activeBurstFps: Float,
    val workingShortEdgePx: Int,
    val tier0ChangeGateEnabled: Boolean,
    val tier1TemplateEnabled: Boolean,
    val tier2StateTransitionOnly: Boolean,
    val highPrecisionHudVerification: Boolean,
    val totalRamGb: Double,
    val cpuCores: Int,
    val supportedAbis: List<String>
) {

    fun toLogSummary(): String {
        val ramStr = String.format(Locale.US, "%.1f", totalRamGb)
        return "tier=$tier delegate=$delegatePreference threads=$cpuThreads " +
            "fps=${idleFps}/${activeBurstFps} shortEdge=${workingShortEdgePx}px " +
            "tier2TransitionOnly=$tier2StateTransitionOnly highPrecisionHud=$highPrecisionHudVerification " +
            "ram=${ramStr}GB cores=$cpuCores abis=$supportedAbis"
    }

    companion object {
        private const val TAG = "DeviceCapabilityProfile"
        const val FLAGSHIP_RAM_THRESHOLD_BYTES = 10_000_000_000L
        const val FLAGSHIP_MIN_CPU_CORES = 8
        const val DEFAULT_CPU_THREADS = 4

        /**
         * Pure deterministic classifier used both at runtime and in JVM unit tests.
         */
        fun classify(
            isEmulatorOrX86: Boolean,
            totalRamBytes: Long,
            cpuCores: Int,
            supportedAbis: List<String>
        ): DeviceCapabilityProfile {
            val safeRamBytes = totalRamBytes.coerceAtLeast(0L)
            val safeCores = cpuCores.coerceAtLeast(1)
            val ramGb = safeRamBytes.toDouble() / 1_073_741_824.0

            return when {
                isEmulatorOrX86 -> DeviceCapabilityProfile(
                    tier = HardwareTier.EMULATOR_X86,
                    delegatePreference = LiteRtDelegatePreference.XNNPACK_CPU,
                    cpuThreads = DEFAULT_CPU_THREADS,
                    idleFps = 2f,
                    activeBurstFps = 4f,
                    workingShortEdgePx = 540,
                    tier0ChangeGateEnabled = true,
                    tier1TemplateEnabled = true,
                    tier2StateTransitionOnly = true,
                    highPrecisionHudVerification = false,
                    totalRamGb = ramGb,
                    cpuCores = safeCores,
                    supportedAbis = supportedAbis
                )

                safeRamBytes >= FLAGSHIP_RAM_THRESHOLD_BYTES && safeCores >= FLAGSHIP_MIN_CPU_CORES ->
                    DeviceCapabilityProfile(
                        tier = HardwareTier.FLAGSHIP_ARM64,
                        delegatePreference = LiteRtDelegatePreference.GPU_FP16_WITH_XNNPACK_FALLBACK,
                        cpuThreads = DEFAULT_CPU_THREADS,
                        idleFps = 3f,
                        activeBurstFps = 10f,
                        workingShortEdgePx = 720,
                        tier0ChangeGateEnabled = true,
                        tier1TemplateEnabled = true,
                        tier2StateTransitionOnly = false,
                        highPrecisionHudVerification = true,
                        totalRamGb = ramGb,
                        cpuCores = safeCores,
                        supportedAbis = supportedAbis
                    )

                else -> DeviceCapabilityProfile(
                    tier = HardwareTier.MID_RANGE_ARM64,
                    delegatePreference = LiteRtDelegatePreference.XNNPACK_CPU,
                    cpuThreads = DEFAULT_CPU_THREADS,
                    idleFps = 3f,
                    activeBurstFps = 6f,
                    workingShortEdgePx = 720,
                    tier0ChangeGateEnabled = true,
                    tier1TemplateEnabled = true,
                    tier2StateTransitionOnly = true,
                    highPrecisionHudVerification = false,
                    totalRamGb = ramGb,
                    cpuCores = safeCores,
                    supportedAbis = supportedAbis
                )
            }
        }

        /**
         * Parses Linux `/sys/devices/system/cpu/possible` specs such as `"0-7"`, `"0-3,4-7"`,
         * or `"0"` into total physical/logical CPU count so hotplug-parked cores on flagship
         * SoCs do not cause misclassification while idle/dozing.
         */
        internal fun parsePossibleCpuCount(spec: String?): Int? {
            val trimmed = spec?.trim().orEmpty()
            if (trimmed.isEmpty()) return null
            var total = 0
            for (token in trimmed.split(',')) {
                val part = token.trim()
                if (part.isEmpty()) return null
                val dashIdx = part.indexOf('-')
                if (dashIdx < 0) {
                    val single = part.toIntOrNull() ?: return null
                    if (single < 0) return null
                    total += 1
                } else {
                    val start = part.substring(0, dashIdx).trim().toIntOrNull() ?: return null
                    val end = part.substring(dashIdx + 1).trim().toIntOrNull() ?: return null
                    if (start < 0 || end < start) return null
                    total += (end - start + 1)
                }
            }
            return total.takeIf { it > 0 }
        }

        fun detect(context: Context): DeviceCapabilityProfile {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            val totalRamBytes = runCatching {
                am?.getMemoryInfo(memInfo)
                memInfo.totalMem
            }.getOrDefault(0L)

            val onlineCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
            val possibleCores = runCatching {
                parsePossibleCpuCount(File("/sys/devices/system/cpu/possible").readText())
            }.getOrNull() ?: 1
            val cpuCores = maxOf(onlineCores, possibleCores)
            val abis = runCatching { Build.SUPPORTED_ABIS?.toList().orEmpty() }.getOrDefault(emptyList())
            val profile = classify(
                isEmulatorOrX86 = DeviceEnvironment.isEmulatorOrX86(),
                totalRamBytes = totalRamBytes,
                cpuCores = cpuCores,
                supportedAbis = abis
            )
            Log.i(TAG, profile.toLogSummary())
            return profile
        }
    }
}
