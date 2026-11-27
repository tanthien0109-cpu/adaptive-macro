package com.adaptivemacro

import android.app.Application
import android.util.Log
import com.adaptivemacro.repository.AdaptiveProfileRepository
import org.opencv.android.OpenCVLoader

/**
 * Application entry point for Adaptive Macro.
 * Initializes OpenCV native bindings safely and provides the local profile repository.
 */
class AdaptiveMacroApp : Application() {

    val profileRepository: AdaptiveProfileRepository by lazy {
        AdaptiveProfileRepository(this)
    }

    var isOpenCvInitialized: Boolean = false
        private set

    override fun onCreate() {
        super.onCreate()
        isOpenCvInitialized = initOpenCvSafely()
    }

    private fun initOpenCvSafely(): Boolean {
        return try {
            val loaded = OpenCVLoader.initLocal()
            if (loaded) {
                Log.i(TAG, "OpenCV initialized successfully via initLocal()")
            } else {
                Log.w(TAG, "OpenCVLoader.initLocal() returned false; falling back where needed")
            }
            loaded
        } catch (t: Throwable) {
            // Avoid crashing in environments (such as JVM unit tests) where native OpenCV libs are absent.
            Log.w(TAG, "OpenCV initialization failed safely: ${t.message}", t)
            false
        }
    }

    companion object {
        private const val TAG = "AdaptiveMacroApp"
    }
}
