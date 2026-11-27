package com.adaptivemacro.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.RectF
import android.os.Build
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import com.adaptivemacro.model.ActionPayload
import com.adaptivemacro.model.GestureType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Standard non-rooted [AccessibilityService] responsible for:
 * 1. Tracking the current foreground application package via [AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED].
 * 2. Dispatching humanized Bezier touch gestures via [dispatchGesture].
 * 3. Replaying raw taps during Record-mode intercept-and-replay via [dispatchRawTap].
 * 4. Executing [GLOBAL_ACTION_BACK] for watchdog recovery.
 */
class MacroAccessibilityService : AccessibilityService() {

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "MacroAccessibilityService created (hash=${System.identityHashCode(this)})")
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isConnected.value = true
        Log.i(
            TAG,
            "MacroAccessibilityService connected (hash=${System.identityHashCode(this)}, serviceId=${serviceInfo?.id})"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()?.trim() ?: return
            if (pkg.isBlank()) return
            val className = event.className?.toString().orEmpty()
            if (className.contains("Toast", ignoreCase = true)) return
            // Ignore floating overlay windows owned by this package so they never mask the game underneath.
            if (pkg == packageName && !className.startsWith("com.adaptivemacro.ui.")) return
            _currentForegroundPackage.value = pkg
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "MacroAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) {
            instance = null
            _isConnected.value = false
        }
        Log.i(TAG, "MacroAccessibilityService unbound (hash=${System.identityHashCode(this)})")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            _isConnected.value = false
        }
        Log.i(TAG, "MacroAccessibilityService destroyed (hash=${System.identityHashCode(this)})")
        super.onDestroy()
    }

    /**
     * Dispatches a humanized touch or swipe gesture inside [bounds] according to [payload],
     * suspending until the system confirms completion or cancellation.
     */
    suspend fun dispatchHumanizedGesture(
        bounds: RectF,
        payload: ActionPayload
    ): Boolean {
        val durationMs = GestureHumanizer.sampleGestureDurationMs(payload)
        val path = when (payload.gestureType) {
            GestureType.TAP,
            GestureType.LONG_PRESS -> {
                GestureHumanizer.buildTapPath(bounds, payload.spatialJitterRatio)
            }

            GestureType.SWIPE -> {
                val target = payload.swipeTarget
                if (target != null) {
                    val (screenW, screenH) = resolveScreenSize()
                    GestureHumanizer.buildSwipePath(
                        startBounds = bounds,
                        endPoint = target,
                        screenWidth = screenW,
                        screenHeight = screenH,
                        spatialJitterRatio = payload.spatialJitterRatio
                    )
                } else {
                    GestureHumanizer.buildTapPath(bounds, payload.spatialJitterRatio)
                }
            }
        }

        return dispatchPath(path, durationMs)
    }

    /**
     * Dispatches an exact raw tap at ([x], [y]) for Record-mode intercept-and-replay.
     */
    suspend fun dispatchRawTap(
        x: Float,
        y: Float,
        durationMs: Long = 55L
    ): Boolean {
        val (screenW, screenH) = resolveScreenSize()
        val safeX = x.coerceIn(0f, (screenW - 1).coerceAtLeast(0).toFloat())
        val safeY = y.coerceIn(0f, (screenH - 1).coerceAtLeast(0).toFloat())
        val path = Path().apply {
            moveTo(safeX, safeY)
        }
        return dispatchPath(path, durationMs.coerceAtLeast(15L))
    }

    private suspend fun dispatchPath(path: Path, durationMs: Long): Boolean {
        val gesture = try {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs))
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to build GestureDescription", t)
            return false
        }

        return suspendCancellableCoroutine { continuation ->
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) {
                        continuation.resume(true)
                    }
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    if (continuation.isActive) {
                        continuation.resume(false)
                    }
                }
            }

            val dispatched = try {
                dispatchGesture(gesture, callback, null)
            } catch (t: Throwable) {
                Log.e(TAG, "dispatchGesture threw exception", t)
                false
            }

            if (!dispatched && continuation.isActive) {
                continuation.resume(false)
            }
        }
    }

    fun performBackAction(): Boolean {
        return performGlobalAction(GLOBAL_ACTION_BACK)
    }

    private fun resolveScreenSize(): Pair<Int, Int> {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return resources.displayMetrics.widthPixels.coerceAtLeast(1) to
                resources.displayMetrics.heightPixels.coerceAtLeast(1)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.maximumWindowMetrics.bounds
            return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        }

        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
    }

    companion object {
        private const val TAG = "MacroAccessibilitySvc"

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _currentForegroundPackage = MutableStateFlow("")
        val currentForegroundPackage: StateFlow<String> = _currentForegroundPackage.asStateFlow()

        @Volatile
        var instance: MacroAccessibilityService? = null
            private set

        /**
         * Checks system accessibility state via [AccessibilityManager] and [Settings.Secure]
         * in addition to in-process [isConnected] binding state.
         */
        fun isEnabledInSystem(context: Context): Boolean {
            if (_isConnected.value && instance != null) return true
            val expectedComponent = ComponentName(context, MacroAccessibilityService::class.java)
            val expectedFlat = expectedComponent.flattenToString()
            val expectedShort = expectedComponent.flattenToShortString()

            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
            val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            if (enabledList != null && enabledList.any { info ->
                    val si = info.resolveInfo?.serviceInfo
                    si != null && si.packageName == context.packageName &&
                        si.name == MacroAccessibilityService::class.java.name
                }
            ) {
                return true
            }

            val rawSetting = try {
                Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                )
            } catch (_: Throwable) {
                null
            } ?: return false

            return rawSetting.split(':').any { entry ->
                val trimmed = entry.trim()
                trimmed.equals(expectedFlat, ignoreCase = true) ||
                    trimmed.equals(expectedShort, ignoreCase = true)
            }
        }
    }
}
