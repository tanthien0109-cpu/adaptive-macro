package com.adaptivemacro.input

import android.graphics.RectF
import com.adaptivemacro.model.ActionPayload
import kotlinx.coroutines.flow.StateFlow

enum class InputDriverMode {
    ACCESSIBILITY_DEFAULT,
    SHIZUKU_PRO
}

/**
 * Abstraction over input injection and touch recording backends.
 *
 * - [InputDriverMode.ACCESSIBILITY_DEFAULT]: Non-rooted stock Android via [AccessibilityService]
 *   with intercept-and-replay touch recording.
 * - [InputDriverMode.SHIZUKU_PRO]: Privileged shell via Shizuku (or permissive local shell on
 *   emulators) with raw `/dev/input/event*` touch streaming via `getevent`.
 */
interface InputDriver {
    val mode: InputDriverMode
    val isReady: StateFlow<Boolean>

    suspend fun dispatchGesture(
        bounds: RectF,
        payload: ActionPayload,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean

    fun performBack(): Boolean

    fun startTouchRecording(onTap: (Float, Float) -> Unit)

    fun stopTouchRecording()

    fun release()
}
