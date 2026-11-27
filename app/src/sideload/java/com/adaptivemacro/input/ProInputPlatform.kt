package com.adaptivemacro.input

import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CoroutineScope
import rikka.shizuku.Shizuku

/**
 * Sideload build flavor implementation of [ProInputPlatform]: wires the optional
 * hardened [ShizukuInputDriver] and Shizuku permission listeners.
 */
object ProInputPlatform {
    const val SUPPORTS_PRO_DRIVER: Boolean = true

    fun createProDriver(
        context: Context,
        scope: CoroutineScope,
        screenSizeProvider: () -> Pair<Int, Int>
    ): InputDriver = ShizukuInputDriver(
        context = context,
        scope = scope,
        screenSizeProvider = screenSizeProvider
    )

    fun refreshDriverReadiness(driver: InputDriver?) {
        (driver as? ShizukuInputDriver)?.refreshReadiness()
    }

    fun isBinderAlive(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isPermissionGranted(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun requestPermission(requestCode: Int): Boolean {
        return runCatching {
            if (!Shizuku.pingBinder()) return false
            Shizuku.requestPermission(requestCode)
            true
        }.getOrDefault(false)
    }

    fun observeStatus(
        onPermissionResult: (requestCode: Int, granted: Boolean) -> Unit,
        onBinderStateChanged: (alive: Boolean) -> Unit
    ): AutoCloseable {
        val permissionListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            onPermissionResult(requestCode, grantResult == PackageManager.PERMISSION_GRANTED)
        }
        val binderReceivedListener = Shizuku.OnBinderReceivedListener {
            onBinderStateChanged(true)
        }
        val binderDeadListener = Shizuku.OnBinderDeadListener {
            onBinderStateChanged(false)
        }
        runCatching {
            Shizuku.addRequestPermissionResultListener(permissionListener)
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
        }
        return AutoCloseable {
            runCatching {
                Shizuku.removeRequestPermissionResultListener(permissionListener)
                Shizuku.removeBinderReceivedListener(binderReceivedListener)
                Shizuku.removeBinderDeadListener(binderDeadListener)
            }
        }
    }
}
