package com.adaptivemacro.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import com.adaptivemacro.model.AdaptiveMacroProfile
import com.adaptivemacro.model.RecordedInteraction
import com.adaptivemacro.model.ScreenStateNode
import com.adaptivemacro.model.TargetAnchor
import com.adaptivemacro.repository.AdaptiveProfileRepository
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

sealed interface VisionMatchResult {
    val activeTier: String

    data class Matched(
        val state: ScreenStateNode,
        val anchor: TargetAnchor,
        val confidence: Float,
        val detectedBounds: RectF,
        val globalPHash: Long,
        val ocrValue: String? = null,
        val tier0Ms: Long = 0L,
        val tier1Ms: Long = 0L,
        val tier2Ms: Long? = null,
        override val activeTier: String = if (tier2Ms != null) "T2" else "T1"
    ) : VisionMatchResult

    data class StateMatchedNoAction(
        val state: ScreenStateNode,
        val globalPHash: Long,
        val tier0Ms: Long = 0L,
        val tier2Ms: Long? = null,
        override val activeTier: String = if (tier2Ms != null) "T2" else "T1"
    ) : VisionMatchResult

    data class UnknownState(
        val globalPHash: Long,
        val tier0Ms: Long = 0L,
        val tier2Ms: Long? = null,
        override val activeTier: String = if (tier2Ms != null) "T2" else "T1"
    ) : VisionMatchResult

    data class SkippedByTier0(
        val globalPHash: Long,
        val tier0Ms: Long,
        override val activeTier: String = "T0"
    ) : VisionMatchResult
}

/**
 * Hardware-tiered, 4-stage on-device vision engine:
 * - Tier 0: Fast grayscale dHash change gate & post-tap animation settle guard
 * - Tier 1: Global pHash + ROI-first ORB + lighting-tolerant grayscale/Sobel `TM_CCOEFF_NORMED`
 *           with bounded full-frame multi-scale fallback
 * - Tier 2: Isolated LiteRT semantic embedding classifier (state-transition-only on emulator/mid-range;
 *           full HUD disambiguation on flagship ARM64)
 * - Tier 3: ML Kit cropped-ROI OCR conditional gating
 */
class ContextVisionEngine(
    context: Context,
    modelAssetName: String = SemanticEmbeddingEngine.DEFAULT_MODEL_ASSET,
    private val profilesDir: File = File(context.filesDir, "profiles"),
    private val capabilityProfile: DeviceCapabilityProfile = DeviceCapabilityProfile.detect(context),
    onLiteRtInitialized: (() -> Unit)? = null
) : Closeable {

    private val orbMatcher = OrbFeatureMatcher()
    private val semanticEngine = SemanticEmbeddingEngine(
        context = context.applicationContext,
        modelAssetName = modelAssetName,
        capabilityProfile = capabilityProfile,
        onInitialized = onLiteRtInitialized
    )
    private val ocrReader = OcrContextReader()
    private val idlePollCount = AtomicLong(0L)
    private val lastIdleLogMs = AtomicLong(0L)

    @Volatile
    private var lastEvaluatedDHash: Long? = null

    @Volatile
    private var lastKnownGlobalPHash: Long = 0L

    @Volatile
    private var lastMatchedStateId: String? = null

    @Volatile
    private var lastOutcomeHadNoReadyAnchor: Boolean = false

    @Volatile
    private var postTapSettleUntilMs: Long = 0L

    val activeLiteRtDelegateName: String
        get() = semanticEngine.activeDelegateName

    val activeLiteRtDelegateShortLabel: String
        get() = semanticEngine.activeDelegateShortLabel

    val isTier2ModelLoaded: Boolean
        get() = semanticEngine.isAvailable

    val gpuSentinelStatusLabel: String
        get() = semanticEngine.sentinelStatusLabel

    val lastTier2InferenceMs: Long
        get() = semanticEngine.lastInferenceMs

    fun computeEmbeddingFromPngBytes(pngBytes: ByteArray): List<Float>? {
        var decoded: Bitmap? = null
        return try {
            decoded = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
            decoded?.let { semanticEngine.computeEmbedding(it) }
        } catch (_: Throwable) {
            null
        } finally {
            decoded?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    fun computeGlobalPHash(frame: Bitmap): Long = PerceptualHash.compute(frame)

    fun hammingDistance(hashA: Long, hashB: Long): Int = PerceptualHash.hammingDistance(hashA, hashB)

    fun notifyTapDispatched(nowMs: Long, settleWindowMs: Long) {
        postTapSettleUntilMs = nowMs + settleWindowMs.coerceAtLeast(0L)
        lastOutcomeHadNoReadyAnchor = false
        lastEvaluatedDHash = null
    }

    /**
     * Extracts a [RecordedInteraction] observation around ([tapX], [tapY]) from [fullFrame].
     * Scales screen-space coordinates to [fullFrame] dimensions and recycles cropped bitmaps.
     */
    fun extractObservation(
        fullFrame: Bitmap,
        tapX: Float,
        tapY: Float,
        screenWidth: Int,
        screenHeight: Int,
        timestampMs: Long = System.currentTimeMillis(),
        patchSizePx: Int = 128
    ): RecordedInteraction {
        val globalPHash = computeGlobalPHash(fullFrame)
        if (fullFrame.isRecycled || fullFrame.width <= 0 || fullFrame.height <= 0) {
            return RecordedInteraction(
                timestampMs = timestampMs,
                rawX = tapX,
                rawY = tapY,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                patchPHash = 0L,
                orbDescriptorsBase64 = "",
                orbKeypointCount = 0,
                globalPHash = globalPHash,
                semanticEmbedding = null,
                patchSizePx = patchSizePx,
                templatePatchPngBytes = null,
                templateReferenceWidthPx = screenWidth,
                templateReferenceHeightPx = screenHeight
            )
        }

        val normX = if (screenWidth > 0) (tapX / screenWidth.toFloat()).coerceIn(0f, 1f) else 0.5f
        val normY = if (screenHeight > 0) (tapY / screenHeight.toFloat()).coerceIn(0f, 1f) else 0.5f

        val scale = if (screenWidth > 0 && screenHeight > 0) {
            minOf(
                fullFrame.width.toFloat() / screenWidth.toFloat(),
                fullFrame.height.toFloat() / screenHeight.toFloat()
            )
        } else {
            1f
        }
        val framePatchSize = (patchSizePx * scale)
            .roundToInt()
            .coerceIn(MIN_PATCH_PX, minOf(fullFrame.width, fullFrame.height))

        val halfPatch = framePatchSize / 2
        val centerX = (normX * fullFrame.width).roundToInt()
        val centerY = (normY * fullFrame.height).roundToInt()
        val cropLeft = (centerX - halfPatch).coerceIn(0, (fullFrame.width - framePatchSize).coerceAtLeast(0))
        val cropTop = (centerY - halfPatch).coerceIn(0, (fullFrame.height - framePatchSize).coerceAtLeast(0))
        val cropW = framePatchSize.coerceAtMost(fullFrame.width - cropLeft).coerceAtLeast(1)
        val cropH = framePatchSize.coerceAtMost(fullFrame.height - cropTop).coerceAtLeast(1)

        var patchBitmap: Bitmap? = null
        val startNs = System.nanoTime()
        return try {
            patchBitmap = Bitmap.createBitmap(fullFrame, cropLeft, cropTop, cropW, cropH)
            val patchPHash = PerceptualHash.compute(patchBitmap)
            val orbFeatures = orbMatcher.extract(patchBitmap)
            val anchorEmbedding = semanticEngine.computeEmbedding(patchBitmap)
            val stateEmbedding = semanticEngine.computeEmbedding(fullFrame)
            val templatePngBytes = encodeGrayscalePng(patchBitmap)
            val previewThumbnailBytes = encodeColorThumbnailPng(patchBitmap, THUMBNAIL_PREVIEW_PX)
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L

            Log.i(
                TAG,
                "extractObservation: patch=${cropW}x${cropH}, orbKp=${orbFeatures.keypointCount}, " +
                    "anchorEmb=${anchorEmbedding != null}, stateEmb=${stateEmbedding != null}, " +
                    "pngBytes=${templatePngBytes?.size ?: 0}, thumbBytes=${previewThumbnailBytes?.size ?: 0}, " +
                    "tier2Last=${semanticEngine.lastInferenceMs}ms, elapsed=${elapsedMs}ms"
            )

            RecordedInteraction(
                timestampMs = timestampMs,
                rawX = tapX,
                rawY = tapY,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                patchPHash = patchPHash,
                orbDescriptorsBase64 = orbFeatures.descriptorsBase64,
                orbKeypointCount = orbFeatures.keypointCount,
                globalPHash = globalPHash,
                semanticEmbedding = anchorEmbedding,
                stateEmbedding = stateEmbedding,
                patchSizePx = patchSizePx,
                templatePatchPngBytes = templatePngBytes,
                previewThumbnailPngBytes = previewThumbnailBytes,
                templateReferenceWidthPx = fullFrame.width,
                templateReferenceHeightPx = fullFrame.height
            )
        } finally {
            patchBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /**
     * Evaluates [fullFrame] through Tier 0 (Change Gate) -> Tier 1 (pHash + ORB + Lighting-Tolerant NCC)
     * -> Tier 2 (LiteRT semantic classifier) -> Tier 3 (ML Kit OCR gating).
     */
    suspend fun evaluateFrame(
        fullFrame: Bitmap,
        profile: AdaptiveMacroProfile,
        anchorLastFiredMs: Map<String, Long>,
        nowMs: Long = System.currentTimeMillis()
    ): VisionMatchResult {
        val frameStartNs = System.nanoTime()
        if (fullFrame.isRecycled || fullFrame.width <= 0 || fullFrame.height <= 0) {
            return VisionMatchResult.UnknownState(lastKnownGlobalPHash, 0L)
        }

        // Tier 0: Fast grayscale dHash change gate + post-tap settle cooldown.
        val tier0StartNs = System.nanoTime()
        val currentDHash = if (capabilityProfile.tier0ChangeGateEnabled) {
            PerceptualHash.computeDHash(fullFrame)
        } else {
            0L
        }
        val prevDHash = lastEvaluatedDHash
        val isStaticUi = capabilityProfile.tier0ChangeGateEnabled &&
            prevDHash != null &&
            hammingDistance(currentDHash, prevDHash) <= TIER0_STATIC_DHASH_THRESHOLD
        val tier0Ms = (System.nanoTime() - tier0StartNs) / 1_000_000L

        if (capabilityProfile.tier0ChangeGateEnabled &&
            (nowMs < postTapSettleUntilMs || (isStaticUi && lastOutcomeHadNoReadyAnchor))
        ) {
            val totalMs = (System.nanoTime() - frameStartNs) / 1_000_000L
            logThrottledIdleEvaluation(
                outcome = "SkippedByTier0",
                stateLabel = if (nowMs < postTapSettleUntilMs) "postTapSettle" else "staticDHash",
                tier0Ms = tier0Ms,
                globalPHashMs = 0L,
                tier1Ms = 0L,
                tier2Ms = null,
                totalMs = totalMs,
                nowMs = nowMs
            )
            return VisionMatchResult.SkippedByTier0(
                globalPHash = lastKnownGlobalPHash,
                tier0Ms = tier0Ms
            )
        }
        lastEvaluatedDHash = currentDHash

        val globalPHashStartNs = System.nanoTime()
        val globalPHash = computeGlobalPHash(fullFrame)
        lastKnownGlobalPHash = globalPHash
        val globalPHashMs = (System.nanoTime() - globalPHashStartNs) / 1_000_000L

        val (matchedState, tier2StateMs) = findMatchingState(fullFrame, globalPHash, profile.states)
        if (matchedState == null) {
            val rankedClosest = profile.states
                .map { it to hammingDistance(globalPHash, it.globalPHash) }
                .sortedBy { it.second }
            val minHamming = rankedClosest.firstOrNull()?.second
            val fallbackCandidates = rankedClosest
                .filter { (state, dist) ->
                    dist <= state.globalPHashHammingThreshold + FALLBACK_EXTRA_HAMMING_BITS
                }
                .take(MAX_3D_FALLBACK_STATES)

            var fallbackTier1Ms = 0L
            for ((candidateState, dist) in fallbackCandidates) {
                val (match, tier1Ms) = evaluateStateAnchors(
                    fullFrame = fullFrame,
                    state = candidateState,
                    globalPHash = globalPHash,
                    anchorLastFiredMs = anchorLastFiredMs,
                    nowMs = nowMs,
                    frameStartNs = frameStartNs,
                    tier0Ms = tier0Ms,
                    tier2StateMs = tier2StateMs,
                    minConfidenceFloor = FALLBACK_MIN_ANCHOR_CONFIDENCE,
                    fallbackHammingDist = dist
                )
                fallbackTier1Ms += tier1Ms
                if (match != null) {
                    lastMatchedStateId = candidateState.stateId
                    lastOutcomeHadNoReadyAnchor = false
                    return match
                }
            }

            lastMatchedStateId = null
            lastOutcomeHadNoReadyAnchor = true
            val totalMs = (System.nanoTime() - frameStartNs) / 1_000_000L
            logThrottledIdleEvaluation(
                outcome = "UnknownState",
                stateLabel = minHamming?.let { "minHamming=$it" },
                tier0Ms = tier0Ms,
                globalPHashMs = globalPHashMs,
                tier1Ms = fallbackTier1Ms,
                tier2Ms = tier2StateMs,
                totalMs = totalMs,
                nowMs = nowMs
            )
            return VisionMatchResult.UnknownState(
                globalPHash = globalPHash,
                tier0Ms = tier0Ms,
                tier2Ms = tier2StateMs
            )
        }

        val isStateTransition = lastMatchedStateId != matchedState.stateId
        lastMatchedStateId = matchedState.stateId

        val (matched, tier1AccumulatedMs) = evaluateStateAnchors(
            fullFrame = fullFrame,
            state = matchedState,
            globalPHash = globalPHash,
            anchorLastFiredMs = anchorLastFiredMs,
            nowMs = nowMs,
            frameStartNs = frameStartNs,
            tier0Ms = tier0Ms,
            tier2StateMs = tier2StateMs,
            minConfidenceFloor = 0f,
            fallbackHammingDist = null,
            isStateTransition = isStateTransition
        )
        if (matched != null) {
            lastOutcomeHadNoReadyAnchor = false
            return matched
        }

        lastOutcomeHadNoReadyAnchor = true
        val totalMs = (System.nanoTime() - frameStartNs) / 1_000_000L
        logThrottledIdleEvaluation(
            outcome = "StateMatchedNoAction",
            stateLabel = matchedState.label,
            tier0Ms = tier0Ms,
            globalPHashMs = globalPHashMs,
            tier1Ms = tier1AccumulatedMs,
            tier2Ms = tier2StateMs,
            totalMs = totalMs,
            nowMs = nowMs
        )
        return VisionMatchResult.StateMatchedNoAction(
            state = matchedState,
            globalPHash = globalPHash,
            tier0Ms = tier0Ms,
            tier2Ms = tier2StateMs
        )
    }

    private suspend fun evaluateStateAnchors(
        fullFrame: Bitmap,
        state: ScreenStateNode,
        globalPHash: Long,
        anchorLastFiredMs: Map<String, Long>,
        nowMs: Long,
        frameStartNs: Long,
        tier0Ms: Long,
        tier2StateMs: Long?,
        minConfidenceFloor: Float,
        fallbackHammingDist: Int?,
        isStateTransition: Boolean = true
    ): Pair<VisionMatchResult.Matched?, Long> {
        val sortedAnchors = state.targetAnchors.sortedByDescending { it.priority }
        var tier1AccumulatedMs = 0L
        for (anchor in sortedAnchors) {
            val lastFired = anchorLastFiredMs[anchor.anchorId]
            if (lastFired != null && nowMs - lastFired < anchor.triggerConditions.cooldownMs) {
                continue
            }

            val tier1StartNs = System.nanoTime()
            val tier1 = evaluateTier1Anchor(fullFrame, anchor)
            val tier1Ms = (System.nanoTime() - tier1StartNs) / 1_000_000L
            tier1AccumulatedMs += tier1Ms
            var finalConfidence = tier1.confidence
            var tier2Ms: Long? = tier2StateMs

            // Tier 2: Semantic embedding disambiguation gated by HardwareTier policy.
            val anchorEmbedding = anchor.semanticEmbedding
            val allowTier2 = !capabilityProfile.tier2StateTransitionOnly ||
                isStateTransition ||
                capabilityProfile.highPrecisionHudVerification
            if (
                allowTier2 &&
                finalConfidence in AMBIGUOUS_CONFIDENCE_LOW..AMBIGUOUS_CONFIDENCE_HIGH &&
                semanticEngine.isAvailable &&
                anchorEmbedding != null
            ) {
                val tier2StartNs = System.nanoTime()
                val tier2Score = evaluateTier2Embedding(
                    fullFrame = fullFrame,
                    frameBounds = tier1.frameBounds,
                    targetEmbedding = anchorEmbedding
                )
                val anchorTier2Ms = (System.nanoTime() - tier2StartNs) / 1_000_000L
                tier2Ms = (tier2Ms ?: 0L) + anchorTier2Ms
                if (tier2Score != null) {
                    finalConfidence = (TIER1_BLEND_WEIGHT * finalConfidence +
                        TIER2_BLEND_WEIGHT * tier2Score).coerceIn(0f, 1f)
                }
            }

            val requiredConfidence = maxOf(anchor.triggerConditions.minVisualConfidence, minConfidenceFloor)
            if (finalConfidence < requiredConfidence) {
                continue
            }

            // Tier 3: On-device OCR conditional gating on cropped ROI only.
            val ocrCondition = anchor.triggerConditions.ocrCondition
            var ocrValue: String? = null
            var tier3Ms: Long? = null
            if (ocrCondition != null) {
                val tier3StartNs = System.nanoTime()
                val ocrResult = ocrReader.evaluateCondition(fullFrame, ocrCondition)
                tier3Ms = (System.nanoTime() - tier3StartNs) / 1_000_000L
                if (!ocrResult.passed) {
                    continue
                }
                ocrValue = ocrResult.rawText
            }

            val totalMs = (System.nanoTime() - frameStartNs) / 1_000_000L
            val nccText = tier1.nccConfidence?.let { String.format(Locale.US, "%.2f", it) } ?: "n/a"
            val fallbackTag = fallbackHammingDist?.let { " (3dFallback=true, globalHamming=$it)" }.orEmpty()
            Log.i(
                TAG,
                "Matched$fallbackTag tier=${capabilityProfile.tier} state='${state.label}' anchor='${anchor.label}' " +
                    "tier0=${tier0Ms}ms tier1=${tier1Ms}ms (pHash=${String.format(Locale.US, "%.2f", tier1.pHashConf)}, " +
                    "orb=${String.format(Locale.US, "%.2f", tier1.orbConfidence)}[${tier1.orbGoodMatches}/${anchor.orbKeypointCount}], " +
                    "ncc=$nccText, fullScaleFallback=${tier1.usedFullFrameFallback}) " +
                    "tier2=${tier2Ms?.let { "${it}ms" } ?: "skip"} " +
                    "tier3=${tier3Ms?.let { "${it}ms" } ?: "skip"} " +
                    "finalConf=${String.format(Locale.US, "%.2f", finalConfidence)} total=${totalMs}ms"
            )

            return VisionMatchResult.Matched(
                state = state,
                anchor = anchor,
                confidence = finalConfidence,
                detectedBounds = tier1.frameBounds,
                globalPHash = globalPHash,
                ocrValue = ocrValue,
                tier0Ms = tier0Ms,
                tier1Ms = tier1Ms,
                tier2Ms = tier2Ms
            ) to tier1AccumulatedMs
        }
        return null to tier1AccumulatedMs
    }

    private fun findMatchingState(
        fullFrame: Bitmap,
        globalPHash: Long,
        states: List<ScreenStateNode>
    ): Pair<ScreenStateNode?, Long?> {
        if (states.isEmpty()) return null to null

        var bestPHashState: ScreenStateNode? = null
        var bestDistance = Int.MAX_VALUE
        for (state in states) {
            val dist = hammingDistance(globalPHash, state.globalPHash)
            if (dist <= state.globalPHashHammingThreshold && dist < bestDistance) {
                bestDistance = dist
                bestPHashState = state
            }
        }
        if (bestPHashState != null) return bestPHashState to null

        // Tier 2 state classifier on global pHash miss / state transition.
        if (!semanticEngine.isAvailable || states.none { it.stateEmbedding != null }) {
            return null to null
        }
        val t2StartNs = System.nanoTime()
        val frameEmbedding = semanticEngine.computeEmbedding(fullFrame)
        val t2Ms = (System.nanoTime() - t2StartNs) / 1_000_000L
        if (frameEmbedding == null) return null to t2Ms

        var bestEmbState: ScreenStateNode? = null
        var bestSim = STATE_EMBEDDING_MIN_SIMILARITY
        for (state in states) {
            val stateEmb = state.stateEmbedding ?: continue
            val sim = semanticEngine.cosineSimilarity(frameEmbedding, stateEmb)
            if (sim >= bestSim) {
                bestSim = sim
                bestEmbState = state
            }
        }
        return bestEmbState to t2Ms
    }

    private data class Tier1Evaluation(
        val confidence: Float,
        val frameBounds: RectF,
        val pHashConf: Float,
        val orbConfidence: Float,
        val orbGoodMatches: Int,
        val nccConfidence: Float?,
        val usedFullFrameFallback: Boolean = false
    )

    private fun evaluateTier1Anchor(fullFrame: Bitmap, anchor: TargetAnchor): Tier1Evaluation {
        val frameW = fullFrame.width
        val frameH = fullFrame.height
        val baseRect = anchor.normalizedBounds.toScreenRect(frameW, frameH)
        val baseW = baseRect.width().roundToInt().coerceIn(1, frameW)
        val baseH = baseRect.height().roundToInt().coerceIn(1, frameH)
        val baseLeft = baseRect.left.roundToInt().coerceIn(0, frameW - baseW)
        val baseTop = baseRect.top.roundToInt().coerceIn(0, frameH - baseH)

        // Expanded search ROI (+25% margin per side) for fast-path matching.
        val marginX = (baseW * SEARCH_MARGIN_RATIO).roundToInt().coerceAtLeast(4)
        val marginY = (baseH * SEARCH_MARGIN_RATIO).roundToInt().coerceAtLeast(4)
        val searchLeft = (baseLeft - marginX).coerceIn(0, frameW - 1)
        val searchTop = (baseTop - marginY).coerceIn(0, frameH - 1)
        val searchRight = (baseLeft + baseW + marginX).coerceIn(searchLeft + 1, frameW)
        val searchBottom = (baseTop + baseH + marginY).coerceIn(searchTop + 1, frameH)
        val searchW = (searchRight - searchLeft).coerceAtLeast(1)
        val searchH = (searchBottom - searchTop).coerceAtLeast(1)

        var searchBitmap: Bitmap? = null
        var bestLocalCenterX = (baseLeft - searchLeft) + baseW / 2f
        var bestLocalCenterY = (baseTop - searchTop) + baseH / 2f
        var bestPHashConf = 0f

        try {
            searchBitmap = Bitmap.createBitmap(fullFrame, searchLeft, searchTop, searchW, searchH)

            val orbResult = if (anchor.orbKeypointCount > 0 && anchor.orbDescriptorsBase64.isNotBlank()) {
                orbMatcher.match(
                    searchBitmap = searchBitmap,
                    templateDescriptorsBase64 = anchor.orbDescriptorsBase64,
                    templateKeypointCount = anchor.orbKeypointCount
                )
            } else {
                OrbFeatureMatcher.OrbMatchResult(confidence = 0f, goodMatchCount = 0)
            }

            val candidateOffsets = buildCandidateOffsets(
                searchWidth = searchW,
                searchHeight = searchH,
                patchWidth = baseW,
                patchHeight = baseH,
                defaultLocalX = baseLeft - searchLeft,
                defaultLocalY = baseTop - searchTop,
                orbCenter = orbResult.estimatedCenterInScene
            )

            for ((candX, candY) in candidateOffsets) {
                var candBitmap: Bitmap? = null
                try {
                    val clampedX = candX.coerceIn(0, (searchW - baseW).coerceAtLeast(0))
                    val clampedY = candY.coerceIn(0, (searchH - baseH).coerceAtLeast(0))
                    val cw = baseW.coerceAtMost(searchW - clampedX).coerceAtLeast(1)
                    val ch = baseH.coerceAtMost(searchH - clampedY).coerceAtLeast(1)
                    candBitmap = Bitmap.createBitmap(searchBitmap, clampedX, clampedY, cw, ch)
                    val dist = PerceptualHash.hammingDistance(
                        PerceptualHash.compute(candBitmap),
                        anchor.patchPHash
                    )
                    val sim = (1f - dist / 64f).coerceIn(0f, 1f)
                    if (sim > bestPHashConf) {
                        bestPHashConf = sim
                        bestLocalCenterX = clampedX + cw / 2f
                        bestLocalCenterY = clampedY + ch / 2f
                    }
                } finally {
                    candBitmap?.let { if (!it.isRecycled) it.recycle() }
                }
            }

            var detectedW = baseW.toFloat()
            var detectedH = baseH.toFloat()
            var nccConfidence: Float? = null
            var usedFullFrameFallback = false

            val templatePath = anchor.templatePatchPath
            val templateScale = if (anchor.templateReferenceWidthPx > 0 && anchor.templateReferenceHeightPx > 0) {
                val refMin = minOf(anchor.templateReferenceWidthPx, anchor.templateReferenceHeightPx).coerceAtLeast(1)
                val curMin = minOf(frameW, frameH).coerceAtLeast(1)
                curMin.toDouble() / refMin.toDouble()
            } else {
                1.0
            }

            // ROI fast-path lighting-tolerant NCC when keypoints are sparse OR lighting-invariant verification helps.
            val needsRoiNcc = capabilityProfile.tier1TemplateEnabled &&
                !templatePath.isNullOrBlank() &&
                (anchor.orbKeypointCount < MIN_TEXTURED_KEYPOINTS ||
                    orbResult.goodMatchCount < MIN_NCC_FALLBACK_ORB_MATCHES ||
                    capabilityProfile.highPrecisionHudVerification)

            if (needsRoiNcc && !templatePath.isNullOrBlank()) {
                val templateFile = AdaptiveProfileRepository.resolveSafeTemplateFile(profilesDir, templatePath)
                val nccResult = if (templateFile != null) {
                    orbMatcher.matchTemplateNccFromFile(
                        sceneBitmap = searchBitmap,
                        templateFile = templateFile,
                        scale = templateScale,
                        useLightingTolerantEdges = true,
                        multiScaleSearch = false
                    )
                } else {
                    null
                }
                if (nccResult != null) {
                    nccConfidence = nccResult.score
                    val nx = nccResult.topLeftX.roundToInt().coerceIn(0, (searchW - 1).coerceAtLeast(0))
                    val ny = nccResult.topLeftY.roundToInt().coerceIn(0, (searchH - 1).coerceAtLeast(0))
                    val nw = nccResult.templateWidth.coerceIn(1, searchW - nx)
                    val nh = nccResult.templateHeight.coerceIn(1, searchH - ny)
                    var nccCrop: Bitmap? = null
                    try {
                        nccCrop = Bitmap.createBitmap(searchBitmap, nx, ny, nw, nh)
                        val nccDist = PerceptualHash.hammingDistance(
                            PerceptualHash.compute(nccCrop),
                            anchor.patchPHash
                        )
                        val nccPHashSim = (1f - nccDist / 64f).coerceIn(0f, 1f)
                        if (nccPHashSim > bestPHashConf) {
                            bestPHashConf = nccPHashSim
                        }
                        if (nccResult.score >= bestPHashConf || orbResult.goodMatchCount < MIN_NCC_FALLBACK_ORB_MATCHES) {
                            bestLocalCenterX = nx + nw / 2f
                            bestLocalCenterY = ny + nh / 2f
                            detectedW = nw.toFloat()
                            detectedH = nh.toFloat()
                        }
                    } finally {
                        nccCrop?.let { if (!it.isRecycled) it.recycle() }
                    }
                }
            }

            var combinedConfidence = combineTier1Scores(
                orbConfidence = orbResult.confidence,
                orbKeypointCount = anchor.orbKeypointCount,
                bestPHashConf = bestPHashConf,
                nccConfidence = nccConfidence
            )

            // Full-frame multi-scale fallback only if ROI confidence indicates the UI element shifted/rescaled.
            if (capabilityProfile.tier1TemplateEnabled &&
                !templatePath.isNullOrBlank() &&
                combinedConfidence < FULL_FRAME_FALLBACK_TRIGGER_CONFIDENCE
            ) {
                val templateFile = AdaptiveProfileRepository.resolveSafeTemplateFile(profilesDir, templatePath)
                val fullMatch = if (templateFile != null) {
                    orbMatcher.matchTemplateNccFromFile(
                        sceneBitmap = fullFrame,
                        templateFile = templateFile,
                        scale = templateScale,
                        useLightingTolerantEdges = true,
                        multiScaleSearch = true
                    )
                } else {
                    null
                }
                if (fullMatch != null && fullMatch.score > (nccConfidence ?: 0f)) {
                    usedFullFrameFallback = true
                    nccConfidence = fullMatch.score
                    val fx = fullMatch.topLeftX.roundToInt().coerceIn(0, (frameW - 1).coerceAtLeast(0))
                    val fy = fullMatch.topLeftY.roundToInt().coerceIn(0, (frameH - 1).coerceAtLeast(0))
                    val fw = fullMatch.templateWidth.coerceIn(1, frameW - fx)
                    val fh = fullMatch.templateHeight.coerceIn(1, frameH - fy)
                    var fullCrop: Bitmap? = null
                    try {
                        fullCrop = Bitmap.createBitmap(fullFrame, fx, fy, fw, fh)
                        val fullPHash = (1f - PerceptualHash.hammingDistance(
                            PerceptualHash.compute(fullCrop),
                            anchor.patchPHash
                        ) / 64f).coerceIn(0f, 1f)
                        val fallbackCombined = (0.70f * fullMatch.score + 0.30f * fullPHash).coerceIn(0f, 1f)
                        if (fallbackCombined > combinedConfidence) {
                            combinedConfidence = fallbackCombined
                            bestPHashConf = maxOf(bestPHashConf, fullPHash)
                            detectedW = fw.toFloat()
                            detectedH = fh.toFloat()
                            return Tier1Evaluation(
                                confidence = combinedConfidence,
                                frameBounds = RectF(
                                    fx.toFloat(),
                                    fy.toFloat(),
                                    (fx + fw).toFloat().coerceAtMost(frameW.toFloat()),
                                    (fy + fh).toFloat().coerceAtMost(frameH.toFloat())
                                ),
                                pHashConf = bestPHashConf,
                                orbConfidence = orbResult.confidence,
                                orbGoodMatches = orbResult.goodMatchCount,
                                nccConfidence = nccConfidence,
                                usedFullFrameFallback = true
                            )
                        }
                    } finally {
                        fullCrop?.let { if (!it.isRecycled) it.recycle() }
                    }
                }
            }

            val detectedLeft = (searchLeft + bestLocalCenterX - detectedW / 2f)
                .coerceIn(0f, (frameW - detectedW).coerceAtLeast(0f))
            val detectedTop = (searchTop + bestLocalCenterY - detectedH / 2f)
                .coerceIn(0f, (frameH - detectedH).coerceAtLeast(0f))

            return Tier1Evaluation(
                confidence = combinedConfidence,
                frameBounds = RectF(
                    detectedLeft,
                    detectedTop,
                    (detectedLeft + detectedW).coerceAtMost(frameW.toFloat()),
                    (detectedTop + detectedH).coerceAtMost(frameH.toFloat())
                ),
                pHashConf = bestPHashConf,
                orbConfidence = orbResult.confidence,
                orbGoodMatches = orbResult.goodMatchCount,
                nccConfidence = nccConfidence,
                usedFullFrameFallback = usedFullFrameFallback
            )
        } finally {
            searchBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun combineTier1Scores(
        orbConfidence: Float,
        orbKeypointCount: Int,
        bestPHashConf: Float,
        nccConfidence: Float?
    ): Float = when {
        nccConfidence != null && orbKeypointCount < MIN_TEXTURED_KEYPOINTS -> {
            (0.65f * nccConfidence + 0.35f * bestPHashConf).coerceIn(0f, 1f)
        }
        nccConfidence != null -> {
            maxOf(
                0.55f * orbConfidence + 0.45f * bestPHashConf,
                0.65f * nccConfidence + 0.35f * bestPHashConf
            ).coerceIn(0f, 1f)
        }
        orbKeypointCount >= MIN_TEXTURED_KEYPOINTS -> {
            maxOf(
                0.55f * orbConfidence + 0.45f * bestPHashConf,
                bestPHashConf * 0.92f
            ).coerceIn(0f, 1f)
        }
        else -> {
            maxOf(bestPHashConf, orbConfidence * 0.85f).coerceIn(0f, 1f)
        }
    }

    private fun buildCandidateOffsets(
        searchWidth: Int,
        searchHeight: Int,
        patchWidth: Int,
        patchHeight: Int,
        defaultLocalX: Int,
        defaultLocalY: Int,
        orbCenter: android.graphics.PointF?
    ): List<Pair<Int, Int>> {
        val offsets = LinkedHashSet<Pair<Int, Int>>()
        val maxX = (searchWidth - patchWidth).coerceAtLeast(0)
        val maxY = (searchHeight - patchHeight).coerceAtLeast(0)

        offsets.add(defaultLocalX.coerceIn(0, maxX) to defaultLocalY.coerceIn(0, maxY))
        if (orbCenter != null) {
            val ox = (orbCenter.x - patchWidth / 2f).roundToInt().coerceIn(0, maxX)
            val oy = (orbCenter.y - patchHeight / 2f).roundToInt().coerceIn(0, maxY)
            offsets.add(ox to oy)
        }

        val stepX = (maxX / 2).coerceAtLeast(1)
        val stepY = (maxY / 2).coerceAtLeast(1)
        for (dy in listOf(-stepY, 0, stepY)) {
            for (dx in listOf(-stepX, 0, stepX)) {
                offsets.add(
                    (defaultLocalX + dx).coerceIn(0, maxX) to
                        (defaultLocalY + dy).coerceIn(0, maxY)
                )
            }
        }
        return offsets.toList()
    }

    private fun evaluateTier2Embedding(
        fullFrame: Bitmap,
        frameBounds: RectF,
        targetEmbedding: List<Float>
    ): Float? {
        val x = frameBounds.left.roundToInt().coerceIn(0, fullFrame.width - 1)
        val y = frameBounds.top.roundToInt().coerceIn(0, fullFrame.height - 1)
        val w = frameBounds.width().roundToInt().coerceIn(1, fullFrame.width - x)
        val h = frameBounds.height().roundToInt().coerceIn(1, fullFrame.height - y)

        var patchBitmap: Bitmap? = null
        return try {
            patchBitmap = Bitmap.createBitmap(fullFrame, x, y, w, h)
            val liveEmbedding = semanticEngine.computeEmbedding(patchBitmap) ?: return null
            semanticEngine.cosineSimilarity(liveEmbedding, targetEmbedding).coerceIn(0f, 1f)
        } finally {
            patchBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun encodeColorThumbnailPng(patchBitmap: Bitmap, sizePx: Int): ByteArray? {
        if (patchBitmap.isRecycled || patchBitmap.width <= 0 || patchBitmap.height <= 0) {
            return null
        }
        var scaled: Bitmap? = null
        return try {
            val target = if (patchBitmap.width == sizePx && patchBitmap.height == sizePx) {
                patchBitmap
            } else {
                Bitmap.createScaledBitmap(patchBitmap, sizePx, sizePx, true).also { scaled = it }
            }
            ByteArrayOutputStream().use { baos ->
                if (target.compress(Bitmap.CompressFormat.PNG, 95, baos)) {
                    baos.toByteArray()
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            scaled?.let { if (it !== patchBitmap && !it.isRecycled) it.recycle() }
        }
    }

    private fun encodeGrayscalePng(patchBitmap: Bitmap): ByteArray? {
        if (patchBitmap.isRecycled || patchBitmap.width <= 0 || patchBitmap.height <= 0) {
            return null
        }
        var grayBitmap: Bitmap? = null
        return try {
            grayBitmap = Bitmap.createBitmap(patchBitmap.width, patchBitmap.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(grayBitmap)
            val paint = Paint().apply {
                colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            }
            canvas.drawBitmap(patchBitmap, 0f, 0f, paint)
            ByteArrayOutputStream().use { baos ->
                if (grayBitmap.compress(Bitmap.CompressFormat.PNG, 100, baos)) {
                    baos.toByteArray()
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        } finally {
            grayBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun logThrottledIdleEvaluation(
        outcome: String,
        stateLabel: String?,
        tier0Ms: Long,
        globalPHashMs: Long,
        tier1Ms: Long,
        tier2Ms: Long?,
        totalMs: Long,
        nowMs: Long
    ) {
        val count = idlePollCount.incrementAndGet()
        val prevLogMs = lastIdleLogMs.get()
        if (count == 1L || (count % IDLE_LOG_INTERVAL_POLLS == 0L && nowMs - prevLogMs >= IDLE_LOG_INTERVAL_MS)) {
            if (lastIdleLogMs.compareAndSet(prevLogMs, nowMs)) {
                val statePart = stateLabel?.let { " state='$it'" }.orEmpty()
                val t2Str = tier2Ms?.let { "${it}ms" } ?: "skip"
                Log.i(
                    TAG,
                    "$outcome$statePart (poll #$count): tier0=${tier0Ms}ms globalPHash=${globalPHashMs}ms " +
                        "tier1=${tier1Ms}ms tier2=$t2Str total=${totalMs}ms"
                )
            }
        }
    }

    override fun close() {
        semanticEngine.close()
        ocrReader.close()
    }

    companion object {
        private const val TAG = "ContextVisionEngine"
        private const val MIN_PATCH_PX = 32
        private const val THUMBNAIL_PREVIEW_PX = 64
        private const val SEARCH_MARGIN_RATIO = 0.25f
        private const val MIN_TEXTURED_KEYPOINTS = 8
        private const val MIN_NCC_FALLBACK_ORB_MATCHES = 4
        private const val FULL_FRAME_FALLBACK_TRIGGER_CONFIDENCE = 0.72f
        private const val AMBIGUOUS_CONFIDENCE_LOW = 0.55f
        private const val AMBIGUOUS_CONFIDENCE_HIGH = 0.85f
        private const val TIER1_BLEND_WEIGHT = 0.55f
        private const val TIER2_BLEND_WEIGHT = 0.45f
        private const val STATE_EMBEDDING_MIN_SIMILARITY = 0.80f
        private const val TIER0_STATIC_DHASH_THRESHOLD = 2
        private const val FALLBACK_EXTRA_HAMMING_BITS = 14
        private const val MAX_3D_FALLBACK_STATES = 2
        private const val FALLBACK_MIN_ANCHOR_CONFIDENCE = 0.90f
        private const val IDLE_LOG_INTERVAL_POLLS = 20L
        private const val IDLE_LOG_INTERVAL_MS = 5_000L
    }
}
