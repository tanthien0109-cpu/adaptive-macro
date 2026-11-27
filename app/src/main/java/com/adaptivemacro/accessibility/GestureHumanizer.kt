package com.adaptivemacro.accessibility

import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import com.adaptivemacro.model.ActionPayload
import com.adaptivemacro.model.GestureType
import com.adaptivemacro.model.NormalizedPoint
import java.util.concurrent.ThreadLocalRandom
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin

/**
 * Pure randomization and Bezier gesture path generator for human-like touch synthesis.
 *
 * Uses resolution-independent [ActionPayload.spatialJitterRatio] to compute truncated Gaussian
 * spatial jitter (`sigmaX = bounds.width() * ratio`, `sigmaY = bounds.height() * ratio`) strictly
 * clamped inside `bounds`, Gaussian press durations, Gaussian post-action delays, and Bezier
 * micro-drift / curved swipe paths.
 */
object GestureHumanizer {

    private const val MIN_TAP_DURATION_MS = 25L
    private const val MIN_HUMAN_TAP_DURATION_MS = 50L
    private const val MAX_HUMAN_TAP_DURATION_MS = 110L
    private const val DEFAULT_SETTLE_MIN_MS = 350L
    private const val DEFAULT_SETTLE_MAX_MS = 600L
    private const val DEFAULT_SETTLE_MEAN_MS = 475.0
    private const val DEFAULT_SETTLE_STDDEV_MS = 65.0
    private const val MIN_LONG_PRESS_DURATION_MS = 500L
    private const val MIN_SWIPE_DURATION_MS = 180L
    private const val DEFAULT_LONG_PRESS_MEAN_MS = 560L
    private const val DEFAULT_SWIPE_MEAN_MS = 280L
    private const val GAUSSIAN_RESAMPLE_ATTEMPTS = 8

    /**
     * Samples a value from N(mean, stdDev^2) truncated to [minVal, maxVal].
     */
    fun sampleTruncatedGaussian(
        mean: Double,
        stdDev: Double,
        minVal: Double,
        maxVal: Double
    ): Double {
        val low = min(minVal, maxVal)
        val high = maxOf(minVal, maxVal)
        if (stdDev <= 0.0 || low == high) {
            return mean.coerceIn(low, high)
        }
        val rng = ThreadLocalRandom.current()
        for (i in 0 until GAUSSIAN_RESAMPLE_ATTEMPTS) {
            val sample = mean + rng.nextGaussian() * stdDev
            if (sample in low..high) {
                return sample
            }
        }
        return (mean + rng.nextGaussian() * stdDev).coerceIn(low, high)
    }

    data class TapCoordinates(val x: Float, val y: Float)

    /**
     * Pure-JVM helper computing a randomized touch point around the center of ([boundLeft], [boundTop],
     * [boundRight], [boundBottom]) using truncated Gaussian spatial jitter strictly clamped inside bounds.
     */
    fun sampleTapCoordinates(
        boundLeft: Float,
        boundTop: Float,
        boundRight: Float,
        boundBottom: Float,
        spatialJitterRatio: Float
    ): TapCoordinates {
        val left = min(boundLeft, boundRight).coerceAtLeast(0f)
        val right = maxOf(boundLeft, boundRight).coerceAtLeast(left)
        val top = min(boundTop, boundBottom).coerceAtLeast(0f)
        val bottom = maxOf(boundTop, boundBottom).coerceAtLeast(top)

        val width = right - left
        val height = bottom - top
        val ratio = spatialJitterRatio.coerceIn(0f, 0.5f)

        val sigmaX = (width * ratio).toDouble()
        val sigmaY = (height * ratio).toDouble()

        val marginX = min(4f, width * 0.10f)
        val marginY = min(4f, height * 0.10f)

        val safeLeft = left + marginX
        val safeRight = right - marginX
        val safeTop = top + marginY
        val safeBottom = bottom - marginY

        val centerX = (left + right) * 0.5f
        val centerY = (top + bottom) * 0.5f

        val halfSpanX = (width * 0.5 - marginX).coerceAtLeast(0.0)
        val halfSpanY = (height * 0.5 - marginY).coerceAtLeast(0.0)

        val offsetX = sampleTruncatedGaussian(0.0, sigmaX, -halfSpanX, halfSpanX).toFloat()
        val offsetY = sampleTruncatedGaussian(0.0, sigmaY, -halfSpanY, halfSpanY).toFloat()

        val clampedX = if (safeLeft <= safeRight) {
            (centerX + offsetX).coerceIn(safeLeft, safeRight)
        } else {
            centerX.coerceIn(left, right)
        }.coerceAtLeast(0f)

        val clampedY = if (safeTop <= safeBottom) {
            (centerY + offsetY).coerceIn(safeTop, safeBottom)
        } else {
            centerY.coerceIn(top, bottom)
        }.coerceAtLeast(0f)

        return TapCoordinates(clampedX, clampedY)
    }

    /**
     * Samples a randomized touch point around the center of [bounds] using truncated Gaussian
     * spatial jitter with `sigmaX = bounds.width() * spatialJitterRatio` and
     * `sigmaY = bounds.height() * spatialJitterRatio`, strictly clamped inside [bounds].
     */
    fun sampleTapPoint(bounds: RectF, spatialJitterRatio: Float): PointF {
        val coords = sampleTapCoordinates(
            boundLeft = bounds.left,
            boundTop = bounds.top,
            boundRight = bounds.right,
            boundBottom = bounds.bottom,
            spatialJitterRatio = spatialJitterRatio
        )
        return PointF(coords.x, coords.y)
    }

    /**
     * Samples a Gaussian gesture press duration (ms), clamped >= 25ms for taps and scaled
     * appropriately for long-press / swipe gestures.
     */
    fun sampleTapDurationMs(
        tapDurationMeanMs: Long,
        tapDurationStdDevMs: Long,
        minDurationMs: Long = MIN_TAP_DURATION_MS
    ): Long {
        val floor = minDurationMs.coerceAtLeast(MIN_TAP_DURATION_MS)
        val mean = tapDurationMeanMs.coerceAtLeast(floor).toDouble()
        val stdDev = tapDurationStdDevMs.coerceAtLeast(0L).toDouble()
        val maxDuration = maxOf(floor.toDouble(), mean + stdDev * 3.0)
        return sampleTruncatedGaussian(mean, stdDev, floor.toDouble(), maxDuration)
            .roundToLong()
            .coerceAtLeast(floor)
    }

    fun sampleGestureDurationMs(payload: ActionPayload): Long {
        return when (payload.gestureType) {
            GestureType.TAP -> sampleTapDurationMs(
                tapDurationMeanMs = payload.tapDurationMeanMs,
                tapDurationStdDevMs = payload.tapDurationStdDevMs,
                minDurationMs = MIN_HUMAN_TAP_DURATION_MS
            ).coerceIn(MIN_HUMAN_TAP_DURATION_MS, MAX_HUMAN_TAP_DURATION_MS)

            GestureType.LONG_PRESS -> sampleTapDurationMs(
                tapDurationMeanMs = maxOf(payload.tapDurationMeanMs, DEFAULT_LONG_PRESS_MEAN_MS),
                tapDurationStdDevMs = maxOf(payload.tapDurationStdDevMs, 45L),
                minDurationMs = MIN_LONG_PRESS_DURATION_MS
            )

            GestureType.SWIPE -> sampleTapDurationMs(
                tapDurationMeanMs = maxOf(payload.tapDurationMeanMs, DEFAULT_SWIPE_MEAN_MS),
                tapDurationStdDevMs = maxOf(payload.tapDurationStdDevMs, 45L),
                minDurationMs = MIN_SWIPE_DURATION_MS
            )
        }
    }

    /**
     * Samples a Gaussian post-tap settle cooldown window (default 350..600 ms) so animated UI
     * buttons are not double-tapped while transitioning.
     */
    fun samplePostTapSettleWindowMs(
        minMs: Long = DEFAULT_SETTLE_MIN_MS,
        maxMs: Long = DEFAULT_SETTLE_MAX_MS
    ): Long {
        val low = minMs.coerceAtLeast(0L)
        val high = maxOf(low, maxMs)
        val mean = DEFAULT_SETTLE_MEAN_MS.coerceIn(low.toDouble(), high.toDouble())
        return sampleTruncatedGaussian(mean, DEFAULT_SETTLE_STDDEV_MS, low.toDouble(), high.toDouble())
            .roundToLong()
            .coerceIn(low, high)
    }

    /**
     * Samples a Gaussian post-gesture delay (ms), clamped >= [ActionPayload.minPostDelayMs].
     */
    fun samplePostDelayMs(payload: ActionPayload): Long {
        val minDelay = payload.minPostDelayMs.coerceAtLeast(0L)
        val mean = payload.postDelayMeanMs.coerceAtLeast(minDelay).toDouble()
        val stdDev = payload.postDelayStdDevMs.coerceAtLeast(0L).toDouble()
        val maxDelay = maxOf(minDelay.toDouble(), mean + stdDev * 3.0)
        return sampleTruncatedGaussian(mean, stdDev, minDelay.toDouble(), maxDelay)
            .roundToLong()
            .coerceAtLeast(minDelay)
    }

    /**
     * Builds a quadratic Bezier tap path with subtle 2..6px finger micro-drift during the press,
     * keeping all coordinates strictly inside [bounds].
     */
    fun buildTapPath(bounds: RectF, spatialJitterRatio: Float): Path {
        val rng = ThreadLocalRandom.current()
        val start = sampleTapPoint(bounds, spatialJitterRatio)

        val driftDistancePx = 2f + rng.nextFloat() * 4f // 2..6px micro-drift
        val driftAngleRad = rng.nextDouble() * 2.0 * PI

        val endX = clampInsideBoundsOrPositive(
            value = start.x + (cos(driftAngleRad) * driftDistancePx).toFloat(),
            minBound = min(bounds.left, bounds.right),
            maxBound = maxOf(bounds.left, bounds.right)
        )
        val endY = clampInsideBoundsOrPositive(
            value = start.y + (sin(driftAngleRad) * driftDistancePx).toFloat(),
            minBound = min(bounds.top, bounds.bottom),
            maxBound = maxOf(bounds.top, bounds.bottom)
        )

        val midX = (start.x + endX) * 0.5f
        val midY = (start.y + endY) * 0.5f
        val perpJitter = (rng.nextGaussian() * 1.2).toFloat().coerceIn(-2.5f, 2.5f)
        val ctrlX = clampInsideBoundsOrPositive(
            value = midX - sin(driftAngleRad).toFloat() * perpJitter,
            minBound = min(bounds.left, bounds.right),
            maxBound = maxOf(bounds.left, bounds.right)
        )
        val ctrlY = clampInsideBoundsOrPositive(
            value = midY + cos(driftAngleRad).toFloat() * perpJitter,
            minBound = min(bounds.top, bounds.bottom),
            maxBound = maxOf(bounds.top, bounds.bottom)
        )

        return Path().apply {
            moveTo(start.x, start.y)
            quadTo(ctrlX, ctrlY, endX, endY)
        }
    }

    /**
     * Builds a curved cubic Bezier swipe arc from a jittered point inside [startBounds]
     * to a proportionally jittered destination around [endPoint] in physical screen coordinates.
     */
    fun buildSwipePath(
        startBounds: RectF,
        endPoint: NormalizedPoint,
        screenWidth: Int,
        screenHeight: Int,
        spatialJitterRatio: Float
    ): Path {
        val rng = ThreadLocalRandom.current()
        val maxScreenX = (screenWidth - 1).coerceAtLeast(1).toFloat()
        val maxScreenY = (screenHeight - 1).coerceAtLeast(1).toFloat()
        val ratio = spatialJitterRatio.coerceIn(0f, 0.5f)

        val start = sampleTapPoint(startBounds, ratio)
        val startX = start.x.coerceIn(0f, maxScreenX)
        val startY = start.y.coerceIn(0f, maxScreenY)

        val endSigmaX = (maxOf(startBounds.width(), 24f) * ratio).toDouble()
        val endSigmaY = (maxOf(startBounds.height(), 24f) * ratio).toDouble()
        val endMaxSpanX = endSigmaX * 2.5
        val endMaxSpanY = endSigmaY * 2.5

        val rawEndX = endPoint.x.coerceIn(0f, 1f) * screenWidth +
            sampleTruncatedGaussian(0.0, endSigmaX, -endMaxSpanX, endMaxSpanX).toFloat()
        val rawEndY = endPoint.y.coerceIn(0f, 1f) * screenHeight +
            sampleTruncatedGaussian(0.0, endSigmaY, -endMaxSpanY, endMaxSpanY).toFloat()
        val endX = rawEndX.coerceIn(0f, maxScreenX)
        val endY = rawEndY.coerceIn(0f, maxScreenY)

        val dx = endX - startX
        val dy = endY - startY
        val distance = hypot(dx.toDouble(), dy.toDouble()).toFloat().coerceAtLeast(1f)

        val perpX = -dy / distance
        val perpY = dx / distance
        val arcSign = if (rng.nextBoolean()) 1f else -1f
        val arcAmplitude = (distance * (0.06f + rng.nextFloat() * 0.10f)).coerceIn(8f, 64f) * arcSign

        val c1X = (startX + dx * 0.33f + perpX * arcAmplitude).coerceIn(0f, maxScreenX)
        val c1Y = (startY + dy * 0.33f + perpY * arcAmplitude).coerceIn(0f, maxScreenY)
        val c2X = (startX + dx * 0.68f + perpX * (arcAmplitude * 0.65f)).coerceIn(0f, maxScreenX)
        val c2Y = (startY + dy * 0.68f + perpY * (arcAmplitude * 0.65f)).coerceIn(0f, maxScreenY)

        return Path().apply {
            moveTo(startX, startY)
            cubicTo(c1X, c1Y, c2X, c2Y, endX, endY)
        }
    }

    private fun clampInsideBoundsOrPositive(
        value: Float,
        minBound: Float,
        maxBound: Float
    ): Float {
        val safeMin = minBound.coerceAtLeast(0f)
        val safeMax = maxBound.coerceAtLeast(safeMin)
        return value.coerceIn(safeMin, safeMax).coerceAtLeast(0f)
    }
}
