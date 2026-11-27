package com.adaptivemacro.vision

import android.graphics.Bitmap
import com.adaptivemacro.model.ComparisonOp
import com.adaptivemacro.model.OcrCondition
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.Closeable
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Tier-3 on-device OCR context evaluator using ML Kit Text Recognition v2.
 *
 * OCR runs strictly on the cropped ROI defined by [OcrCondition.roi] and recycles
 * all temporary cropped bitmaps in `finally`.
 */
class OcrContextReader : Closeable {

    data class OcrEvaluationResult(
        val passed: Boolean,
        val rawText: String,
        val parsedNumber: Double? = null
    )

    private val recognizerLazy: Lazy<TextRecognizer> = lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    /**
     * Crops [condition.roi] from [fullFrame], recognizes text on-device, and evaluates [condition].
     */
    suspend fun evaluateCondition(
        fullFrame: Bitmap,
        condition: OcrCondition
    ): OcrEvaluationResult {
        if (fullFrame.isRecycled || fullFrame.width <= 0 || fullFrame.height <= 0) {
            return OcrEvaluationResult(passed = false, rawText = "")
        }

        val roiRect = condition.roi.toScreenRect(fullFrame.width, fullFrame.height)
        val x = roiRect.left.roundToInt().coerceIn(0, fullFrame.width - 1)
        val y = roiRect.top.roundToInt().coerceIn(0, fullFrame.height - 1)
        val w = roiRect.width().roundToInt().coerceIn(1, fullFrame.width - x)
        val h = roiRect.height().roundToInt().coerceIn(1, fullFrame.height - y)

        var cropped: Bitmap? = null
        var upscaled: Bitmap? = null
        return try {
            cropped = Bitmap.createBitmap(fullFrame, x, y, w, h)
            // ML Kit requires InputImage dimensions >= 32x32.
            val ocrBitmap = if (w < MIN_MLKIT_DIMENSION || h < MIN_MLKIT_DIMENSION) {
                Bitmap.createScaledBitmap(
                    cropped,
                    maxOf(w, MIN_MLKIT_DIMENSION),
                    maxOf(h, MIN_MLKIT_DIMENSION),
                    true
                ).also { upscaled = it }
            } else {
                cropped
            }

            val text = recognizeBitmapText(ocrBitmap)
            evaluateText(text, condition)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            OcrEvaluationResult(passed = false, rawText = "")
        } finally {
            upscaled?.let { if (!it.isRecycled) it.recycle() }
            cropped?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private suspend fun recognizeBitmapText(bitmap: Bitmap): String {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        return suspendCancellableCoroutine { continuation ->
            recognizerLazy.value.process(inputImage)
                .addOnSuccessListener { visionText ->
                    if (continuation.isActive) {
                        continuation.resume(visionText.text.trim())
                    }
                }
                .addOnFailureListener { exception ->
                    if (continuation.isActive) {
                        continuation.resumeWithException(exception)
                    }
                }
        }
    }

    override fun close() {
        if (recognizerLazy.isInitialized()) {
            runCatching { recognizerLazy.value.close() }
        }
    }

    companion object {
        private const val MIN_MLKIT_DIMENSION = 32
        private const val EPSILON = 1e-6
        private const val MAX_REGEX_PATTERN_LENGTH = 128
        private const val MAX_OCR_REGEX_INPUT_LENGTH = 512
        private const val REGEX_TIMEOUT_MS = 25L

        private val NESTED_QUANTIFIER_REGEX = Regex("""(\+|\*|\?|\{\d+,?\d*\})\s*\)[\+\*\?\{]""")

        // Matches integers, comma-grouped numbers, decimals, and optional K/M/B suffixes.
        private val NUMBER_TOKEN_REGEX = Regex(
            """([+-]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?)\s*([KkMmBb])?"""
        )

        private class RegexTimeoutException : RuntimeException("OCR regex evaluation timed out")

        private class BoundedDeadlineCharSequence(
            private val delegate: CharSequence,
            private val deadlineNanoTime: Long
        ) : CharSequence {
            private var ops = 0

            override val length: Int
                get() = delegate.length

            override fun get(index: Int): Char {
                if ((ops++ and 0x3F) == 0 && System.nanoTime() > deadlineNanoTime) {
                    throw RegexTimeoutException()
                }
                return delegate[index]
            }

            override fun subSequence(startIndex: Int, endIndex: Int): CharSequence {
                return BoundedDeadlineCharSequence(delegate.subSequence(startIndex, endIndex), deadlineNanoTime)
            }

            override fun toString(): String = delegate.toString()
        }

        private fun evaluateBoundedRegex(pattern: String, rawText: String): Boolean {
            if (pattern.isEmpty() || pattern.length > MAX_REGEX_PATTERN_LENGTH) return false
            if (NESTED_QUANTIFIER_REGEX.containsMatchIn(pattern)) return false
            val boundedInput = if (rawText.length > MAX_OCR_REGEX_INPUT_LENGTH) {
                rawText.substring(0, MAX_OCR_REGEX_INPUT_LENGTH)
            } else {
                rawText
            }
            val deadlineNs = System.nanoTime() + (REGEX_TIMEOUT_MS * 1_000_000L)
            return runCatching {
                Regex(pattern).containsMatchIn(BoundedDeadlineCharSequence(boundedInput, deadlineNs))
            }.getOrDefault(false)
        }

        /**
         * Parses the first numeric token from [text], expanding `K` (1e3), `M` (1e6), and `B` (1e9).
         */
        fun parseNumericValue(text: String): Double? {
            val match = NUMBER_TOKEN_REGEX.find(text) ?: return null
            val rawNumber = match.groupValues[1].replace(",", "")
            val baseValue = rawNumber.toDoubleOrNull() ?: return null
            val multiplier = when (match.groupValues[2].uppercase()) {
                "K" -> 1_000.0
                "M" -> 1_000_000.0
                "B" -> 1_000_000_000.0
                else -> 1.0
            }
            return baseValue * multiplier
        }

        /**
         * Evaluates [condition] against recognized [rawText].
         */
        fun evaluateText(rawText: String, condition: OcrCondition): OcrEvaluationResult {
            val parsedNumber = parseNumericValue(rawText)
            val threshold = condition.numericThreshold
            val passed = when (condition.operator) {
                ComparisonOp.GT -> parsedNumber != null && threshold != null && parsedNumber > threshold
                ComparisonOp.GTE -> parsedNumber != null && threshold != null && parsedNumber >= threshold
                ComparisonOp.LT -> parsedNumber != null && threshold != null && parsedNumber < threshold
                ComparisonOp.LTE -> parsedNumber != null && threshold != null && parsedNumber <= threshold
                ComparisonOp.EQ -> when {
                    parsedNumber != null && threshold != null -> abs(parsedNumber - threshold) < EPSILON
                    condition.containsText != null ->
                        rawText.trim().equals(condition.containsText.trim(), ignoreCase = true)
                    else -> false
                }
                ComparisonOp.CONTAINS -> {
                    val needle = condition.containsText
                    !needle.isNullOrEmpty() && rawText.contains(needle, ignoreCase = true)
                }
                ComparisonOp.REGEX -> {
                    val pattern = condition.regexPattern
                    !pattern.isNullOrEmpty() && evaluateBoundedRegex(pattern, rawText)
                }
            }
            return OcrEvaluationResult(
                passed = passed,
                rawText = rawText,
                parsedNumber = parsedNumber
            )
        }
    }
}
