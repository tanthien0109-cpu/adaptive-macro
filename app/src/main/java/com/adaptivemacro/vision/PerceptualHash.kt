package com.adaptivemacro.vision

import android.graphics.Bitmap
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Computes 64-bit DCT perceptual hashes (pHash), fast 64-bit Tier-0 difference hashes (dHash),
 * and Hamming distances. Uses OpenCV when native libraries are loaded, with pure-Kotlin fallbacks
 * so JVM unit tests run deterministically.
 */
object PerceptualHash {

    private const val DCT_INPUT_SIZE = 32
    private const val HASH_BLOCK_SIZE = 8
    private const val DHASH_WIDTH = 9
    private const val DHASH_HEIGHT = 8

    // Precomputed orthonormal 1D DCT-II basis for N = 32, k in 0..7.
    private val dctCosineTable: Array<DoubleArray> by lazy {
        val n = DCT_INPUT_SIZE.toDouble()
        val c0 = sqrt(1.0 / n)
        val ck = sqrt(2.0 / n)
        Array(HASH_BLOCK_SIZE) { k ->
            val scale = if (k == 0) c0 else ck
            DoubleArray(DCT_INPUT_SIZE) { x ->
                scale * cos(Math.PI * (2.0 * x + 1.0) * k / (2.0 * n))
            }
        }
    }

    /**
     * Computes a fast Tier-0 64-bit horizontal gradient difference hash (dHash) over 9x8 grayscale.
     */
    fun computeDHash(bitmap: Bitmap): Long {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return 0L
        }
        return if (isOpenCvAvailable()) {
            try {
                computeDHashWithOpenCv(bitmap)
            } catch (_: UnsatisfiedLinkError) {
                computeDHashPureKotlin(bitmap)
            }
        } else {
            computeDHashPureKotlin(bitmap)
        }
    }

    fun computeDHashFromGray9x8(gray9x8: IntArray): Long {
        require(gray9x8.size == DHASH_WIDTH * DHASH_HEIGHT) {
            "Expected ${DHASH_WIDTH * DHASH_HEIGHT} pixels, got ${gray9x8.size}"
        }
        var hash = 0L
        for (row in 0 until DHASH_HEIGHT) {
            val rowOffset = row * DHASH_WIDTH
            for (col in 0 until HASH_BLOCK_SIZE) {
                if (gray9x8[rowOffset + col] > gray9x8[rowOffset + col + 1]) {
                    hash = hash or (1L shl (row * HASH_BLOCK_SIZE + col))
                }
            }
        }
        return hash
    }

    fun computeDHashFromGray9x8(gray9x8: ByteArray): Long {
        require(gray9x8.size == DHASH_WIDTH * DHASH_HEIGHT) {
            "Expected ${DHASH_WIDTH * DHASH_HEIGHT} bytes, got ${gray9x8.size}"
        }
        var hash = 0L
        for (row in 0 until DHASH_HEIGHT) {
            val rowOffset = row * DHASH_WIDTH
            for (col in 0 until HASH_BLOCK_SIZE) {
                val left = gray9x8[rowOffset + col].toInt() and 0xFF
                val right = gray9x8[rowOffset + col + 1].toInt() and 0xFF
                if (left > right) {
                    hash = hash or (1L shl (row * HASH_BLOCK_SIZE + col))
                }
            }
        }
        return hash
    }

    /**
     * Computes a 64-bit DCT perceptual hash of [bitmap].
     */
    fun compute(bitmap: Bitmap): Long {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return 0L
        }
        return if (isOpenCvAvailable()) {
            try {
                computeWithOpenCv(bitmap)
            } catch (_: UnsatisfiedLinkError) {
                computePureKotlin(bitmap)
            }
        } else {
            computePureKotlin(bitmap)
        }
    }

    /**
     * Computes a 64-bit pHash directly from a row-major 32x32 grayscale array.
     */
    fun computeFromGrayscale32x32(gray32x32: DoubleArray): Long {
        require(gray32x32.size == DCT_INPUT_SIZE * DCT_INPUT_SIZE) {
            "Expected ${DCT_INPUT_SIZE * DCT_INPUT_SIZE} pixels, got ${gray32x32.size}"
        }
        val rowDct = DoubleArray(DCT_INPUT_SIZE * HASH_BLOCK_SIZE)
        for (y in 0 until DCT_INPUT_SIZE) {
            val rowOffset = y * DCT_INPUT_SIZE
            val outOffset = y * HASH_BLOCK_SIZE
            for (u in 0 until HASH_BLOCK_SIZE) {
                val basis = dctCosineTable[u]
                var sum = 0.0
                for (x in 0 until DCT_INPUT_SIZE) {
                    sum += gray32x32[rowOffset + x] * basis[x]
                }
                rowDct[outOffset + u] = sum
            }
        }

        val block8x8 = DoubleArray(HASH_BLOCK_SIZE * HASH_BLOCK_SIZE)
        for (v in 0 until HASH_BLOCK_SIZE) {
            val basis = dctCosineTable[v]
            for (u in 0 until HASH_BLOCK_SIZE) {
                var sum = 0.0
                for (y in 0 until DCT_INPUT_SIZE) {
                    sum += rowDct[y * HASH_BLOCK_SIZE + u] * basis[y]
                }
                block8x8[v * HASH_BLOCK_SIZE + u] = sum
            }
        }
        return encodeTopLeftDctBlock(block8x8)
    }

    /**
     * Returns the Hamming distance (differing bit count in 0..64) between two 64-bit hashes.
     */
    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    internal fun isOpenCvAvailable(): Boolean = try {
        Core.getTickCount()
        true
    } catch (_: UnsatisfiedLinkError) {
        false
    } catch (_: Throwable) {
        false
    }

    private fun computeDHashWithOpenCv(bitmap: Bitmap): Long {
        var softBitmap: Bitmap? = null
        var srcMat: Mat? = null
        var grayMat: Mat? = null
        var resizedMat: Mat? = null
        try {
            val inputBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGB_565) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { softBitmap = it }
            }
            srcMat = Mat()
            Utils.bitmapToMat(inputBitmap, srcMat)
            if (srcMat.empty()) return 0L

            grayMat = Mat()
            when (srcMat.channels()) {
                4 -> Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_RGBA2GRAY)
                3 -> Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_RGB2GRAY)
                1 -> srcMat.copyTo(grayMat)
                else -> Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_RGBA2GRAY)
            }

            resizedMat = Mat()
            Imgproc.resize(
                grayMat,
                resizedMat,
                Size(DHASH_WIDTH.toDouble(), DHASH_HEIGHT.toDouble()),
                0.0,
                0.0,
                Imgproc.INTER_AREA
            )
            val bytes = ByteArray(DHASH_WIDTH * DHASH_HEIGHT)
            resizedMat.get(0, 0, bytes)
            return computeDHashFromGray9x8(bytes)
        } finally {
            resizedMat?.release()
            grayMat?.release()
            srcMat?.release()
            softBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun computeDHashPureKotlin(bitmap: Bitmap): Long {
        var scaled: Bitmap? = null
        var soft: Bitmap? = null
        try {
            val baseBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGB_565) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { soft = it }
            }
            val target = if (baseBitmap.width == DHASH_WIDTH && baseBitmap.height == DHASH_HEIGHT) {
                baseBitmap
            } else {
                Bitmap.createScaledBitmap(baseBitmap, DHASH_WIDTH, DHASH_HEIGHT, true)
                    .also { scaled = it }
            }
            val argb = IntArray(DHASH_WIDTH * DHASH_HEIGHT)
            target.getPixels(argb, 0, DHASH_WIDTH, 0, 0, DHASH_WIDTH, DHASH_HEIGHT)
            val gray = IntArray(argb.size)
            for (i in argb.indices) {
                val px = argb[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                gray[i] = (299 * r + 587 * g + 114 * b) / 1000
            }
            return computeDHashFromGray9x8(gray)
        } finally {
            scaled?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
            soft?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
        }
    }

    private fun computeWithOpenCv(bitmap: Bitmap): Long {
        var softBitmap: Bitmap? = null
        var srcMat: Mat? = null
        var grayMat: Mat? = null
        var resizedMat: Mat? = null
        var floatMat: Mat? = null
        var dctMat: Mat? = null
        try {
            val inputBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGB_565) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { softBitmap = it }
            }

            srcMat = Mat()
            Utils.bitmapToMat(inputBitmap, srcMat)
            if (srcMat.empty()) return 0L

            grayMat = Mat()
            when (srcMat.channels()) {
                4 -> Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_RGBA2GRAY)
                3 -> Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_RGB2GRAY)
                1 -> srcMat.copyTo(grayMat)
                else -> Imgproc.cvtColor(srcMat, grayMat, Imgproc.COLOR_RGBA2GRAY)
            }

            resizedMat = Mat()
            Imgproc.resize(
                grayMat,
                resizedMat,
                Size(DCT_INPUT_SIZE.toDouble(), DCT_INPUT_SIZE.toDouble()),
                0.0,
                0.0,
                Imgproc.INTER_AREA
            )

            floatMat = Mat()
            resizedMat.convertTo(floatMat, CvType.CV_32F)

            dctMat = Mat()
            Core.dct(floatMat, dctMat)

            val block8x8 = DoubleArray(HASH_BLOCK_SIZE * HASH_BLOCK_SIZE)
            val pixelBuf = FloatArray(1)
            for (r in 0 until HASH_BLOCK_SIZE) {
                for (c in 0 until HASH_BLOCK_SIZE) {
                    dctMat.get(r, c, pixelBuf)
                    block8x8[r * HASH_BLOCK_SIZE + c] = pixelBuf[0].toDouble()
                }
            }
            return encodeTopLeftDctBlock(block8x8)
        } finally {
            dctMat?.release()
            floatMat?.release()
            resizedMat?.release()
            grayMat?.release()
            srcMat?.release()
            softBitmap?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun computePureKotlin(bitmap: Bitmap): Long {
        var scaled: Bitmap? = null
        var soft: Bitmap? = null
        try {
            val baseBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGB_565) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { soft = it }
            }
            val target = if (baseBitmap.width == DCT_INPUT_SIZE && baseBitmap.height == DCT_INPUT_SIZE) {
                baseBitmap
            } else {
                Bitmap.createScaledBitmap(baseBitmap, DCT_INPUT_SIZE, DCT_INPUT_SIZE, true)
                    .also { scaled = it }
            }
            val argb = IntArray(DCT_INPUT_SIZE * DCT_INPUT_SIZE)
            target.getPixels(argb, 0, DCT_INPUT_SIZE, 0, 0, DCT_INPUT_SIZE, DCT_INPUT_SIZE)

            val gray = DoubleArray(argb.size)
            for (i in argb.indices) {
                val px = argb[i]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                gray[i] = 0.299 * r + 0.587 * g + 0.114 * b
            }
            return computeFromGrayscale32x32(gray)
        } finally {
            scaled?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
            soft?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
        }
    }

    /**
     * Thresholds the 63 AC coefficients (indices 1..63 of the top-left 8x8 DCT block)
     * against their median to produce an illumination-invariant 64-bit hash.
     */
    private fun encodeTopLeftDctBlock(block8x8: DoubleArray): Long {
        val acValues = block8x8.copyOfRange(1, HASH_BLOCK_SIZE * HASH_BLOCK_SIZE)
        acValues.sort()
        val median = acValues[acValues.size / 2]

        var hash = 0L
        for (i in 1 until block8x8.size) {
            if (block8x8[i] > median) {
                hash = hash or (1L shl i)
            }
        }
        return hash
    }
}
