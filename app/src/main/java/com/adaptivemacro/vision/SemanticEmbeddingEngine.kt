package com.adaptivemacro.vision

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.Closeable
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Tier-2 on-device semantic embedding engine backed by LiteRT (TFLite) [Interpreter].
 *
 * All [Interpreter] creation, inference, and native cleanup run exclusively on a dedicated
 * single-threaded [ExecutorService] (`AdaptiveMacro-LiteRT`) for deterministic thread isolation.
 */
class SemanticEmbeddingEngine(
    context: Context,
    modelAssetName: String = DEFAULT_MODEL_ASSET,
    private val capabilityProfile: DeviceCapabilityProfile = DeviceCapabilityProfile.detect(context),
    private val crashSentinel: GpuDelegateCrashSentinel = GpuDelegateCrashSentinel(context),
    private val onInitialized: (() -> Unit)? = null
) : Closeable {

    private val appContext = context.applicationContext
    private val liteRtExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "AdaptiveMacro-LiteRT").apply { isDaemon = true }
    }

    private var modelBuffer: ByteBuffer? = null
    private var interpreter: Interpreter? = null
    private var gpuDelegate: GpuDelegate? = null
    private var usingGpuDelegate: Boolean = false
    private var gpuFirstInferenceVerified: Boolean = false

    private var inputWidth: Int = DEFAULT_INPUT_SIZE
    private var inputHeight: Int = DEFAULT_INPUT_SIZE
    private var inputDataType: DataType = DataType.FLOAT32
    private var inputQuantScale: Float = 0f
    private var inputQuantZeroPoint: Int = 0

    private var outputDataType: DataType = DataType.FLOAT32
    private var outputQuantScale: Float = 0f
    private var outputQuantZeroPoint: Int = 0
    private var embeddingDim: Int = DEFAULT_EMBEDDING_DIM

    private var inputBuffer: ByteBuffer? = null
    private var outputByteBuffer: ByteBuffer? = null
    private var outputScratch: FloatArray = FloatArray(DEFAULT_EMBEDDING_DIM)
    private var pixelScratch: IntArray = IntArray(DEFAULT_INPUT_SIZE * DEFAULT_INPUT_SIZE)

    @Volatile
    var isAvailable: Boolean = false
        private set

    @Volatile
    var activeDelegateName: String = "uninitialized"
        private set

    @Volatile
    var activeDelegateShortLabel: String = "Initializing"
        private set

    @Volatile
    var inputTensorSummary: String = ""
        private set

    @Volatile
    var outputTensorSummary: String = ""
        private set

    @Volatile
    var lastInferenceMs: Long = 0L
        private set

    @Volatile
    private var initCompleted: Boolean = false

    @Volatile
    private var closed: Boolean = false

    val sentinelStatusLabel: String
        get() = crashSentinel.statusLabel(capabilityProfile.delegatePreference)

    init {
        liteRtExecutor.execute {
            try {
                if (!closed) {
                    initializeOnLiteRtThread(modelAssetName)
                }
            } finally {
                initCompleted = true
                runCatching { onInitialized?.invoke() }
            }
        }
    }

    private fun initializeOnLiteRtThread(modelAssetName: String) {
        val loadedBuffer = loadModelFromAssets(appContext, modelAssetName)
        if (loadedBuffer == null) {
            activeDelegateName = "disabled (model asset '$modelAssetName' absent)"
            activeDelegateShortLabel = "Missing Model"
            isAvailable = false
            Log.i(
                TAG,
                "Tier 2 backend: $activeDelegateName (tier=${capabilityProfile.tier}, planned=${capabilityProfile.delegatePreference})"
            )
            return
        }
        modelBuffer = loadedBuffer

        val initialized = when (capabilityProfile.delegatePreference) {
            LiteRtDelegatePreference.XNNPACK_CPU -> {
                activeDelegateName = "XNNPACK_CPU (${capabilityProfile.cpuThreads} threads)"
                activeDelegateShortLabel = "XNNPACK_CPU"
                tryCreateWithCpuXnnpack(loadedBuffer, capabilityProfile.cpuThreads)
            }

            LiteRtDelegatePreference.GPU_FP16_WITH_XNNPACK_FALLBACK -> {
                if (crashSentinel.shouldAttemptGpu()) {
                    tryCreateWithGpu(loadedBuffer)?.also {
                        usingGpuDelegate = true
                        activeDelegateName = "GPU_FP16 (crash-guarded)"
                        activeDelegateShortLabel = "GPU_FP16"
                    } ?: run {
                        activeDelegateName = "XNNPACK_CPU (${capabilityProfile.cpuThreads} threads, GPU fallback)"
                        activeDelegateShortLabel = "XNNPACK_CPU"
                        tryCreateWithCpuXnnpack(loadedBuffer, capabilityProfile.cpuThreads)
                    }
                } else {
                    activeDelegateName = "XNNPACK_CPU (${capabilityProfile.cpuThreads} threads, GPU sentinel blacklisted)"
                    activeDelegateShortLabel = "XNNPACK_CPU"
                    tryCreateWithCpuXnnpack(loadedBuffer, capabilityProfile.cpuThreads)
                }
            }
        }

        if (initialized == null) {
            activeDelegateName = "unavailable"
            activeDelegateShortLabel = "Unavailable"
            isAvailable = false
            Log.w(TAG, "Tier 2 backend: unavailable (delegate init failed for '$modelAssetName')")
            return
        }

        configureInterpreterBuffers(initialized)
    }

    private fun configureInterpreterBuffers(initialized: Interpreter): Boolean {
        return try {
            val inTensor = initialized.getInputTensor(0)
            val inShape = inTensor.shape()
            if (inShape.size >= 3) {
                inputHeight = inShape[1].coerceAtLeast(1)
                inputWidth = inShape[2].coerceAtLeast(1)
            }
            inputDataType = inTensor.dataType()
            val inQuant = inTensor.quantizationParams()
            inputQuantScale = inQuant.scale
            inputQuantZeroPoint = inQuant.zeroPoint

            val outTensor = initialized.getOutputTensor(0)
            val outShape = outTensor.shape()
            outputDataType = outTensor.dataType()
            val outQuant = outTensor.quantizationParams()
            outputQuantScale = outQuant.scale
            outputQuantZeroPoint = outQuant.zeroPoint
            embeddingDim = outTensor.numElements().coerceAtLeast(1)

            inputBuffer = ByteBuffer
                .allocateDirect(inTensor.numBytes().coerceAtLeast(1))
                .order(ByteOrder.nativeOrder())
            outputByteBuffer = ByteBuffer
                .allocateDirect(outTensor.numBytes().coerceAtLeast(4))
                .order(ByteOrder.nativeOrder())
            outputScratch = FloatArray(embeddingDim)
            pixelScratch = IntArray(inputWidth * inputHeight)

            inputTensorSummary = "${inShape.joinToString("x")} ($inputDataType)"
            outputTensorSummary = "${outShape.joinToString("x")} ($outputDataType)"
            interpreter = initialized
            isAvailable = true
            Log.i(
                TAG,
                "Tier 2 backend initialized on LiteRT thread: $activeDelegateName " +
                    "(tier=${capabilityProfile.tier}, input=$inputTensorSummary, output=$outputTensorSummary, dim=$embeddingDim)"
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to inspect LiteRT tensor shapes; disabling semantic embeddings", t)
            if (usingGpuDelegate) {
                crashSentinel.markGpuFailed()
            }
            releaseInterpreterOnly()
            activeDelegateShortLabel = "Unavailable"
            isAvailable = false
            false
        }
    }

    private fun loadModelFromAssets(context: Context, assetName: String): ByteBuffer? {
        try {
            context.assets.openFd(assetName).use { afd ->
                FileInputStream(afd.fileDescriptor).use { fis ->
                    return fis.channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        afd.startOffset,
                        afd.declaredLength
                    )
                }
            }
        } catch (_: IOException) {
            // Fall through to stream read (compressed assets or missing files).
        } catch (_: Throwable) {
            return null
        }

        return try {
            context.assets.open(assetName).use { stream ->
                val bytes = stream.readBytes()
                ByteBuffer.allocateDirect(bytes.size)
                    .order(ByteOrder.nativeOrder())
                    .apply {
                        put(bytes)
                        rewind()
                    }
            }
        } catch (_: IOException) {
            null
        } catch (t: Throwable) {
            Log.w(TAG, "Unable to load '$assetName'; Tier 2 disabled.", t)
            null
        }
    }

    private fun tryCreateWithGpu(buffer: ByteBuffer): Interpreter? {
        var compatList: CompatibilityList? = null
        var delegate: GpuDelegate? = null
        return try {
            compatList = CompatibilityList()
            if (!compatList.isDelegateSupportedOnThisDevice) {
                return null
            }
            crashSentinel.markGpuAttemptStarted()
            delegate = GpuDelegate()
            val options = Interpreter.Options().apply {
                addDelegate(delegate)
            }
            buffer.rewind()
            val interp = Interpreter(buffer, options)
            gpuDelegate = delegate
            interp
        } catch (t: Throwable) {
            runCatching { delegate?.close() }
            gpuDelegate = null
            crashSentinel.markGpuFailed()
            Log.w(TAG, "GPU delegate failed (${t.message}); falling back to XNNPACK CPU.")
            null
        } finally {
            runCatching { (compatList as? Closeable)?.close() }
        }
    }

    private fun tryCreateWithCpuXnnpack(buffer: ByteBuffer, threads: Int): Interpreter? {
        return try {
            val options = Interpreter.Options().apply {
                setNumThreads(threads.coerceAtLeast(1))
                setUseXNNPACK(true)
            }
            buffer.rewind()
            Interpreter(buffer, options)
        } catch (t: Throwable) {
            Log.w(TAG, "XNNPACK CPU Interpreter init failed (${t.message}).")
            null
        }
    }

    /**
     * Computes an L2-normalized semantic embedding vector for [bitmap] on the dedicated
     * single-threaded LiteRT executor, or `null` if unavailable.
     */
    fun computeEmbedding(bitmap: Bitmap): List<Float>? {
        if (closed || (initCompleted && !isAvailable)) {
            return null
        }
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return null
        }

        var ownedScaled: Bitmap? = null
        var softBitmap: Bitmap? = null
        return try {
            val baseBitmap = if (
                bitmap.config == Bitmap.Config.ARGB_8888 ||
                bitmap.config == Bitmap.Config.RGB_565
            ) {
                bitmap
            } else {
                bitmap.copy(Bitmap.Config.ARGB_8888, false).also { softBitmap = it }
            }

            val targetW = inputWidth
            val targetH = inputHeight
            val scaled = Bitmap.createScaledBitmap(baseBitmap, targetW, targetH, true).also {
                ownedScaled = it
            }

            liteRtExecutor.submit(Callable<List<Float>?> {
                computeOnLiteRtThread(scaled)
            }).get()
        } catch (t: Throwable) {
            if (!closed) {
                Log.w(TAG, "Embedding inference failed", t)
            }
            null
        } finally {
            ownedScaled?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
            softBitmap?.let { if (it !== bitmap && !it.isRecycled) it.recycle() }
        }
    }

    private fun computeOnLiteRtThread(scaledBitmap: Bitmap): List<Float>? {
        if (closed || !isAvailable) return null
        val interp = interpreter ?: return null
        val buffer = inputBuffer ?: return null
        val outBuf = outputByteBuffer ?: return null

        return try {
            val startNs = System.nanoTime()
            scaledBitmap.getPixels(pixelScratch, 0, inputWidth, 0, 0, inputWidth, inputHeight)
            fillInputBuffer(buffer, pixelScratch)
            outBuf.rewind()
            interp.run(buffer, outBuf)
            val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
            lastInferenceMs = elapsedMs

            if (usingGpuDelegate && !gpuFirstInferenceVerified) {
                gpuFirstInferenceVerified = true
                crashSentinel.markGpuInferenceSucceeded()
                runCatching { onInitialized?.invoke() }
            }

            readOutputBuffer(outBuf, outputScratch)
            Log.i(TAG, "Tier 2 inference executed on $activeDelegateShortLabel: dim=$embeddingDim latency=${elapsedMs}ms")
            l2Normalize(outputScratch)
        } catch (t: Throwable) {
            Log.w(TAG, "LiteRT inference error on $activeDelegateName", t)
            if (usingGpuDelegate) {
                crashSentinel.markGpuFailed()
                if (fallbackFromGpuToXnnpackOnLiteRtThread()) {
                    return computeOnLiteRtThread(scaledBitmap)
                }
            }
            null
        }
    }

    private fun fallbackFromGpuToXnnpackOnLiteRtThread(): Boolean {
        val buf = modelBuffer ?: return false
        releaseInterpreterOnly()
        usingGpuDelegate = false
        gpuFirstInferenceVerified = false
        activeDelegateName = "XNNPACK_CPU (${capabilityProfile.cpuThreads} threads, runtime GPU fallback)"
        activeDelegateShortLabel = "XNNPACK_CPU"
        val cpuInterp = tryCreateWithCpuXnnpack(buf, capabilityProfile.cpuThreads) ?: return false
        val ok = configureInterpreterBuffers(cpuInterp)
        runCatching { onInitialized?.invoke() }
        return ok
    }

    /**
     * Computes cosine similarity in [-1f, 1f] between two embedding vectors.
     */
    fun cosineSimilarity(a: List<Float>, b: List<Float>): Float {
        if (a.isEmpty() || b.isEmpty() || a.size != b.size) return 0f
        var dot = 0.0
        var normA = 0.0
        var normB = 0.0
        for (i in a.indices) {
            val va = a[i].toDouble()
            val vb = b[i].toDouble()
            dot += va * vb
            normA += va * va
            normB += vb * vb
        }
        val denom = sqrt(normA) * sqrt(normB)
        if (denom <= 1e-12) return 0f
        return (dot / denom).toFloat().coerceIn(-1f, 1f)
    }

    private fun fillInputBuffer(buffer: ByteBuffer, pixels: IntArray) {
        buffer.rewind()
        when (inputDataType) {
            DataType.UINT8 -> {
                for (px in pixels) {
                    buffer.put(((px ushr 16) and 0xFF).toByte())
                    buffer.put(((px ushr 8) and 0xFF).toByte())
                    buffer.put((px and 0xFF).toByte())
                }
            }

            DataType.INT8 -> {
                val scale = if (inputQuantScale > 0f) inputQuantScale else (1f / 255f)
                val zp = inputQuantZeroPoint
                for (px in pixels) {
                    val r = (((px ushr 16) and 0xFF) / 255f / scale + zp).roundToInt().coerceIn(-128, 127)
                    val g = (((px ushr 8) and 0xFF) / 255f / scale + zp).roundToInt().coerceIn(-128, 127)
                    val b = ((px and 0xFF) / 255f / scale + zp).roundToInt().coerceIn(-128, 127)
                    buffer.put(r.toByte())
                    buffer.put(g.toByte())
                    buffer.put(b.toByte())
                }
            }

            else -> {
                // Bundled MediaPipe MobileNetV3-Small embedder expects [0.0, 1.0] RGB floats
                // (metadata NormalizationOptions: mean = 0.0, std = 255.0).
                for (px in pixels) {
                    buffer.putFloat(((px ushr 16) and 0xFF) / 255.0f)
                    buffer.putFloat(((px ushr 8) and 0xFF) / 255.0f)
                    buffer.putFloat((px and 0xFF) / 255.0f)
                }
            }
        }
        buffer.rewind()
    }

    private fun readOutputBuffer(outBuf: ByteBuffer, dest: FloatArray) {
        outBuf.rewind()
        when (outputDataType) {
            DataType.UINT8 -> {
                val scale = if (outputQuantScale > 0f) outputQuantScale else 1f
                for (i in dest.indices) {
                    val unsigned = outBuf.get().toInt() and 0xFF
                    dest[i] = (unsigned - outputQuantZeroPoint) * scale
                }
            }

            DataType.INT8 -> {
                val scale = if (outputQuantScale > 0f) outputQuantScale else 1f
                for (i in dest.indices) {
                    val signed = outBuf.get().toInt()
                    dest[i] = (signed - outputQuantZeroPoint) * scale
                }
            }

            else -> {
                val floatView = outBuf.asFloatBuffer()
                floatView.get(dest, 0, dest.size)
            }
        }
    }

    private fun l2Normalize(raw: FloatArray): List<Float> {
        var normSq = 0.0
        for (v in raw) {
            normSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(normSq).toFloat()
        if (norm <= 1e-8f) {
            return raw.toList()
        }
        val result = ArrayList<Float>(raw.size)
        for (v in raw) {
            result.add(v / norm)
        }
        return result
    }

    private fun releaseInterpreterOnly() {
        runCatching { interpreter?.close() }
        runCatching { gpuDelegate?.close() }
        interpreter = null
        gpuDelegate = null
        inputBuffer = null
        outputByteBuffer = null
        isAvailable = false
    }

    override fun close() {
        if (closed) return
        closed = true
        isAvailable = false
        runCatching {
            liteRtExecutor.submit {
                releaseInterpreterOnly()
                modelBuffer = null
            }.get(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        liteRtExecutor.shutdownNow()
    }

    companion object {
        private const val TAG = "SemanticEmbeddingEngine"
        const val DEFAULT_MODEL_ASSET = "mobilenet_v3_small_embed.tflite"
        private const val DEFAULT_INPUT_SIZE = 224
        private const val DEFAULT_EMBEDDING_DIM = 1024
        private const val CLOSE_TIMEOUT_MS = 1_000L

        /**
         * Returns `true` if [assetName] is bundled and non-empty in APK assets.
         */
        fun hasBundledModelAsset(
            context: Context,
            assetName: String = DEFAULT_MODEL_ASSET
        ): Boolean = runCatching {
            context.assets.open(assetName).use { it.available() > 0 || it.read() != -1 }
        }.getOrDefault(false)
    }
}
