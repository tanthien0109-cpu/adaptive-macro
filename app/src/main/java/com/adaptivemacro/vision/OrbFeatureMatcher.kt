package com.adaptivemacro.vision

import android.graphics.Bitmap
import android.graphics.PointF
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.DMatch
import org.opencv.core.Mat
import org.opencv.core.MatOfDMatch
import org.opencv.core.MatOfKeyPoint
import org.opencv.core.Size
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.ORB
import org.opencv.imgcodecs.Imgcodecs
import org.opencv.imgproc.Imgproc
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import kotlin.math.roundToInt

/**
 * ORB descriptor extraction, compact Base64 serialization, Lowe's ratio matching,
 * and lighting-tolerant grayscale + Sobel edge normalized cross-correlation (`TM_CCOEFF_NORMED`)
 * with deterministic native `Mat` cleanup.
 */
class OrbFeatureMatcher {

    data class OrbFeatures(
        val descriptorsBase64: String,
        val keypointCount: Int
    )

    data class OrbMatchResult(
        val confidence: Float,
        val goodMatchCount: Int,
        val estimatedCenterInScene: PointF? = null
    )

    data class NccMatchResult(
        val score: Float,
        val topLeftX: Float,
        val topLeftY: Float,
        val templateWidth: Int,
        val templateHeight: Int
    )

    private val orbLocal = ThreadLocal.withInitial {
        ORB.create(ORB_N_FEATURES, ORB_SCALE_FACTOR, ORB_N_LEVELS)
    }

    private val matcherLocal = ThreadLocal.withInitial {
        BFMatcher.create(Core.NORM_HAMMING, false)
    }

    /**
     * Extracts ORB descriptors from [patchBitmap] and returns a Base64-encoded CV_8U matrix.
     */
    fun extract(patchBitmap: Bitmap): OrbFeatures {
        if (patchBitmap.isRecycled || patchBitmap.width <= 0 || patchBitmap.height <= 0) {
            return OrbFeatures("", 0)
        }
        if (!PerceptualHash.isOpenCvAvailable()) {
            return OrbFeatures("", 0)
        }

        var softBitmap: Bitmap? = null
        var srcMat: Mat? = null
        var grayMat: Mat? = null
        var maskMat: Mat? = null
        var keypoints: MatOfKeyPoint? = null
        var descriptors: Mat? = null
        var u8Descriptors: Mat? = null
        return try {
            val inputBitmap = toSupportedBitmap(patchBitmap).also {
                if (it !== patchBitmap) softBitmap = it
            }

            srcMat = Mat()
            Utils.bitmapToMat(inputBitmap, srcMat)
            if (srcMat.empty()) return OrbFeatures("", 0)

            grayMat = toGrayscaleMat(srcMat)
            maskMat = Mat()
            keypoints = MatOfKeyPoint()
            descriptors = Mat()

            orbLocal.get()?.detectAndCompute(grayMat, maskMat, keypoints, descriptors)

            val kpCount = keypoints.rows()
            if (descriptors.empty() || descriptors.rows() <= 0 || descriptors.cols() <= 0) {
                return OrbFeatures("", kpCount)
            }

            val matToSerialize = if (descriptors.type() == CvType.CV_8U) {
                descriptors
            } else {
                Mat().also {
                    u8Descriptors = it
                    descriptors.convertTo(it, CvType.CV_8U)
                }
            }

            val encoded = serializeDescriptors(matToSerialize)
            OrbFeatures(descriptorsBase64 = encoded, keypointCount = descriptors.rows())
        } catch (_: UnsatisfiedLinkError) {
            OrbFeatures("", 0)
        } finally {
            u8Descriptors?.release()
            descriptors?.release()
            keypoints?.release()
            maskMat?.release()
            grayMat?.release()
            srcMat?.release()
            softBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /**
     * Matches serialized template ORB descriptors against [searchBitmap] using
     * BFMatcher(NORM_HAMMING) + knnMatch(k=2) with Lowe's ratio test (0.75f).
     */
    fun match(
        searchBitmap: Bitmap,
        templateDescriptorsBase64: String,
        templateKeypointCount: Int
    ): OrbMatchResult {
        if (searchBitmap.isRecycled || searchBitmap.width <= 0 || searchBitmap.height <= 0) {
            return OrbMatchResult(confidence = 0f, goodMatchCount = 0)
        }
        if (templateDescriptorsBase64.isBlank() || templateKeypointCount <= 0) {
            return OrbMatchResult(confidence = 0f, goodMatchCount = 0)
        }
        if (!PerceptualHash.isOpenCvAvailable()) {
            return OrbMatchResult(confidence = 0f, goodMatchCount = 0)
        }

        var softBitmap: Bitmap? = null
        var templateDesc: Mat? = null
        var sceneSrc: Mat? = null
        var sceneGray: Mat? = null
        var maskMat: Mat? = null
        var sceneKeypoints: MatOfKeyPoint? = null
        var sceneDesc: Mat? = null
        val knnMatches = mutableListOf<MatOfDMatch>()

        return try {
            templateDesc = deserializeDescriptors(templateDescriptorsBase64)
                ?: return OrbMatchResult(confidence = 0f, goodMatchCount = 0)

            val inputBitmap = toSupportedBitmap(searchBitmap).also {
                if (it !== searchBitmap) softBitmap = it
            }

            sceneSrc = Mat()
            Utils.bitmapToMat(inputBitmap, sceneSrc)
            if (sceneSrc.empty()) return OrbMatchResult(confidence = 0f, goodMatchCount = 0)

            sceneGray = toGrayscaleMat(sceneSrc)
            maskMat = Mat()
            sceneKeypoints = MatOfKeyPoint()
            sceneDesc = Mat()

            orbLocal.get()?.detectAndCompute(sceneGray, maskMat, sceneKeypoints, sceneDesc)

            if (sceneDesc.empty() || sceneDesc.rows() < 2 || templateDesc.empty()) {
                return OrbMatchResult(confidence = 0f, goodMatchCount = 0)
            }

            matcherLocal.get()?.knnMatch(templateDesc, sceneDesc, knnMatches, 2)

            val goodMatches = ArrayList<DMatch>(knnMatches.size)
            for (matchSet in knnMatches) {
                val pair = matchSet.toArray()
                if (pair.size >= 2 && pair[0].distance < LOWES_RATIO * pair[1].distance) {
                    goodMatches.add(pair[0])
                }
            }

            if (goodMatches.isEmpty()) {
                return OrbMatchResult(confidence = 0f, goodMatchCount = 0)
            }

            val kpArray = sceneKeypoints.toArray()
            val xs = ArrayList<Float>(goodMatches.size)
            val ys = ArrayList<Float>(goodMatches.size)
            var distanceSum = 0f
            for (dm in goodMatches) {
                distanceSum += dm.distance
                val idx = dm.trainIdx
                if (idx in kpArray.indices) {
                    val pt = kpArray[idx].pt
                    xs.add(pt.x.toFloat())
                    ys.add(pt.y.toFloat())
                }
            }

            val denominator = minOf(templateDesc.rows(), templateKeypointCount).coerceAtLeast(1)
            val matchRatio = (goodMatches.size.toFloat() / denominator.toFloat()).coerceIn(0f, 1f)
            val avgDistance = distanceSum / goodMatches.size
            val distanceQuality = (1f - (avgDistance / 96f)).coerceIn(0f, 1f)
            val absoluteSupport = (goodMatches.size.toFloat() / MIN_RELIABLE_GOOD_MATCHES).coerceIn(0f, 1f)
            val confidence = (0.55f * matchRatio + 0.25f * distanceQuality + 0.20f * absoluteSupport)
                .coerceIn(0f, 1f)

            val center = if (xs.isNotEmpty() && ys.isNotEmpty()) {
                xs.sort()
                ys.sort()
                PointF(xs[xs.size / 2], ys[ys.size / 2])
            } else {
                null
            }

            OrbMatchResult(
                confidence = confidence,
                goodMatchCount = goodMatches.size,
                estimatedCenterInScene = center
            )
        } catch (_: UnsatisfiedLinkError) {
            OrbMatchResult(confidence = 0f, goodMatchCount = 0)
        } finally {
            for (matchMat in knnMatches) {
                matchMat.release()
            }
            sceneDesc?.release()
            sceneKeypoints?.release()
            maskMat?.release()
            sceneGray?.release()
            sceneSrc?.release()
            templateDesc?.release()
            softBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /**
     * Normalized cross-correlation verification (`TM_CCOEFF_NORMED`) between two in-memory bitmaps.
     */
    fun matchTemplateNcc(sceneBitmap: Bitmap, templateBitmap: Bitmap): NccMatchResult? {
        if (sceneBitmap.isRecycled || templateBitmap.isRecycled) return null
        if (sceneBitmap.width < templateBitmap.width || sceneBitmap.height < templateBitmap.height) {
            return null
        }
        if (!PerceptualHash.isOpenCvAvailable()) return null

        var softScene: Bitmap? = null
        var softTemplate: Bitmap? = null
        var sceneMat: Mat? = null
        var templateMat: Mat? = null
        var grayScene: Mat? = null
        var grayTemplate: Mat? = null
        var resultMat: Mat? = null

        return try {
            val sceneInput = toSupportedBitmap(sceneBitmap).also {
                if (it !== sceneBitmap) softScene = it
            }
            val templateInput = toSupportedBitmap(templateBitmap).also {
                if (it !== templateBitmap) softTemplate = it
            }

            sceneMat = Mat()
            templateMat = Mat()
            Utils.bitmapToMat(sceneInput, sceneMat)
            Utils.bitmapToMat(templateInput, templateMat)
            if (sceneMat.empty() || templateMat.empty()) return null

            grayScene = toGrayscaleMat(sceneMat)
            grayTemplate = toGrayscaleMat(templateMat)

            val resCols = grayScene.cols() - grayTemplate.cols() + 1
            val resRows = grayScene.rows() - grayTemplate.rows() + 1
            if (resCols <= 0 || resRows <= 0) return null

            resultMat = Mat(resRows, resCols, CvType.CV_32FC1)
            Imgproc.matchTemplate(grayScene, grayTemplate, resultMat, Imgproc.TM_CCOEFF_NORMED)

            val minMax = Core.minMaxLoc(resultMat)
            val score = minMax.maxVal.toFloat().let { if (it.isNaN()) 0f else it.coerceIn(0f, 1f) }
            NccMatchResult(
                score = score,
                topLeftX = minMax.maxLoc.x.toFloat(),
                topLeftY = minMax.maxLoc.y.toFloat(),
                templateWidth = grayTemplate.cols(),
                templateHeight = grayTemplate.rows()
            )
        } catch (_: UnsatisfiedLinkError) {
            null
        } finally {
            resultMat?.release()
            grayTemplate?.release()
            grayScene?.release()
            templateMat?.release()
            sceneMat?.release()
            softTemplate?.let { if (!it.isRecycled) it.recycle() }
            softScene?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    /**
     * Loads a persisted grayscale template PNG from [templateFile], scales it proportionally
     * by [scale] (or multi-scale search `[0.88, 1.0, 1.12]` when [multiScaleSearch] is true),
     * and runs grayscale + Sobel gradient-magnitude `TM_CCOEFF_NORMED` matching for day/night 3D invariance.
     */
    fun matchTemplateNccFromFile(
        sceneBitmap: Bitmap,
        templateFile: File,
        scale: Double,
        useLightingTolerantEdges: Boolean = true,
        multiScaleSearch: Boolean = false
    ): NccMatchResult? {
        if (sceneBitmap.isRecycled || sceneBitmap.width <= 0 || sceneBitmap.height <= 0) return null
        if (!templateFile.isFile || !PerceptualHash.isOpenCvAvailable()) return null

        var softScene: Bitmap? = null
        var sceneMat: Mat? = null
        var grayScene: Mat? = null
        var sceneEdges: Mat? = null
        var rawTemplate: Mat? = null

        return try {
            rawTemplate = Imgcodecs.imread(templateFile.absolutePath, Imgcodecs.IMREAD_GRAYSCALE)
            if (rawTemplate.empty() || rawTemplate.cols() <= 0 || rawTemplate.rows() <= 0) {
                return null
            }

            val sceneInput = toSupportedBitmap(sceneBitmap).also {
                if (it !== sceneBitmap) softScene = it
            }
            sceneMat = Mat()
            Utils.bitmapToMat(sceneInput, sceneMat)
            if (sceneMat.empty()) return null

            grayScene = toGrayscaleMat(sceneMat)
            if (grayScene.cols() <= 0 || grayScene.rows() <= 0) return null

            if (useLightingTolerantEdges) {
                sceneEdges = computeSobelMagnitude(grayScene)
            }

            val baseScale = if (scale.isFinite() && scale > 0.0) scale else 1.0
            val candidateScales = if (multiScaleSearch) {
                doubleArrayOf(baseScale * 0.88, baseScale, baseScale * 1.12)
            } else {
                doubleArrayOf(baseScale)
            }

            var bestMatch: NccMatchResult? = null
            for (candScale in candidateScales) {
                val match = matchSingleScale(
                    grayScene = grayScene,
                    sceneEdges = sceneEdges,
                    rawTemplate = rawTemplate,
                    requestedScale = candScale,
                    useLightingTolerantEdges = useLightingTolerantEdges
                )
                if (match != null && (bestMatch == null || match.score > bestMatch.score)) {
                    bestMatch = match
                }
            }
            bestMatch
        } catch (_: UnsatisfiedLinkError) {
            null
        } finally {
            sceneEdges?.release()
            rawTemplate?.release()
            grayScene?.release()
            sceneMat?.release()
            softScene?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun matchSingleScale(
        grayScene: Mat,
        sceneEdges: Mat?,
        rawTemplate: Mat,
        requestedScale: Double,
        useLightingTolerantEdges: Boolean
    ): NccMatchResult? {
        val effectiveScale = minOf(
            requestedScale,
            grayScene.cols().toDouble() / rawTemplate.cols().toDouble(),
            grayScene.rows().toDouble() / rawTemplate.rows().toDouble()
        )
        if (!effectiveScale.isFinite() || effectiveScale <= 0.0) return null

        val targetW = (rawTemplate.cols() * effectiveScale)
            .roundToInt()
            .coerceIn(1, grayScene.cols())
        val targetH = (rawTemplate.rows() * effectiveScale)
            .roundToInt()
            .coerceIn(1, grayScene.rows())

        var scaledTemplate: Mat? = null
        var grayResult: Mat? = null
        var tplEdges: Mat? = null
        var edgeResult: Mat? = null

        return try {
            val templateToMatch = if (targetW == rawTemplate.cols() && targetH == rawTemplate.rows()) {
                rawTemplate
            } else {
                val interp = if (targetW < rawTemplate.cols() || targetH < rawTemplate.rows()) {
                    Imgproc.INTER_AREA
                } else {
                    Imgproc.INTER_LINEAR
                }
                Mat().also {
                    scaledTemplate = it
                    Imgproc.resize(
                        rawTemplate,
                        it,
                        Size(targetW.toDouble(), targetH.toDouble()),
                        0.0,
                        0.0,
                        interp
                    )
                }
            }

            val resCols = grayScene.cols() - templateToMatch.cols() + 1
            val resRows = grayScene.rows() - templateToMatch.rows() + 1
            if (resCols <= 0 || resRows <= 0) return null

            grayResult = Mat(resRows, resCols, CvType.CV_32FC1)
            Imgproc.matchTemplate(grayScene, templateToMatch, grayResult, Imgproc.TM_CCOEFF_NORMED)
            val grayMinMax = Core.minMaxLoc(grayResult)
            val grayScore = grayMinMax.maxVal.toFloat().let { if (it.isNaN()) 0f else it.coerceIn(0f, 1f) }

            var finalScore = grayScore
            var bestX = grayMinMax.maxLoc.x.toFloat()
            var bestY = grayMinMax.maxLoc.y.toFloat()

            if (useLightingTolerantEdges && sceneEdges != null) {
                tplEdges = computeSobelMagnitude(templateToMatch)
                edgeResult = Mat(resRows, resCols, CvType.CV_32FC1)
                Imgproc.matchTemplate(sceneEdges, tplEdges, edgeResult, Imgproc.TM_CCOEFF_NORMED)
                val edgeMinMax = Core.minMaxLoc(edgeResult)
                val edgeScore = edgeMinMax.maxVal.toFloat().let { if (it.isNaN()) 0f else it.coerceIn(0f, 1f) }

                // Boost illumination-shifted matches (day/night 3D) while capping against edge-only noise.
                val blended = 0.50f * grayScore + 0.50f * edgeScore
                val capped = minOf(blended, grayScore + MAX_EDGE_LIGHTING_BOOST)
                if (capped > finalScore) {
                    finalScore = capped.coerceIn(0f, 1f)
                    if (grayScore < 0.72f && edgeScore > grayScore + 0.10f) {
                        bestX = edgeMinMax.maxLoc.x.toFloat()
                        bestY = edgeMinMax.maxLoc.y.toFloat()
                    }
                }
            }

            NccMatchResult(
                score = finalScore,
                topLeftX = bestX,
                topLeftY = bestY,
                templateWidth = templateToMatch.cols(),
                templateHeight = templateToMatch.rows()
            )
        } finally {
            edgeResult?.release()
            tplEdges?.release()
            grayResult?.release()
            scaledTemplate?.release()
        }
    }

    private fun computeSobelMagnitude(grayMat: Mat): Mat {
        var gradX: Mat? = null
        var gradY: Mat? = null
        var absX: Mat? = null
        var absY: Mat? = null
        val combined = Mat()
        return try {
            gradX = Mat()
            gradY = Mat()
            absX = Mat()
            absY = Mat()
            Imgproc.Sobel(grayMat, gradX, CvType.CV_16S, 1, 0, 3)
            Imgproc.Sobel(grayMat, gradY, CvType.CV_16S, 0, 1, 3)
            Core.convertScaleAbs(gradX, absX)
            Core.convertScaleAbs(gradY, absY)
            Core.addWeighted(absX, 0.5, absY, 0.5, 0.0, combined)
            combined
        } catch (t: Throwable) {
            combined.release()
            throw t
        } finally {
            absY?.release()
            absX?.release()
            gradY?.release()
            gradX?.release()
        }
    }

    /**
     * Serializes a CV_8U descriptor [Mat] as 4-byte int rows + 4-byte int cols + raw bytes (Base64).
     */
    fun serializeDescriptors(descriptors: Mat): String {
        if (descriptors.empty() || descriptors.rows() <= 0 || descriptors.cols() <= 0) {
            return ""
        }
        val rows = descriptors.rows()
        val cols = descriptors.cols()
        val byteCount = rows * cols
        val rawBytes = ByteArray(byteCount)
        descriptors.get(0, 0, rawBytes)

        val buffer = ByteBuffer.allocate(8 + byteCount).order(ByteOrder.BIG_ENDIAN)
        buffer.putInt(rows)
        buffer.putInt(cols)
        buffer.put(rawBytes)
        return Base64.getEncoder().encodeToString(buffer.array())
    }

    /**
     * Deserializes a Base64 string produced by [serializeDescriptors] back into a CV_8U [Mat].
     * Caller owns the returned [Mat] and MUST call `release()` in a `finally` block.
     */
    fun deserializeDescriptors(base64: String): Mat? {
        if (base64.isBlank() || base64.length > MAX_BASE64_LENGTH) return null
        val decoded = try {
            Base64.getDecoder().decode(base64)
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (decoded.size <= 8) return null

        val buffer = ByteBuffer.wrap(decoded).order(ByteOrder.BIG_ENDIAN)
        val rows = buffer.int
        val cols = buffer.int
        if (rows !in 1..MAX_DESERIALIZED_ORB_ROWS || cols != ORB_DESCRIPTOR_COLS) return null

        val expectedPayload = rows.toLong() * cols.toLong()
        if (expectedPayload <= 0L || expectedPayload != (decoded.size - 8).toLong()) {
            return null
        }

        val rawBytes = ByteArray(expectedPayload.toInt())
        buffer.get(rawBytes)

        val mat = Mat(rows, cols, CvType.CV_8U)
        mat.put(0, 0, rawBytes)
        return mat
    }

    private fun toSupportedBitmap(bitmap: Bitmap): Bitmap {
        return if (bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGB_565) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    private fun toGrayscaleMat(src: Mat): Mat {
        val gray = Mat()
        when (src.channels()) {
            4 -> Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
            3 -> Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGB2GRAY)
            1 -> src.copyTo(gray)
            else -> Imgproc.cvtColor(src, gray, Imgproc.COLOR_RGBA2GRAY)
        }
        return gray
    }

    companion object {
        private const val ORB_N_FEATURES = 250
        private const val ORB_SCALE_FACTOR = 1.2f
        private const val ORB_N_LEVELS = 4
        private const val LOWES_RATIO = 0.75f
        private const val MIN_RELIABLE_GOOD_MATCHES = 6f
        private const val MAX_EDGE_LIGHTING_BOOST = 0.25f
        private const val MAX_BASE64_LENGTH = 65_536
        private const val MAX_DESERIALIZED_ORB_ROWS = 500
        private const val ORB_DESCRIPTOR_COLS = 32
    }
}
