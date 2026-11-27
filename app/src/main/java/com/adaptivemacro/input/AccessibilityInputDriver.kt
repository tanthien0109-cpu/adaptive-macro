package com.adaptivemacro.input

import android.graphics.RectF
import android.util.Log
import com.adaptivemacro.accessibility.MacroAccessibilityService
import com.adaptivemacro.model.ActionPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Default [InputDriver] for stock unrooted Android devices backed by [MacroAccessibilityService].
 *
 * Uses an Android 12+ compatible intercept-and-replay pattern for Record mode:
 * 1. A transparent full-screen overlay captures `ACTION_DOWN` `(rawX, rawY)`.
 * 2. [onInterceptedTap] invokes `onTap(rawX, rawY)` so the orchestrator snapshots the pre-tap frame.
 * 3. The intercept overlay is momentarily disabled via [onSetOverlayIntercept] (false), the tap
 *    is replayed to the underlying app via [MacroAccessibilityService.dispatchRawTap], and the
 *    intercept overlay is re-enabled in `finally`.
 */
class AccessibilityInputDriver(
    private val scope: CoroutineScope,
    private val onSetOverlayIntercept: (Boolean) -> Unit
) : InputDriver {

    override val mode: InputDriverMode = InputDriverMode.ACCESSIBILITY_DEFAULT

    override val isReady: StateFlow<Boolean> = MacroAccessibilityService.isConnected

    private val isReplaying = AtomicBoolean(false)

    @Volatile
    private var isRecordingActive = false

    @Volatile
    private var isSafetySuspended = false

    @Volatile
    private var tapCallback: ((Float, Float) -> Unit)? = null

    override suspend fun dispatchGesture(
        bounds: RectF,
        payload: ActionPayload,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean {
        val service = MacroAccessibilityService.instance ?: return false
        return service.dispatchHumanizedGesture(bounds, payload)
    }

    override fun performBack(): Boolean {
        return MacroAccessibilityService.instance?.performBackAction() ?: false
    }

    override fun startTouchRecording(onTap: (Float, Float) -> Unit) {
        tapCallback = onTap
        isRecordingActive = true
        onSetOverlayIntercept(!isSafetySuspended)
    }

    override fun stopTouchRecording() {
        isRecordingActive = false
        tapCallback = null
        onSetOverlayIntercept(false)
    }

    fun setSafetySuspended(suspended: Boolean) {
        if (isSafetySuspended == suspended) return
        isSafetySuspended = suspended
        if (suspended) {
            onSetOverlayIntercept(false)
        } else if (isRecordingActive && !isReplaying.get()) {
            onSetOverlayIntercept(true)
        }
    }

    /**
     * Called by the overlay touch interceptor on `ACTION_DOWN`.
     * Uses [isReplaying] to prevent re-entrant tap loops during replay.
     */
    fun onInterceptedTap(rawX: Float, rawY: Float) {
        if (!isRecordingActive || isSafetySuspended) return
        if (!isReplaying.compareAndSet(false, true)) return

        val callback = tapCallback
        scope.launch(Dispatchers.Main.immediate) {
            try {
                callback?.invoke(rawX, rawY)
                onSetOverlayIntercept(false)
                // Allow WindowManager + SurfaceFlinger frames for the intercept window hide to commit
                // before replaying the tap to the underlying game/Unity app.
                delay(OVERLAY_TOGGLE_SETTLE_MS)
                val replayed = MacroAccessibilityService.instance?.dispatchRawTap(
                    x = rawX,
                    y = rawY,
                    durationMs = REPLAY_TAP_DURATION_MS
                ) ?: false
                Log.i(TAG, "Replayed recorded tap (${rawX.toInt()},${rawY.toInt()}) -> dispatched=$replayed")
                delay(OVERLAY_TOGGLE_SETTLE_MS)
            } finally {
                if (isRecordingActive && !isSafetySuspended) {
                    onSetOverlayIntercept(true)
                }
                isReplaying.set(false)
            }
        }
    }

    override fun release() {
        stopTouchRecording()
    }

    private companion object {
        private const val TAG = "AccessibilityInputDrv"
        private const val OVERLAY_TOGGLE_SETTLE_MS = 48L
        private const val REPLAY_TAP_DURATION_MS = 55L
    }
}
