package com.adaptivemacro.input

import android.content.Context
import kotlinx.coroutines.CoroutineScope

/**
 * Play Store build flavor implementation of [ProInputPlatform]: exposes zero Shizuku
 * dependencies and zero shell/process execution paths.
 */
object ProInputPlatform {
    const val SUPPORTS_PRO_DRIVER: Boolean = false

    fun createProDriver(
        context: Context,
        scope: CoroutineScope,
        screenSizeProvider: () -> Pair<Int, Int>
    ): InputDriver? = null

    fun refreshDriverReadiness(driver: InputDriver?) = Unit

    fun isBinderAlive(): Boolean = false

    fun isPermissionGranted(): Boolean = false

    fun requestPermission(requestCode: Int): Boolean = false

    fun observeStatus(
        onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
        onBinderStateChanged: (alive: Boolean) -> Unit
    ): AutoCloseable = AutoCloseable {}
}
