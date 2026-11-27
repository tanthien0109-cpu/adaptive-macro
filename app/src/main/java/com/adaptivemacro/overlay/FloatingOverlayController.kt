package com.adaptivemacro.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.adaptivemacro.engine.MacroEngineUiState
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/**
 * Manages the draggable Jetpack Compose HUD overlay and the Android 12+ compatible
 * intercept-and-replay touch capture overlay via WindowManager TYPE_APPLICATION_OVERLAY.
 */
class FloatingOverlayController(
    private val context: Context,
    private val stateFlow: StateFlow<MacroEngineUiState>,
    private val onRecordClick: () -> Unit,
    private val onStopAndReturnClick: () -> Unit,
    private val onPlayClick: () -> Unit,
    private val onPauseClick: () -> Unit,
    private val onStopClick: () -> Unit,
    private val onTapCaptured: (Float, Float) -> Unit
) {

    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var lifecycleOwner: OverlayLifecycleOwner? = null
    private var hudView: ComposeView? = null
    private var hudParams: WindowManager.LayoutParams? = null
    private var touchInterceptorView: View? = null
    private var touchInterceptorParams: WindowManager.LayoutParams? = null

    @Volatile
    private var isTouchCaptureActive: Boolean = false

    @Volatile
    private var isHidden: Boolean = false

    fun show() {
        isHidden = false
        runOnMainThread {
            if (isHidden || hudView != null) return@runOnMainThread
            if (!Settings.canDrawOverlays(context)) {
                Log.w(TAG, "Cannot show overlay: SYSTEM_ALERT_WINDOW permission not granted.")
                return@runOnMainThread
            }

            val owner = OverlayLifecycleOwner().apply {
                onCreate()
                onStart()
                onResume()
            }
            lifecycleOwner = owner

            val initialBounds = getScreenBounds()
            val (initialX, initialY) = if (initialBounds.width() > initialBounds.height()) {
                // In landscape games, dock near top-center so side panels stay unobstructed.
                ((initialBounds.width() / 2) - 420).coerceAtLeast(0) to 24
            } else {
                24 to 140
            }

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = initialX
                y = initialY
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            hudParams = params

            val composeView = ComposeView(context).apply {
                // DisposeOnLifecycleDestroyed preserves Compose UI state (e.g. expanded/collapsed)
                // if the HUD window is re-ordered above the Record touch interceptor once at start.
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnLifecycleDestroyed(owner))
                setViewTreeLifecycleOwner(owner)
                setViewTreeViewModelStoreOwner(owner)
                setViewTreeSavedStateRegistryOwner(owner)
                setContent {
                    val uiState by stateFlow.collectAsStateWithLifecycle()
                    FloatingOverlayHud(
                        state = uiState,
                        onDrag = { dx, dy -> moveHudBy(dx, dy) },
                        onRecordClick = onRecordClick,
                        onStopAndReturnClick = onStopAndReturnClick,
                        onPlayClick = onPlayClick,
                        onPauseClick = onPauseClick,
                        onStopClick = onStopClick
                    )
                }
            }

            try {
                // Pre-attach the transparent Record touch-interceptor view ONCE strictly behind
                // the Compose HUD in an inactive 0x0/GONE/FLAG_NOT_TOUCHABLE state. That way,
                // toggling Record mode via updateViewLayout never removes/re-adds the ComposeView
                // (detaching ComposeView cancels its WindowRecomposer and freezes HUD buttons).
                val interceptor = createTouchInterceptorView()
                val interceptorParams = WindowManager.LayoutParams(
                    0,
                    0,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    INACTIVE_INTERCEPTOR_FLAGS,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.START
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                interceptor.visibility = View.GONE
                windowManager.addView(interceptor, interceptorParams)
                touchInterceptorView = interceptor
                touchInterceptorParams = interceptorParams
                isTouchCaptureActive = false

                windowManager.addView(composeView, params)
                hudView = composeView
            } catch (e: Exception) {
                Log.e(TAG, "Failed to add HUD overlay view", e)
                removeTouchInterceptorInternal()
                owner.onDestroy()
                lifecycleOwner = null
                hudParams = null
            }
        }
    }

    fun hide() {
        isHidden = true
        isTouchCaptureActive = false
        mainHandler.removeCallbacksAndMessages(null)
        runOnMainThread {
            mainHandler.removeCallbacksAndMessages(null)
            removeTouchInterceptorInternal()
            val view = hudView
            hudView = null
            hudParams = null
            if (view != null) {
                try {
                    windowManager.removeViewImmediate(view)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "HUD view already detached", e)
                }
            }
            lifecycleOwner?.let { owner ->
                owner.onPause()
                owner.onDestroy()
            }
            lifecycleOwner = null
        }
    }

    /**
     * Enables or disables the Android 12+ intercept-and-replay touch overlay during Record mode.
     *
     * Architecture note:
     * - On Android 12+, FLAG_NOT_TOUCHABLE pass-through overlays cannot reliably observe
     *   underlying tap coordinates via FLAG_WATCH_OUTSIDE_TOUCH due to untrusted-touch rules.
     * - Instead, when enabled == true, we activate a full-screen transparent
     *   TYPE_APPLICATION_OVERLAY view behind the HUD bubble using ONLY
     *   FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_IN_SCREEN (not FLAG_NOT_TOUCHABLE, not
     *   FLAG_WATCH_OUTSIDE_TOUCH). On ACTION_DOWN it captures (event.rawX, event.rawY) and
     *   invokes onTapCaptured(rawX, rawY) returning true so AccessibilityInputDriver can
     *   immediately call setTouchCaptureEnabled(false), replay the tap underneath via
     *   AccessibilityService, and re-enable interception.
     * - Keeping the interceptor view attached behind the HUD and toggling its visibility/bounds
     *   and touchability via updateViewLayout on disable avoids removing/re-adding the HUD
     *   during replay cycles, preventing any HUD flicker.
     */
    @SuppressLint("ClickableViewAccessibility")
    fun setTouchCaptureEnabled(enabled: Boolean) {
        runOnMainThread {
            if (!enabled) {
                disableTouchInterceptorInstant()
                return@runOnMainThread
            }
            if (isHidden) {
                return@runOnMainThread
            }

            if (!Settings.canDrawOverlays(context)) {
                Log.w(TAG, "Cannot attach touch interceptor: overlay permission missing.")
                return@runOnMainThread
            }

            val existing = touchInterceptorView
            val existingParams = touchInterceptorParams
            if (existing != null && existingParams != null) {
                existingParams.width = WindowManager.LayoutParams.MATCH_PARENT
                existingParams.height = WindowManager.LayoutParams.MATCH_PARENT
                existingParams.flags = ACTIVE_INTERCEPTOR_FLAGS
                existing.visibility = View.VISIBLE
                isTouchCaptureActive = true
                try {
                    windowManager.updateViewLayout(existing, existingParams)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Failed to re-enable touch interceptor layout", e)
                }
                return@runOnMainThread
            }

            // Fallback if setTouchCaptureEnabled(true) is called before show().
            val interceptor = createTouchInterceptorView()
            val interceptorParams = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                ACTIVE_INTERCEPTOR_FLAGS,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

            try {
                windowManager.addView(interceptor, interceptorParams)
                touchInterceptorView = interceptor
                touchInterceptorParams = interceptorParams
                isTouchCaptureActive = true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to attach touch-capture overlay", e)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createTouchInterceptorView(): View = View(context).apply {
        setOnTouchListener { _, event ->
            if (!isTouchCaptureActive) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val rawX = event.rawX
                    val rawY = event.rawY
                    if (!isPointInsideHud(rawX, rawY)) {
                        onTapCaptured(rawX, rawY)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE,
                MotionEvent.ACTION_UP,
                MotionEvent.ACTION_CANCEL -> true
                else -> false
            }
        }
    }

    private fun disableTouchInterceptorInstant() {
        isTouchCaptureActive = false
        val interceptor = touchInterceptorView ?: return
        val params = touchInterceptorParams ?: return
        interceptor.visibility = View.GONE
        params.width = 0
        params.height = 0
        params.flags = INACTIVE_INTERCEPTOR_FLAGS
        try {
            windowManager.updateViewLayout(interceptor, params)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Failed to disable touch interceptor layout", e)
        }
    }

    private fun removeTouchInterceptorInternal() {
        isTouchCaptureActive = false
        val interceptor = touchInterceptorView
        touchInterceptorView = null
        touchInterceptorParams = null
        if (interceptor != null) {
            try {
                windowManager.removeViewImmediate(interceptor)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "Touch interceptor already detached", e)
            }
        }
    }

    fun onConfigurationChanged() {
        runOnMainThread {
            if (isHidden) return@runOnMainThread
            moveHudBy(0f, 0f)
            if (isTouchCaptureActive) {
                val interceptor = touchInterceptorView
                val params = touchInterceptorParams
                if (interceptor != null && params != null) {
                    try {
                        windowManager.updateViewLayout(interceptor, params)
                    } catch (e: IllegalArgumentException) {
                        Log.w(TAG, "Failed to update touch interceptor on config change", e)
                    }
                }
            }
        }
    }

    private fun moveHudBy(dx: Float, dy: Float) {
        val view = hudView ?: return
        val params = hudParams ?: return
        val bounds = getScreenBounds()
        val maxX = (bounds.width() - view.width).coerceAtLeast(0)
        val maxY = (bounds.height() - view.height).coerceAtLeast(0)

        params.x = (params.x + dx.roundToInt()).coerceIn(0, maxX)
        params.y = (params.y + dy.roundToInt()).coerceIn(0, maxY)

        try {
            windowManager.updateViewLayout(view, params)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Could not update HUD layout", e)
        }
    }

    private fun isPointInsideHud(rawX: Float, rawY: Float): Boolean {
        val view = hudView ?: return false
        if (!view.isAttachedToWindow) return false
        val location = IntArray(2)
        view.getLocationOnScreen(location)
        val left = location[0].toFloat()
        val top = location[1].toFloat()
        val right = left + view.width
        val bottom = top + view.height
        return rawX in left..right && rawY in top..bottom
    }

    private fun getScreenBounds(): Rect {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds
        } else {
            val metrics = context.resources.displayMetrics
            Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        }
    }

    private fun runOnMainThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action()
        } else {
            mainHandler.post(action)
        }
    }

    private companion object {
        const val TAG = "FloatingOverlayCtrl"
        const val ACTIVE_INTERCEPTOR_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        const val INACTIVE_INTERCEPTOR_FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
    }
}
