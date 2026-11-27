package com.adaptivemacro.vision

import android.content.Context
import android.util.Log

interface SentinelStore {
    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBooleanSync(key: String, value: Boolean): Boolean
}

class SharedPreferencesSentinelStore(
    context: Context,
    prefsName: String = DEFAULT_PREFS_NAME
) : SentinelStore {

    private val prefs = context.applicationContext.getSharedPreferences(prefsName, Context.MODE_PRIVATE)

    override fun getBoolean(key: String, defaultValue: Boolean): Boolean {
        return prefs.getBoolean(key, defaultValue)
    }

    @Suppress("ApplySharedPref")
    override fun putBooleanSync(key: String, value: Boolean): Boolean {
        return prefs.edit().putBoolean(key, value).commit()
    }

    companion object {
        const val DEFAULT_PREFS_NAME = "litert_gpu_crash_sentinel"
    }
}

/**
 * Crash-safe guard around LiteRT GPU delegate initialization and first inference.
 *
 * Writes `gpu_init_in_progress = true` synchronously before native `GpuDelegate()` construction
 * and clears it only after the first inference succeeds. If a native GPU driver SIGSEGV/SIGABRT
 * crashes the process mid-init or mid-inference, the next process launch blacklists GPU and falls
 * back straight to XNNPACK CPU without boot-looping.
 */
class GpuDelegateCrashSentinel(private val store: SentinelStore) {

    constructor(context: Context) : this(SharedPreferencesSentinelStore(context))

    fun shouldAttemptGpu(): Boolean {
        if (store.getBoolean(KEY_GPU_BLACKLISTED, false)) {
            return false
        }
        if (store.getBoolean(KEY_GPU_INIT_IN_PROGRESS, false)) {
            store.putBooleanSync(KEY_GPU_BLACKLISTED, true)
            store.putBooleanSync(KEY_GPU_INIT_IN_PROGRESS, false)
            runCatching {
                Log.w(TAG, "Prior GPU delegate crash detected; blacklisting GPU in favor of XNNPACK.")
            }
            return false
        }
        return true
    }

    fun markGpuAttemptStarted() {
        store.putBooleanSync(KEY_GPU_INIT_IN_PROGRESS, true)
    }

    fun markGpuInferenceSucceeded() {
        if (store.getBoolean(KEY_GPU_INIT_IN_PROGRESS, false)) {
            store.putBooleanSync(KEY_GPU_INIT_IN_PROGRESS, false)
        }
    }

    fun markGpuFailed() {
        store.putBooleanSync(KEY_GPU_INIT_IN_PROGRESS, false)
        store.putBooleanSync(KEY_GPU_BLACKLISTED, true)
    }

    fun isBlacklisted(): Boolean = store.getBoolean(KEY_GPU_BLACKLISTED, false)

    fun isInitInProgress(): Boolean = store.getBoolean(KEY_GPU_INIT_IN_PROGRESS, false)

    fun statusLabel(delegatePreference: LiteRtDelegatePreference): String = when {
        isBlacklisted() -> "Tripped (XNNPACK Fallback)"
        delegatePreference == LiteRtDelegatePreference.XNNPACK_CPU -> "CPU-Locked (Standby)"
        isInitInProgress() -> "Guarding GPU Init"
        else -> "Armed (Healthy)"
    }

    companion object {
        private const val TAG = "GpuCrashSentinel"
        const val KEY_GPU_INIT_IN_PROGRESS = "gpu_init_in_progress"
        const val KEY_GPU_BLACKLISTED = "gpu_blacklisted"
    }
}
