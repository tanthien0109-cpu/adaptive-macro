package com.adaptivemacro.capture

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Zero-leak, single-flight conflated screen capture manager backed by [MediaProjection],
 * [VirtualDisplay], and `PixelFormat.RGBA_8888` [ImageReader] (`maxImages = 2`).
 *
 * Normalizes virtual display capture by short edge ([workingShortEdgePx]), immediately drops and
 * closes queued images while a vision pass is active, recycles stale bitmaps deterministically,
 * and reuses scratch buffers on the capture [HandlerThread].
 */
class ScreenCaptureManager(
    private val context: Context,
    private val workingShortEdgePx: Int = DEFAULT_SHORT_EDGE_PX
) {

    private val _latestFrame = MutableStateFlow<Bitmap?>(null)
    val latestFrame: StateFlow<Bitmap?> = _latestFrame.asStateFlow()

    @Volatile
    var captureWidth: Int = 0
        private set

    @Volatile
    var captureHeight: Int = 0
        private set

    @Volatile
    var screenWidth: Int = 0
        private set

    @Volatile
    var screenHeight: Int = 0
        private set

    @Volatile
    private var targetFps: Float = DEFAULT_TARGET_FPS

    @Volatile
    private var lastFrameTimestampMs: Long = 0L

    private val visionBusy = AtomicBoolean(false)
    private val droppedBusyFrames = AtomicLong(0L)
    private var copiedFrameCount: Long = 0L

    private val stateLock = Any()
    private val frameLock = Any()

    // Capture-thread-only scratch buffers for unaligned row-stride fallback.
    private var tightBufferScratch: ByteBuffer? = null
    private var rowBytesScratch: ByteArray? = null
    private var srcRowBytesScratch: ByteArray? = null

    private var mediaProjection: MediaProjection? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var displayManager: DisplayManager? = null
    private var displayListener: DisplayManager.DisplayListener? = null
    private var captureThread: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var onProjectionStoppedCallback: (() -> Unit)? = null

    fun setTargetFps(fps: Float) {
        targetFps = fps.coerceIn(MIN_TARGET_FPS, MAX_TARGET_FPS)
    }

    /**
     * Marks the start of a single-flight vision pass so incoming [ImageReader] frames are dropped
     * and closed without pixel copies until [endVisionPass] runs.
     */
    fun tryBeginVisionPass(): Boolean = visionBusy.compareAndSet(false, true)

    fun endVisionPass() {
        visionBusy.set(false)
    }

    /**
     * Thread-safe snapshot returning an immutable ARGB_8888 copy of the most recently captured frame.
     * Callers own and must recycle the returned [Bitmap] in a `finally` block.
     */
    fun acquireLatestFrameCopy(): Bitmap? {
        synchronized(frameLock) {
            val current = _latestFrame.value ?: return null
            if (current.isRecycled) return null
            return current.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    fun start(
        resultCode: Int,
        data: Intent,
        onProjectionStopped: (() -> Unit)? = null
    ) {
        synchronized(stateLock) {
            stopInternal()
            onProjectionStoppedCallback = onProjectionStopped

            val projectionManager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as? MediaProjectionManager
                ?: throw IllegalStateException("MediaProjectionManager unavailable")

            val projection = projectionManager.getMediaProjection(resultCode, data)
                ?: throw IllegalStateException("Failed to obtain MediaProjection from consent data")

            val (physW, physH, densityDpi) = resolveScreenMetrics()
            screenWidth = physW
            screenHeight = physH

            val (capW, capH) = computeDownscaledByShortEdge(physW, physH, workingShortEdgePx)
            captureWidth = capW
            captureHeight = capH
            lastFrameTimestampMs = 0L
            copiedFrameCount = 0L
            droppedBusyFrames.set(0L)
            visionBusy.set(false)

            Log.i(
                TAG,
                "Starting zero-leak capture: physical=${physW}x${physH}, " +
                    "capture=${capW}x${capH} (shortEdge=${workingShortEdgePx}px), targetFps=$targetFps"
            )

            val thread = HandlerThread("AdaptiveMacroScreenCapture").apply { start() }
            val handler = Handler(thread.looper)
            captureThread = thread
            captureHandler = handler

            val callback = object : MediaProjection.Callback() {
                override fun onCapturedContentResize(width: Int, height: Int) {
                    handleDisplayMetricsChanged()
                }

                override fun onStop() {
                    Log.i(TAG, "MediaProjection stopped by system or user")
                    val listener = onProjectionStoppedCallback
                    stop()
                    listener?.invoke()
                }
            }
            projectionCallback = callback
            projection.registerCallback(callback, handler)
            mediaProjection = projection

            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
            if (dm != null) {
                val dListener = object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) = Unit
                    override fun onDisplayRemoved(displayId: Int) = Unit
                    override fun onDisplayChanged(displayId: Int) {
                        if (displayId == Display.DEFAULT_DISPLAY) {
                            handleDisplayMetricsChanged()
                        }
                    }
                }
                dm.registerDisplayListener(dListener, handler)
                displayManager = dm
                displayListener = dListener
            }

            val reader = ImageReader.newInstance(
                capW,
                capH,
                PixelFormat.RGBA_8888,
                IMAGE_READER_MAX_IMAGES
            )
            reader.setOnImageAvailableListener({ imgReader ->
                processAvailableImage(imgReader)
            }, handler)
            imageReader = reader

            virtualDisplay = projection.createVirtualDisplay(
                VIRTUAL_DISPLAY_NAME,
                capW,
                capH,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                reader.surface,
                null,
                handler
            )
        }
    }

    fun onConfigurationChanged() {
        handleDisplayMetricsChanged()
    }

    private fun handleDisplayMetricsChanged() {
        synchronized(stateLock) {
            val vd = virtualDisplay ?: return
            if (mediaProjection == null) return
            val handler = captureHandler ?: return

            val (physW, physH, densityDpi) = resolveScreenMetrics()
            val (capW, capH) = computeDownscaledByShortEdge(physW, physH, workingShortEdgePx)
            if (physW == screenWidth &&
                physH == screenHeight &&
                capW == captureWidth &&
                capH == captureHeight
            ) {
                return
            }

            val oldReader = imageReader
            val newReader = ImageReader.newInstance(
                capW,
                capH,
                PixelFormat.RGBA_8888,
                IMAGE_READER_MAX_IMAGES
            )
            newReader.setOnImageAvailableListener({ imgReader ->
                processAvailableImage(imgReader)
            }, handler)

            screenWidth = physW
            screenHeight = physH
            captureWidth = capW
            captureHeight = capH
            imageReader = newReader

            try {
                vd.setSurface(newReader.surface)
                vd.resize(capW, capH, densityDpi)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to resize VirtualDisplay on orientation change", t)
            }

            try {
                oldReader?.setOnImageAvailableListener(null, null)
                oldReader?.close()
            } catch (t: Throwable) {
                Log.w(TAG, "Error closing previous ImageReader during resize", t)
            }

            clearAndRecycleLatestFrame()

            Log.i(
                TAG,
                "Resized capture on orientation/display change: physical=${physW}x${physH}, capture=${capW}x${capH}"
            )
        }
    }

    fun stop() {
        synchronized(stateLock) {
            stopInternal()
        }
    }

    private fun stopInternal() {
        onProjectionStoppedCallback = null
        visionBusy.set(false)

        val dm = displayManager
        val dListener = displayListener
        if (dm != null && dListener != null) {
            try {
                dm.unregisterDisplayListener(dListener)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to unregister DisplayListener", t)
            }
        }
        displayListener = null
        displayManager = null

        val proj = mediaProjection
        val cb = projectionCallback
        if (proj != null && cb != null) {
            try {
                proj.unregisterCallback(cb)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to unregister MediaProjection callback", t)
            }
        }
        projectionCallback = null

        try {
            virtualDisplay?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing VirtualDisplay", t)
        }
        virtualDisplay = null

        try {
            imageReader?.setOnImageAvailableListener(null, null)
            imageReader?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing ImageReader", t)
        }
        imageReader = null

        try {
            proj?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping MediaProjection", t)
        }
        mediaProjection = null

        try {
            captureThread?.quitSafely()
        } catch (t: Throwable) {
            Log.w(TAG, "Error quitting capture HandlerThread", t)
        }
        captureThread = null
        captureHandler = null

        tightBufferScratch = null
        rowBytesScratch = null
        srcRowBytesScratch = null

        clearAndRecycleLatestFrame()
    }

    private fun clearAndRecycleLatestFrame() {
        synchronized(frameLock) {
            val prev = _latestFrame.value
            _latestFrame.value = null
            if (prev != null && !prev.isRecycled) {
                prev.recycle()
            }
        }
    }

    private fun processAvailableImage(reader: ImageReader) {
        val image = try {
            reader.acquireLatestImage()
        } catch (t: Throwable) {
            Log.w(TAG, "acquireLatestImage failed", t)
            null
        } ?: return

        try {
            // Single-flight conflation: drop immediately before copying pixels if vision is busy.
            if (visionBusy.get()) {
                droppedBusyFrames.incrementAndGet()
                return
            }

            val nowMs = SystemClock.elapsedRealtime()
            val minIntervalMs = (1000f / targetFps).toLong()
            if (nowMs - lastFrameTimestampMs < minIntervalMs) {
                return
            }
            lastFrameTimestampMs = nowMs

            val planes = image.planes
            if (planes.isEmpty()) return

            val plane = planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val width = image.width.coerceAtLeast(1)
            val height = image.height.coerceAtLeast(1)

            val copyStartNs = SystemClock.elapsedRealtimeNanos()
            val bitmap = copyPlaneToBitmap(buffer, width, height, pixelStride, rowStride)
            val copyMs = (SystemClock.elapsedRealtimeNanos() - copyStartNs) / 1_000_000.0
            copiedFrameCount++
            if (copiedFrameCount == 1L || copiedFrameCount % FRAME_LOG_INTERVAL == 0L) {
                Log.i(
                    TAG,
                    "Frame #$copiedFrameCount copied (${width}x${height}) in " +
                        "${String.format(Locale.US, "%.2f", copyMs)}ms @ targetFps=$targetFps " +
                        "(droppedBusy=${droppedBusyFrames.get()})"
                )
            }
            synchronized(frameLock) {
                val prev = _latestFrame.value
                _latestFrame.value = bitmap
                if (prev != null && prev !== bitmap && !prev.isRecycled) {
                    prev.recycle()
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to copy captured frame", t)
        } finally {
            image.close()
        }
    }

    private fun copyPlaneToBitmap(
        buffer: ByteBuffer,
        width: Int,
        height: Int,
        pixelStride: Int,
        rowStride: Int
    ): Bitmap {
        buffer.rewind()
        val expectedRowBytes = width * pixelStride
        val rowPaddingBytes = rowStride - expectedRowBytes

        if (rowPaddingBytes <= 0 &&
            pixelStride == RGBA_BYTES_PER_PIXEL &&
            buffer.remaining() >= width * height * RGBA_BYTES_PER_PIXEL
        ) {
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.copyPixelsFromBuffer(buffer)
            return bitmap
        }

        if (pixelStride > 0 && rowPaddingBytes > 0 && rowPaddingBytes % pixelStride == 0) {
            val paddedWidth = width + rowPaddingBytes / pixelStride
            if (buffer.remaining() >= paddedWidth * height * RGBA_BYTES_PER_PIXEL) {
                val paddedBitmap = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
                try {
                    paddedBitmap.copyPixelsFromBuffer(buffer)
                    return Bitmap.createBitmap(paddedBitmap, 0, 0, width, height)
                } finally {
                    paddedBitmap.recycle()
                }
            }
        }

        // Reuse capture-thread scratch buffers when stripping non-aligned row-stride padding.
        val neededTightBytes = width * height * RGBA_BYTES_PER_PIXEL
        val tightBuffer = tightBufferScratch?.takeIf { it.capacity() >= neededTightBytes }
            ?: ByteBuffer.allocateDirect(neededTightBytes).also { tightBufferScratch = it }
        tightBuffer.clear()
        tightBuffer.limit(neededTightBytes)

        val rowBytes = rowBytesScratch?.takeIf { it.size == width * RGBA_BYTES_PER_PIXEL }
            ?: ByteArray(width * RGBA_BYTES_PER_PIXEL).also { rowBytesScratch = it }

        val neededSrcRow = rowStride.coerceAtLeast(expectedRowBytes)
        val srcRowBytes = srcRowBytesScratch?.takeIf { it.size >= neededSrcRow }
            ?: ByteArray(neededSrcRow).also { srcRowBytesScratch = it }

        for (row in 0 until height) {
            val remaining = buffer.remaining()
            if (remaining <= 0) break
            val toRead = minOf(rowStride, remaining)
            buffer.get(srcRowBytes, 0, toRead)
            if (pixelStride == RGBA_BYTES_PER_PIXEL) {
                System.arraycopy(srcRowBytes, 0, rowBytes, 0, minOf(rowBytes.size, toRead))
            } else {
                var dstIdx = 0
                var srcIdx = 0
                while (dstIdx + 3 < rowBytes.size && srcIdx + 3 < toRead) {
                    rowBytes[dstIdx] = srcRowBytes[srcIdx]
                    rowBytes[dstIdx + 1] = srcRowBytes[srcIdx + 1]
                    rowBytes[dstIdx + 2] = srcRowBytes[srcIdx + 2]
                    rowBytes[dstIdx + 3] = srcRowBytes[srcIdx + 3]
                    dstIdx += RGBA_BYTES_PER_PIXEL
                    srcIdx += pixelStride
                }
            }
            tightBuffer.put(rowBytes)
        }
        tightBuffer.rewind()
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        bitmap.copyPixelsFromBuffer(tightBuffer)
        return bitmap
    }

    private fun resolveScreenMetrics(): Triple<Int, Int, Int> {
        val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = context.resources.displayMetrics.densityDpi.coerceAtLeast(1)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            val w = bounds.width().coerceAtLeast(1)
            val h = bounds.height().coerceAtLeast(1)
            return Triple(w, h, densityDpi)
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return Triple(
            metrics.widthPixels.coerceAtLeast(1),
            metrics.heightPixels.coerceAtLeast(1),
            metrics.densityDpi.coerceAtLeast(densityDpi)
        )
    }

    companion object {
        private const val TAG = "ScreenCaptureManager"
        private const val VIRTUAL_DISPLAY_NAME = "AdaptiveMacroCapture"
        private const val DEFAULT_SHORT_EDGE_PX = 540
        private const val IMAGE_READER_MAX_IMAGES = 2
        private const val RGBA_BYTES_PER_PIXEL = 4
        private const val DEFAULT_TARGET_FPS = 2f
        private const val MIN_TARGET_FPS = 0.5f
        private const val MAX_TARGET_FPS = 15f
        private const val FRAME_LOG_INTERVAL = 20L

        /**
         * Normalizes capture resolution so its shortest edge equals [targetShortEdgePx]
         * (unless already smaller or equal), preserving aspect ratio and even dimensions.
         */
        fun computeDownscaledByShortEdge(
            physWidth: Int,
            physHeight: Int,
            targetShortEdgePx: Int
        ): Pair<Int, Int> {
            val safeW = physWidth.coerceAtLeast(2)
            val safeH = physHeight.coerceAtLeast(2)
            val shortSide = minOf(safeW, safeH)
            if (targetShortEdgePx <= 0 || shortSide <= targetShortEdgePx) {
                return safeW to safeH
            }
            val scale = targetShortEdgePx.toFloat() / shortSide.toFloat()
            val scaledW = ((safeW * scale).roundToInt().coerceAtLeast(2)).let { it and 1.inv() }.coerceAtLeast(2)
            val scaledH = ((safeH * scale).roundToInt().coerceAtLeast(2)).let { it and 1.inv() }.coerceAtLeast(2)
            return scaledW to scaledH
        }
    }
}
