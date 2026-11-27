package com.adaptivemacro.model

import android.graphics.RectF
import kotlinx.serialization.Serializable

@Serializable
data class Resolution(
    val width: Int,
    val height: Int
)

@Serializable
data class PixelBounds(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

@Serializable
data class NormalizedRect(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    /**
     * Converts normalized [0, 1] coordinates into clamped pixel-space [PixelBounds].
     */
    fun toPixelBounds(width: Int, height: Int): PixelBounds {
        val safeWidth = width.coerceAtLeast(0).toFloat()
        val safeHeight = height.coerceAtLeast(0).toFloat()
        val clampedLeft = left.coerceIn(0f, 1f)
        val clampedTop = top.coerceIn(0f, 1f)
        val clampedRight = right.coerceIn(clampedLeft, 1f)
        val clampedBottom = bottom.coerceIn(clampedTop, 1f)
        return PixelBounds(
            left = clampedLeft * safeWidth,
            top = clampedTop * safeHeight,
            right = clampedRight * safeWidth,
            bottom = clampedBottom * safeHeight
        )
    }

    /**
     * Converts normalized [0, 1] coordinates into pixel-space [RectF] bounds,
     * clamping coordinates safely to valid non-inverted bounds within the screen.
     */
    fun toScreenRect(width: Int, height: Int): RectF {
        val b = toPixelBounds(width, height)
        return RectF(b.left, b.top, b.right, b.bottom)
    }
}

@Serializable
data class NormalizedPoint(
    val x: Float,
    val y: Float
)

@Serializable
enum class ComparisonOp {
    GT,
    GTE,
    LT,
    LTE,
    EQ,
    CONTAINS,
    REGEX
}

@Serializable
enum class GestureType {
    TAP,
    LONG_PRESS,
    SWIPE
}

@Serializable
enum class WatchdogAction {
    PAUSE,
    PRESS_BACK,
    TRIGGER_FALLBACK_THEN_PAUSE
}

@Serializable
data class OcrCondition(
    val roi: NormalizedRect,
    val operator: ComparisonOp,
    val numericThreshold: Double? = null,
    val containsText: String? = null,
    val regexPattern: String? = null
)

@Serializable
data class TriggerConditions(
    val minVisualConfidence: Float = 0.85f,
    val ocrCondition: OcrCondition? = null,
    val cooldownMs: Long = 1000L,
    val maxConsecutiveFires: Int = 0
)

@Serializable
data class ActionPayload(
    val gestureType: GestureType = GestureType.TAP,
    val spatialJitterRatio: Float = 0.15f,
    val tapDurationMeanMs: Long = 68L,
    val tapDurationStdDevMs: Long = 18L,
    val postDelayMeanMs: Long = 450L,
    val postDelayStdDevMs: Long = 140L,
    val minPostDelayMs: Long = 120L,
    val swipeTarget: NormalizedPoint? = null
)

@Serializable
data class TargetAnchor(
    val anchorId: String,
    val label: String,
    val normalizedBounds: NormalizedRect,
    val patchPHash: Long,
    val orbDescriptorsBase64: String,
    val orbKeypointCount: Int,
    val semanticEmbedding: List<Float>? = null,
    val semanticLabel: String? = null,
    val templatePatchPath: String? = null,
    val templateReferenceWidthPx: Int = 0,
    val templateReferenceHeightPx: Int = 0,
    val triggerConditions: TriggerConditions = TriggerConditions(),
    val actionPayload: ActionPayload = ActionPayload(),
    val priority: Int = 0
)

@Serializable
data class ScreenStateNode(
    val stateId: String,
    val label: String,
    val globalPHash: Long,
    val globalPHashHammingThreshold: Int = 10,
    val stateEmbedding: List<Float>? = null,
    val targetAnchors: List<TargetAnchor>,
    val pollingIntervalMs: Long = 350L
)

@Serializable
data class StateTransition(
    val fromStateId: String,
    val viaAnchorId: String,
    val toStateId: String,
    val observedCount: Int,
    val avgTransitionMs: Long
)

@Serializable
data class WatchdogConfig(
    val staticTimeoutMs: Long = 15_000L,
    val staticHammingThreshold: Int = 3,
    val action: WatchdogAction = WatchdogAction.TRIGGER_FALLBACK_THEN_PAUSE
)

@Serializable
data class AdaptiveMacroProfile(
    val profileId: String,
    val name: String,
    val targetPackage: String,
    val version: Int = 1,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val captureResolution: Resolution,
    val states: List<ScreenStateNode>,
    val transitions: List<StateTransition>,
    val watchdogConfig: WatchdogConfig = WatchdogConfig(),
    val fallbackDismissAnchor: TargetAnchor? = null
)

data class RecordedInteraction(
    val interactionId: String = java.util.UUID.randomUUID().toString(),
    val timestampMs: Long,
    val rawX: Float,
    val rawY: Float,
    val screenWidth: Int,
    val screenHeight: Int,
    val patchPHash: Long,
    val orbDescriptorsBase64: String,
    val orbKeypointCount: Int,
    val globalPHash: Long,
    val semanticEmbedding: List<Float>? = null,
    val stateEmbedding: List<Float>? = null,
    val customLabel: String? = null,
    val patchSizePx: Int = 128,
    val templatePatchPngBytes: ByteArray? = null,
    val previewThumbnailPngBytes: ByteArray? = null,
    val templateReferenceWidthPx: Int = screenWidth,
    val templateReferenceHeightPx: Int = screenHeight
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false

        other as RecordedInteraction

        if (interactionId != other.interactionId) return false
        if (timestampMs != other.timestampMs) return false
        if (rawX != other.rawX) return false
        if (rawY != other.rawY) return false
        if (screenWidth != other.screenWidth) return false
        if (screenHeight != other.screenHeight) return false
        if (patchPHash != other.patchPHash) return false
        if (orbDescriptorsBase64 != other.orbDescriptorsBase64) return false
        if (orbKeypointCount != other.orbKeypointCount) return false
        if (globalPHash != other.globalPHash) return false
        if (semanticEmbedding != other.semanticEmbedding) return false
        if (stateEmbedding != other.stateEmbedding) return false
        if (customLabel != other.customLabel) return false
        if (patchSizePx != other.patchSizePx) return false
        if (templatePatchPngBytes != null) {
            if (other.templatePatchPngBytes == null) return false
            if (!templatePatchPngBytes.contentEquals(other.templatePatchPngBytes)) return false
        } else if (other.templatePatchPngBytes != null) return false
        if (previewThumbnailPngBytes != null) {
            if (other.previewThumbnailPngBytes == null) return false
            if (!previewThumbnailPngBytes.contentEquals(other.previewThumbnailPngBytes)) return false
        } else if (other.previewThumbnailPngBytes != null) return false
        if (templateReferenceWidthPx != other.templateReferenceWidthPx) return false
        if (templateReferenceHeightPx != other.templateReferenceHeightPx) return false

        return true
    }

    override fun hashCode(): Int {
        var result = interactionId.hashCode()
        result = 31 * result + timestampMs.hashCode()
        result = 31 * result + rawX.hashCode()
        result = 31 * result + rawY.hashCode()
        result = 31 * result + screenWidth
        result = 31 * result + screenHeight
        result = 31 * result + patchPHash.hashCode()
        result = 31 * result + orbDescriptorsBase64.hashCode()
        result = 31 * result + orbKeypointCount
        result = 31 * result + globalPHash.hashCode()
        result = 31 * result + (semanticEmbedding?.hashCode() ?: 0)
        result = 31 * result + (stateEmbedding?.hashCode() ?: 0)
        result = 31 * result + (customLabel?.hashCode() ?: 0)
        result = 31 * result + patchSizePx
        result = 31 * result + (templatePatchPngBytes?.contentHashCode() ?: 0)
        result = 31 * result + (previewThumbnailPngBytes?.contentHashCode() ?: 0)
        result = 31 * result + templateReferenceWidthPx
        result = 31 * result + templateReferenceHeightPx
        return result
    }
}
