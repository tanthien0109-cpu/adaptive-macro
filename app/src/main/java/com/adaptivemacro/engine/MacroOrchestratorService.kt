package com.adaptivemacro.engine

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.RectF
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.lifecycle.LifecycleService
import com.adaptivemacro.R
import com.adaptivemacro.accessibility.GestureHumanizer
import com.adaptivemacro.accessibility.MacroAccessibilityService
import com.adaptivemacro.capture.ScreenCaptureManager
import com.adaptivemacro.input.AccessibilityInputDriver
import com.adaptivemacro.input.InputDriver
import com.adaptivemacro.input.InputDriverMode
import com.adaptivemacro.input.ProInputPlatform
import com.adaptivemacro.model.AdaptiveMacroProfile
import com.adaptivemacro.model.RecordedInteraction
import com.adaptivemacro.model.WatchdogAction
import com.adaptivemacro.overlay.FloatingOverlayController
import com.adaptivemacro.repository.AdaptiveProfileRepository
import com.adaptivemacro.repository.ProfileCompiler
import com.adaptivemacro.security.ForegroundAppSafetyPolicy
import com.adaptivemacro.security.SafetyDecision
import com.adaptivemacro.ui.MainActivity
import com.adaptivemacro.vision.ContextVisionEngine
import com.adaptivemacro.vision.DeviceCapabilityProfile
import com.adaptivemacro.vision.HardwareTier
import com.adaptivemacro.vision.SemanticEmbeddingEngine
import com.adaptivemacro.vision.VisionMatchResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class MacroEngineMode {
    IDLE,
    RECORDING,
    REVIEWING,
    COMPILING,
    RUNNING,
    PAUSED,
    WATCHDOG_PAUSED
}

data class CompileProgressState(
    val stageLabel: String = "",
    val progress: Float = 0f,
    val completedProfileId: String? = null
)

data class MacroEngineUiState(
    val mode: MacroEngineMode = MacroEngineMode.IDLE,
    val activeProfileId: String? = null,
    val activeProfileName: String? = null,
    val recordedTapCount: Int = 0,
    val lastMatchedState: String? = null,
    val lastMatchedAnchor: String? = null,
    val lastConfidence: Float = 0f,
    val watchdogMessage: String? = null,
    val isCapturing: Boolean = false,
    val inputDriverMode: InputDriverMode = InputDriverMode.ACCESSIBILITY_DEFAULT,
    val hardwareTier: String = HardwareTier.EMULATOR_X86.name,
    val activeDelegate: String = "Initializing",
    val tier2ModelLoaded: Boolean = false,
    val gpuSentinelStatus: String = "Standby",
    val activeVisionTier: String = "T0",
    val lastTier2LatencyMs: Long = 0L,
    val compileProgress: CompileProgressState = CompileProgressState(),
    val recordingTargetPackage: String = ""
)

/**
 * Foreground orchestrator service unifying screen capture, on-device vision evaluation,
 * floating Compose HUD control, recording/compiling, dual-mode [InputDriver] routing,
 * and autonomous humanized macro execution.
 */
class MacroOrchestratorService : LifecycleService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var capabilityProfile: DeviceCapabilityProfile? = null
    private var captureManager: ScreenCaptureManager? = null
    private var visionEngine: ContextVisionEngine? = null
    private var profileRepository: AdaptiveProfileRepository? = null
    private var overlayController: FloatingOverlayController? = null

    private var accessibilityDriver: AccessibilityInputDriver? = null
    private var proDriver: InputDriver? = null

    private var executionJob: Job? = null

    private val recordingsMutex = Mutex()
    private val recordedInteractions = mutableListOf<RecordedInteraction>()

    @Volatile
    private var recordingTargetPackage: String = ""

    @Volatile
    private var loadedProfile: AdaptiveMacroProfile? = null

    private val activeInputDriver: InputDriver?
        get() = when (_uiState.value.inputDriverMode) {
            InputDriverMode.ACCESSIBILITY_DEFAULT -> accessibilityDriver
            InputDriverMode.SHIZUKU_PRO -> proDriver ?: accessibilityDriver
        }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this

        val detectedProfile = DeviceCapabilityProfile.detect(this)
        capabilityProfile = detectedProfile

        captureManager = ScreenCaptureManager(
            context = this,
            workingShortEdgePx = detectedProfile.workingShortEdgePx
        )
        visionEngine = ContextVisionEngine(
            context = this,
            capabilityProfile = detectedProfile,
            onLiteRtInitialized = {
                syncHardwareAndAiStatus()
            }
        )
        profileRepository = AdaptiveProfileRepository(this)
        syncHardwareAndAiStatus()

        overlayController = FloatingOverlayController(
            context = this,
            stateFlow = uiState,
            onRecordClick = {
                val fgPkg = resolveTargetPackageCandidate()
                requestStartRecording(fgPkg)
            },
            onStopAndReturnClick = {
                requestStopRecordingAndReturnToApp(this@MacroOrchestratorService)
            },
            onPlayClick = {
                requestStartExecution(_uiState.value.activeProfileId)
            },
            onPauseClick = {
                requestPause()
            },
            onStopClick = {
                requestStop()
            },
            onTapCaptured = { rawX, rawY ->
                if (_uiState.value.inputDriverMode == InputDriverMode.ACCESSIBILITY_DEFAULT) {
                    accessibilityDriver?.onInterceptedTap(rawX, rawY)
                } else {
                    onRecordedTap(rawX, rawY)
                }
            }
        )

        accessibilityDriver = AccessibilityInputDriver(
            scope = serviceScope,
            onSetOverlayIntercept = { enabled ->
                overlayController?.setTouchCaptureEnabled(enabled)
            }
        )

        proDriver = ProInputPlatform.createProDriver(
            context = this,
            scope = serviceScope,
            screenSizeProvider = { resolveScreenDimensions() }
        )

        observeRecordingForegroundSafety()

        Log.i(
            TAG,
            "Service created; ${detectedProfile.toLogSummary()}; " +
                "liteRt='${visionEngine?.activeLiteRtDelegateName}'; driver=${_uiState.value.inputDriverMode}"
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)

        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                handleStop()
                stopSelf()
                return START_NOT_STICKY
            }

            ACTION_START_CAPTURE_AND_OVERLAY -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val projectionData = extractProjectionData(intent)
                val profileId = intent.getStringExtra(EXTRA_PROFILE_ID)
                val hasNewConsentToken = resultCode == Activity.RESULT_OK && projectionData != null

                if (!hasNewConsentToken && !_uiState.value.isCapturing) {
                    Log.w(TAG, "Refusing start without valid MediaProjection consent token")
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (!startForegroundMediaProjectionSafe()) {
                    stopSelf()
                    return START_NOT_STICKY
                }

                if (resultCode == Activity.RESULT_OK && projectionData != null) {
                    if (!startCapture(resultCode, projectionData)) {
                        stopSelf()
                        return START_NOT_STICKY
                    }
                }

                overlayController?.show()

                if (!profileId.isNullOrBlank()) {
                    loadProfileMetadata(profileId)
                }
                return START_NOT_STICKY
            }

            else -> {
                Log.w(TAG, "Ignoring start without valid action (${intent?.action})")
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        captureManager?.onConfigurationChanged()
        overlayController?.onConfigurationChanged()
    }

    override fun onDestroy() {
        executionJob?.cancel()
        executionJob = null

        // Release input drivers BEFORE cancelling serviceScope so suspended
        // AccessibilityInputDriver.onInterceptedTap finally blocks see isRecordingActive == false
        // and do not re-enable overlay intercept during teardown.
        try {
            accessibilityDriver?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing AccessibilityInputDriver", t)
        }
        accessibilityDriver = null

        try {
            proDriver?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Error releasing ProInputPlatform driver", t)
        }
        proDriver = null

        serviceScope.cancel()

        try {
            overlayController?.hide()
        } catch (t: Throwable) {
            Log.w(TAG, "Error hiding FloatingOverlayController", t)
        }
        overlayController = null

        try {
            captureManager?.stop()
        } catch (t: Throwable) {
            Log.w(TAG, "Error stopping ScreenCaptureManager", t)
        }
        captureManager = null

        try {
            visionEngine?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Error closing ContextVisionEngine", t)
        }
        visionEngine = null

        _uiState.update {
            MacroEngineUiState(
                inputDriverMode = it.inputDriverMode,
                hardwareTier = it.hardwareTier,
                activeDelegate = it.activeDelegate,
                tier2ModelLoaded = SemanticEmbeddingEngine.hasBundledModelAsset(this),
                gpuSentinelStatus = it.gpuSentinelStatus
            )
        }
        _recordedSession.value = emptyList()
        if (activeInstance === this) {
            activeInstance = null
        }
        super.onDestroy()
    }

    private fun syncHardwareAndAiStatus() {
        val cap = capabilityProfile
        val vision = visionEngine
        _uiState.update { state ->
            state.copy(
                hardwareTier = cap?.tier?.name ?: state.hardwareTier,
                activeDelegate = vision?.activeLiteRtDelegateShortLabel ?: state.activeDelegate,
                tier2ModelLoaded = vision?.isTier2ModelLoaded
                    ?: SemanticEmbeddingEngine.hasBundledModelAsset(this),
                gpuSentinelStatus = vision?.gpuSentinelStatusLabel ?: state.gpuSentinelStatus,
                lastTier2LatencyMs = vision?.lastTier2InferenceMs ?: state.lastTier2LatencyMs
            )
        }
    }

    private fun observeRecordingForegroundSafety() {
        serviceScope.launch {
            combine(
                MacroAccessibilityService.currentForegroundPackage,
                MainActivity.isForeground,
                _uiState.map { it.mode }.distinctUntilChanged()
            ) { fgPkg, ownAppFg, mode ->
                Triple(fgPkg, ownAppFg, mode)
            }.distinctUntilChanged().collect { (fgPkg, ownAppFg, mode) ->
                if (mode == MacroEngineMode.RECORDING) {
                    val decision = ForegroundAppSafetyPolicy.canCaptureOrRecord(
                        foregroundPackage = fgPkg,
                        isOwnAppInForeground = ownAppFg
                    )
                    val blocked = decision is SafetyDecision.Blocked
                    accessibilityDriver?.setSafetySuspended(blocked)
                    if (decision is SafetyDecision.Blocked) {
                        _uiState.update { it.copy(watchdogMessage = decision.reason) }
                    } else {
                        _uiState.update {
                            it.copy(watchdogMessage = it.watchdogMessage?.takeUnless { msg -> msg.startsWith("Paused") })
                        }
                    }
                } else {
                    accessibilityDriver?.setSafetySuspended(false)
                }
            }
        }
    }

    private fun startForegroundMediaProjectionSafe(): Boolean {
        ensureNotificationChannel()
        val notification = buildForegroundNotification()
        return try {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
            true
        } catch (se: SecurityException) {
            Log.e(TAG, "MediaProjection foreground service rejected by OS", se)
            false
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to enter MediaProjection foreground state", t)
            false
        }
    }

    private fun startCapture(resultCode: Int, projectionData: Intent): Boolean {
        val manager = captureManager ?: return false
        return try {
            manager.setTargetFps(idleFps())
            manager.start(resultCode, projectionData) {
                _uiState.update { it.copy(isCapturing = false) }
                handlePause()
            }
            _uiState.update { it.copy(isCapturing = true, watchdogMessage = null) }
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to start MediaProjection capture", t)
            _uiState.update {
                it.copy(
                    isCapturing = false,
                    watchdogMessage = "Screen capture failed to start"
                )
            }
            false
        }
    }

    private fun loadProfileMetadata(profileId: String) {
        val repo = profileRepository ?: return
        serviceScope.launch(Dispatchers.IO) {
            val profile = repo.loadProfile(profileId)
            if (profile != null) {
                loadedProfile = profile
                _uiState.update {
                    it.copy(
                        activeProfileId = profile.profileId,
                        activeProfileName = profile.name
                    )
                }
            }
        }
    }

    private fun handleSetInputDriverMode(newMode: InputDriverMode) {
        if (newMode == InputDriverMode.SHIZUKU_PRO && !ProInputPlatform.SUPPORTS_PRO_DRIVER) {
            _uiState.update { it.copy(inputDriverMode = InputDriverMode.ACCESSIBILITY_DEFAULT) }
            return
        }
        val previousMode = _uiState.value.inputDriverMode
        if (previousMode == newMode) {
            if (newMode == InputDriverMode.SHIZUKU_PRO) {
                ProInputPlatform.refreshDriverReadiness(proDriver)
            }
            return
        }

        val wasRecording = _uiState.value.mode == MacroEngineMode.RECORDING
        if (wasRecording) {
            activeInputDriver?.stopTouchRecording()
        }

        _uiState.update { it.copy(inputDriverMode = newMode) }
        Log.i(TAG, "Switched InputDriverMode: $previousMode -> $newMode")
        if (newMode == InputDriverMode.SHIZUKU_PRO) {
            ProInputPlatform.refreshDriverReadiness(proDriver)
        }

        if (wasRecording) {
            activeInputDriver?.startTouchRecording { rawX, rawY ->
                handleRecordedTap(rawX, rawY)
            }
        }
    }

    private fun handleStartRecording(targetPackage: String) {
        executionJob?.cancel()
        executionJob = null

        recordingTargetPackage = targetPackage
        captureManager?.setTargetFps(idleFps())

        // Ensure neither driver leaves an active listener/overlay before starting the selected one.
        accessibilityDriver?.stopTouchRecording()
        proDriver?.stopTouchRecording()

        serviceScope.launch {
            recordingsMutex.withLock {
                recordedInteractions.clear()
                _recordedSession.value = emptyList()
            }
            val initialDecision = ForegroundAppSafetyPolicy.canCaptureOrRecord(
                foregroundPackage = MacroAccessibilityService.currentForegroundPackage.value,
                isOwnAppInForeground = MainActivity.isForeground.value
            )
            accessibilityDriver?.setSafetySuspended(initialDecision is SafetyDecision.Blocked)
            _uiState.update {
                it.copy(
                    mode = MacroEngineMode.RECORDING,
                    recordedTapCount = 0,
                    recordingTargetPackage = targetPackage,
                    lastMatchedState = null,
                    lastMatchedAnchor = null,
                    lastConfidence = 0f,
                    compileProgress = CompileProgressState(),
                    watchdogMessage = (initialDecision as? SafetyDecision.Blocked)?.reason
                )
            }
            Log.i(
                TAG,
                "Mode -> RECORDING (targetPackage='$targetPackage', driver=${_uiState.value.inputDriverMode})"
            )
            activeInputDriver?.startTouchRecording { rawX, rawY ->
                handleRecordedTap(rawX, rawY)
            }
        }
    }

    private fun handleRecordedTap(rawX: Float, rawY: Float) {
        if (_uiState.value.mode != MacroEngineMode.RECORDING) return
        val decision = ForegroundAppSafetyPolicy.canCaptureOrRecord(
            foregroundPackage = MacroAccessibilityService.currentForegroundPackage.value,
            isOwnAppInForeground = MainActivity.isForeground.value
        )
        if (decision is SafetyDecision.Blocked) {
            _uiState.update { it.copy(watchdogMessage = decision.reason) }
            return
        }
        val manager = captureManager ?: return
        val vision = visionEngine ?: return

        val frameSnapshot = manager.acquireLatestFrameCopy() ?: return
        val tapTimestampMs = System.currentTimeMillis()
        val physWidth = manager.screenWidth.takeIf { it > 0 } ?: frameSnapshot.width
        val physHeight = manager.screenHeight.takeIf { it > 0 } ?: frameSnapshot.height

        serviceScope.launch(Dispatchers.Default) {
            try {
                val interaction = vision.extractObservation(
                    fullFrame = frameSnapshot,
                    tapX = rawX,
                    tapY = rawY,
                    screenWidth = physWidth,
                    screenHeight = physHeight,
                    timestampMs = tapTimestampMs
                )
                val count = recordingsMutex.withLock {
                    recordedInteractions.add(interaction)
                    _recordedSession.value = recordedInteractions.toList()
                    recordedInteractions.size
                }
                _uiState.update {
                    it.copy(
                        recordedTapCount = count,
                        lastTier2LatencyMs = vision.lastTier2InferenceMs
                    )
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to extract observation for recorded tap", t)
            } finally {
                if (!frameSnapshot.isRecycled) {
                    frameSnapshot.recycle()
                }
            }
        }
    }

    private fun handleStopRecordingAndReturn(context: Context) {
        executionJob?.cancel()
        executionJob = null
        activeInputDriver?.stopTouchRecording()
        overlayController?.setTouchCaptureEnabled(false)
        captureManager?.setTargetFps(idleFps())

        val snapshot = _recordedSession.value
        val detectedTarget = recordingTargetPackage.ifBlank { resolveTargetPackageCandidate() }
        recordingTargetPackage = detectedTarget

        _uiState.update {
            it.copy(
                mode = if (snapshot.isNotEmpty()) MacroEngineMode.REVIEWING else MacroEngineMode.IDLE,
                recordingTargetPackage = detectedTarget,
                compileProgress = CompileProgressState(),
                watchdogMessage = if (snapshot.isEmpty()) "No taps captured during recording" else null
            )
        }
        Log.i(TAG, "Mode -> ${if (snapshot.isNotEmpty()) "REVIEWING" else "IDLE"} (taps=${snapshot.size}, returnToApp=true)")

        val returnIntent = Intent().apply {
            setClassName(context.packageName, "com.adaptivemacro.ui.MainActivity")
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            putExtra(EXTRA_OPEN_SESSION_REVIEW, snapshot.isNotEmpty())
        }
        runCatching { context.startActivity(returnIntent) }
            .onFailure { Log.w(TAG, "Unable to bring MainActivity to foreground", it) }
    }

    private fun handleRemoveRecordedInteraction(interactionId: String) {
        serviceScope.launch {
            val updated = recordingsMutex.withLock {
                recordedInteractions.removeAll { it.interactionId == interactionId }
                recordedInteractions.toList().also { _recordedSession.value = it }
            }
            _uiState.update {
                it.copy(
                    recordedTapCount = updated.size,
                    mode = if (updated.isEmpty() && it.mode == MacroEngineMode.REVIEWING) {
                        MacroEngineMode.IDLE
                    } else {
                        it.mode
                    }
                )
            }
        }
    }

    private fun handleMoveRecordedInteraction(fromIndex: Int, toIndex: Int) {
        serviceScope.launch {
            recordingsMutex.withLock {
                if (fromIndex in recordedInteractions.indices &&
                    toIndex in recordedInteractions.indices &&
                    fromIndex != toIndex
                ) {
                    val item = recordedInteractions.removeAt(fromIndex)
                    recordedInteractions.add(toIndex, item)
                    _recordedSession.value = recordedInteractions.toList()
                }
            }
        }
    }

    private fun handleRenameRecordedInteraction(interactionId: String, label: String) {
        serviceScope.launch {
            recordingsMutex.withLock {
                val idx = recordedInteractions.indexOfFirst { it.interactionId == interactionId }
                if (idx >= 0) {
                    recordedInteractions[idx] = recordedInteractions[idx].copy(
                        customLabel = label.trim().ifBlank { null }
                    )
                    _recordedSession.value = recordedInteractions.toList()
                }
            }
        }
    }

    private fun handleDiscardRecordedSession() {
        serviceScope.launch {
            recordingsMutex.withLock {
                recordedInteractions.clear()
                _recordedSession.value = emptyList()
            }
            _uiState.update {
                it.copy(
                    mode = MacroEngineMode.IDLE,
                    recordedTapCount = 0,
                    compileProgress = CompileProgressState(),
                    watchdogMessage = null
                )
            }
        }
    }

    private fun handleCompileAndSave(
        profileName: String,
        targetPackage: String,
        preserveOrder: Boolean = false
    ) {
        executionJob?.cancel()
        executionJob = null
        activeInputDriver?.stopTouchRecording()
        overlayController?.setTouchCaptureEnabled(false)

        val repo = profileRepository ?: return
        val vision = visionEngine

        serviceScope.launch(Dispatchers.Default) {
            val snapshot = recordingsMutex.withLock { recordedInteractions.toList() }
            if (snapshot.isEmpty()) {
                _uiState.update {
                    it.copy(
                        mode = MacroEngineMode.IDLE,
                        compileProgress = CompileProgressState(),
                        watchdogMessage = "Record at least one tap before compiling"
                    )
                }
                return@launch
            }

            _uiState.update {
                it.copy(
                    mode = MacroEngineMode.COMPILING,
                    compileProgress = CompileProgressState(
                        stageLabel = "Extracting OpenCV features (pHash / ORB / NCC)...",
                        progress = 0.28f
                    ),
                    watchdogMessage = null
                )
            }
            Log.i(TAG, "Mode -> COMPILING (interactions=${snapshot.size}, preserveOrder=$preserveOrder)")

            try {
                delay(180L)
                _uiState.update {
                    it.copy(
                        compileProgress = CompileProgressState(
                            stageLabel = if (vision?.isTier2ModelLoaded == true) {
                                "Computing LiteRT Tier 2 embeddings (${vision.activeLiteRtDelegateShortLabel})..."
                            } else {
                                "Preparing anchor descriptors..."
                            },
                            progress = 0.66f
                        )
                    )
                }

                // Backfill Tier 2 anchor embeddings if any observation lacked one while model is loaded.
                val enrichedSnapshot = if (vision != null && vision.isTier2ModelLoaded) {
                    snapshot.map { item ->
                        if (item.semanticEmbedding == null && item.templatePatchPngBytes != null) {
                            item.copy(
                                semanticEmbedding = vision.computeEmbeddingFromPngBytes(item.templatePatchPngBytes)
                            )
                        } else {
                            item
                        }
                    }
                } else {
                    snapshot
                }

                _uiState.update {
                    it.copy(
                        compileProgress = CompileProgressState(
                            stageLabel = "Saving compiled macro profile...",
                            progress = 0.92f
                        )
                    )
                }

                val resolvedName = profileName.ifBlank { "Adaptive Macro" }
                val resolvedPkg = targetPackage.ifBlank { recordingTargetPackage }
                val compiled = ProfileCompiler.compile(
                    name = resolvedName,
                    targetPackage = resolvedPkg,
                    interactions = enrichedSnapshot,
                    preserveInputOrder = preserveOrder,
                    templateWriter = { profileId, anchorId, pngBytes ->
                        repo.saveTemplatePatch(profileId, anchorId, pngBytes)
                    }
                )
                repo.saveProfile(compiled)
                loadedProfile = compiled

                recordingsMutex.withLock {
                    recordedInteractions.clear()
                    _recordedSession.value = emptyList()
                }

                _uiState.update {
                    it.copy(
                        mode = MacroEngineMode.PAUSED,
                        activeProfileId = compiled.profileId,
                        activeProfileName = compiled.name,
                        recordedTapCount = 0,
                        lastTier2LatencyMs = vision?.lastTier2InferenceMs ?: it.lastTier2LatencyMs,
                        compileProgress = CompileProgressState(
                            stageLabel = "Profile compiled",
                            progress = 1f,
                            completedProfileId = compiled.profileId
                        ),
                        watchdogMessage = null
                    )
                }
                Log.i(
                    TAG,
                    "Mode -> PAUSED (compiled profileId=${compiled.profileId}, states=${compiled.states.size}, " +
                        "anchors=${compiled.states.sumOf { it.targetAnchors.size }})"
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to compile and save profile", t)
                _uiState.update {
                    it.copy(
                        mode = MacroEngineMode.REVIEWING,
                        compileProgress = CompileProgressState(),
                        watchdogMessage = "Compile error: ${t.message ?: "unknown"}"
                    )
                }
            }
        }
    }

    private fun handleStartExecution(profileId: String?) {
        executionJob?.cancel()
        executionJob = null
        activeInputDriver?.stopTouchRecording()
        overlayController?.setTouchCaptureEnabled(false)

        val repo = profileRepository ?: return

        executionJob = serviceScope.launch(Dispatchers.Default) {
            val profile = resolveExecutionProfile(repo, profileId)
            if (profile == null) {
                _uiState.update {
                    it.copy(
                        mode = MacroEngineMode.IDLE,
                        watchdogMessage = "No saved profile selected or available"
                    )
                }
                return@launch
            }

            loadedProfile = profile
            _uiState.update {
                it.copy(
                    mode = MacroEngineMode.RUNNING,
                    activeProfileId = profile.profileId,
                    activeProfileName = profile.name,
                    watchdogMessage = null
                )
            }
            Log.i(
                TAG,
                "Mode -> RUNNING (profile='${profile.name}', states=${profile.states.size}, driver=${_uiState.value.inputDriverMode})"
            )

            runAutonomousLoop(profile)
        }
    }

    private suspend fun resolveExecutionProfile(
        repo: AdaptiveProfileRepository,
        requestedProfileId: String?
    ): AdaptiveMacroProfile? {
        if (!requestedProfileId.isNullOrBlank()) {
            val cached = loadedProfile?.takeIf { it.profileId == requestedProfileId }
            if (cached != null) return cached
            return repo.loadProfile(requestedProfileId)
        }

        val currentCached = loadedProfile
        if (currentCached != null) return currentCached

        val activeId = _uiState.value.activeProfileId
        if (!activeId.isNullOrBlank()) {
            return repo.loadProfile(activeId)
        }

        return repo.listProfiles().firstOrNull()
    }

    private suspend fun CoroutineScope.runAutonomousLoop(profile: AdaptiveMacroProfile) {
        val manager = captureManager ?: return
        val vision = visionEngine ?: return

        val anchorLastFiredMs = mutableMapOf<String, Long>()
        val consecutiveFireCounts = mutableMapOf<String, Int>()
        var lastFiredAnchorId: String? = null

        var lastNonStaticHash: Long? = null
        var staticSinceMs = System.currentTimeMillis()
        var currentPollDelayMs = DEFAULT_POLL_INTERVAL_MS

        manager.setTargetFps(activeBurstFps())

        while (isActive && _uiState.value.mode == MacroEngineMode.RUNNING) {
            val safetyDecision = ForegroundAppSafetyPolicy.canDispatchAutonomousGesture(
                foregroundPackage = MacroAccessibilityService.currentForegroundPackage.value,
                isOwnAppInForeground = MainActivity.isForeground.value,
                expectedTargetPackage = profile.targetPackage
            )
            if (safetyDecision is SafetyDecision.Blocked) {
                staticSinceMs = System.currentTimeMillis()
                manager.setTargetFps(unknownFps())
                _uiState.update {
                    it.copy(
                        activeVisionTier = "SAFE",
                        watchdogMessage = safetyDecision.reason
                    )
                }
                delay(BACKOFF_MAX_POLL_MS)
                continue
            }

            if (!manager.tryBeginVisionPass()) {
                delay(NO_FRAME_RETRY_MS)
                continue
            }

            var frame: android.graphics.Bitmap? = null
            var frameWidth = 1
            var frameHeight = 1
            var screenWidth = 1
            var screenHeight = 1
            val nowMs = System.currentTimeMillis()

            val matchResult = try {
                frame = manager.acquireLatestFrameCopy()
                if (frame == null) {
                    null
                } else {
                    frameWidth = frame.width.coerceAtLeast(1)
                    frameHeight = frame.height.coerceAtLeast(1)
                    screenWidth = manager.screenWidth.takeIf { it > 0 } ?: frameWidth
                    screenHeight = manager.screenHeight.takeIf { it > 0 } ?: frameHeight

                    val effectiveLastFired = buildEffectiveCooldownMap(
                        profile = profile,
                        anchorLastFiredMs = anchorLastFiredMs,
                        consecutiveFireCounts = consecutiveFireCounts,
                        nowMs = nowMs
                    )
                    vision.evaluateFrame(
                        fullFrame = frame,
                        profile = profile,
                        anchorLastFiredMs = effectiveLastFired,
                        nowMs = nowMs
                    )
                }
            } finally {
                frame?.let { if (!it.isRecycled) it.recycle() }
                manager.endVisionPass()
            }

            if (matchResult == null) {
                delay(NO_FRAME_RETRY_MS)
                continue
            }

            val currentGlobalHash = when (matchResult) {
                is VisionMatchResult.Matched -> matchResult.globalPHash
                is VisionMatchResult.StateMatchedNoAction -> matchResult.globalPHash
                is VisionMatchResult.UnknownState -> matchResult.globalPHash
                is VisionMatchResult.SkippedByTier0 -> matchResult.globalPHash
            }

            val watchdogTripped = evaluateWatchdog(
                profile = profile,
                vision = vision,
                currentGlobalHash = currentGlobalHash,
                nowMs = nowMs,
                lastNonStaticHash = lastNonStaticHash,
                staticSinceMs = staticSinceMs,
                screenWidth = screenWidth,
                screenHeight = screenHeight
            )
            lastNonStaticHash = watchdogTripped.nextHash
            staticSinceMs = watchdogTripped.nextStaticSinceMs

            if (watchdogTripped.shouldPause) {
                break
            }
            if (watchdogTripped.didRecoverAction) {
                delay(WATCHDOG_RECOVERY_DELAY_MS)
                continue
            }

            when (matchResult) {
                is VisionMatchResult.Matched -> {
                    val anchor = matchResult.anchor
                    val screenBounds = scaleBoundsToScreen(
                        captureBounds = matchResult.detectedBounds,
                        captureWidth = frameWidth,
                        captureHeight = frameHeight,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight
                    )

                    _uiState.update {
                        it.copy(
                            lastMatchedState = matchResult.state.label,
                            lastMatchedAnchor = anchor.label,
                            lastConfidence = matchResult.confidence,
                            activeVisionTier = matchResult.activeTier,
                            lastTier2LatencyMs = vision.lastTier2InferenceMs,
                            watchdogMessage = null
                        )
                    }

                    val driver = activeInputDriver
                    if (driver == null) {
                        _uiState.update {
                            it.copy(watchdogMessage = "Input driver unavailable")
                        }
                        delay(BACKOFF_MAX_POLL_MS)
                        continue
                    }

                    val executed = driver.dispatchGesture(
                        bounds = screenBounds,
                        payload = anchor.actionPayload,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight
                    )

                    val settleMs = if (executed) {
                        val firedAtMs = System.currentTimeMillis()
                        anchorLastFiredMs[anchor.anchorId] = firedAtMs
                        if (lastFiredAnchorId == anchor.anchorId) {
                            consecutiveFireCounts[anchor.anchorId] =
                                (consecutiveFireCounts[anchor.anchorId] ?: 0) + 1
                        } else {
                            consecutiveFireCounts.clear()
                            consecutiveFireCounts[anchor.anchorId] = 1
                            lastFiredAnchorId = anchor.anchorId
                        }
                        GestureHumanizer.samplePostTapSettleWindowMs().also { settle ->
                            vision.notifyTapDispatched(firedAtMs, settle)
                        }
                    } else {
                        if (!driver.isReady.value) {
                            val label = if (driver.mode == InputDriverMode.SHIZUKU_PRO) {
                                "Shizuku driver not ready"
                            } else {
                                "Accessibility service disconnected"
                            }
                            _uiState.update { it.copy(watchdogMessage = label) }
                        }
                        0L
                    }

                    val postDelayMs = maxOf(
                        GestureHumanizer.samplePostDelayMs(anchor.actionPayload),
                        settleMs
                    )
                    Log.i(
                        TAG,
                        "Dispatched ${anchor.actionPayload.gestureType} for '${anchor.label}' at " +
                            "[${screenBounds.left.toInt()},${screenBounds.top.toInt()}," +
                            "${screenBounds.right.toInt()},${screenBounds.bottom.toInt()}] -> " +
                            "ok=$executed, nextDelay=${postDelayMs}ms (settle=${settleMs}ms)"
                    )
                    currentPollDelayMs = HIT_POLL_INTERVAL_MS
                    manager.setTargetFps(activeBurstFps())
                    delay(postDelayMs)
                }

                is VisionMatchResult.StateMatchedNoAction -> {
                    _uiState.update {
                        it.copy(
                            lastMatchedState = matchResult.state.label,
                            lastMatchedAnchor = null,
                            lastConfidence = 0f,
                            activeVisionTier = matchResult.activeTier,
                            lastTier2LatencyMs = vision.lastTier2InferenceMs,
                            watchdogMessage = it.watchdogMessage?.takeUnless { msg -> msg.startsWith("Paused") }
                        )
                    }
                    currentPollDelayMs = matchResult.state.pollingIntervalMs
                        .coerceIn(HIT_POLL_INTERVAL_MS, BACKOFF_MAX_POLL_MS)
                    manager.setTargetFps(idleFps())
                    delay(currentPollDelayMs)
                }

                is VisionMatchResult.SkippedByTier0 -> {
                    _uiState.update {
                        it.copy(
                            activeVisionTier = "T0",
                            watchdogMessage = it.watchdogMessage?.takeUnless { msg -> msg.startsWith("Paused") }
                        )
                    }
                    currentPollDelayMs = DEFAULT_POLL_INTERVAL_MS
                    manager.setTargetFps(idleFps())
                    delay(currentPollDelayMs)
                }

                is VisionMatchResult.UnknownState -> {
                    _uiState.update {
                        it.copy(
                            lastMatchedState = "Unknown",
                            lastMatchedAnchor = null,
                            lastConfidence = 0f,
                            activeVisionTier = matchResult.activeTier,
                            lastTier2LatencyMs = vision.lastTier2InferenceMs,
                            watchdogMessage = it.watchdogMessage?.takeUnless { msg -> msg.startsWith("Paused") }
                        )
                    }
                    currentPollDelayMs = (currentPollDelayMs + BACKOFF_STEP_MS)
                        .coerceAtMost(BACKOFF_MAX_POLL_MS)
                    manager.setTargetFps(unknownFps())
                    delay(currentPollDelayMs)
                }
            }
        }
    }

    private fun buildEffectiveCooldownMap(
        profile: AdaptiveMacroProfile,
        anchorLastFiredMs: Map<String, Long>,
        consecutiveFireCounts: Map<String, Int>,
        nowMs: Long
    ): Map<String, Long> {
        val result = anchorLastFiredMs.toMutableMap()
        for (state in profile.states) {
            for (anchor in state.targetAnchors) {
                val maxFires = anchor.triggerConditions.maxConsecutiveFires
                if (maxFires > 0 && (consecutiveFireCounts[anchor.anchorId] ?: 0) >= maxFires) {
                    // Suppress exhausted anchor via cooldown timestamp so lower-priority anchors can run.
                    result[anchor.anchorId] = nowMs
                }
            }
        }
        return result
    }

    private suspend fun evaluateWatchdog(
        profile: AdaptiveMacroProfile,
        vision: ContextVisionEngine,
        currentGlobalHash: Long,
        nowMs: Long,
        lastNonStaticHash: Long?,
        staticSinceMs: Long,
        screenWidth: Int,
        screenHeight: Int
    ): WatchdogStepResult {
        if (lastNonStaticHash == null) {
            return WatchdogStepResult(
                nextHash = currentGlobalHash,
                nextStaticSinceMs = nowMs,
                shouldPause = false,
                didRecoverAction = false
            )
        }

        val distance = vision.hammingDistance(currentGlobalHash, lastNonStaticHash)
        val config = profile.watchdogConfig
        if (distance > config.staticHammingThreshold) {
            return WatchdogStepResult(
                nextHash = currentGlobalHash,
                nextStaticSinceMs = nowMs,
                shouldPause = false,
                didRecoverAction = false
            )
        }

        if (nowMs - staticSinceMs < config.staticTimeoutMs) {
            return WatchdogStepResult(
                nextHash = lastNonStaticHash,
                nextStaticSinceMs = staticSinceMs,
                shouldPause = false,
                didRecoverAction = false
            )
        }

        val timeoutSec = (config.staticTimeoutMs / 1000L).coerceAtLeast(1L)
        Log.w(
            TAG,
            "Watchdog triggered: action=${config.action}, hammingDist=$distance <= ${config.staticHammingThreshold}, staticForMs=${nowMs - staticSinceMs}"
        )
        return when (config.action) {
            WatchdogAction.PAUSE -> {
                _uiState.update {
                    it.copy(
                        mode = MacroEngineMode.WATCHDOG_PAUSED,
                        watchdogMessage = "Watchdog: static screen for ${timeoutSec}s — paused"
                    )
                }
                Log.w(TAG, "Mode -> WATCHDOG_PAUSED (PAUSE)")
                WatchdogStepResult(
                    nextHash = currentGlobalHash,
                    nextStaticSinceMs = nowMs,
                    shouldPause = true,
                    didRecoverAction = false
                )
            }

            WatchdogAction.PRESS_BACK -> {
                val backed = activeInputDriver?.performBack() ?: false
                _uiState.update {
                    it.copy(
                        watchdogMessage = if (backed) {
                            "Watchdog: screen static ${timeoutSec}s — pressed Back"
                        } else {
                            "Watchdog: Back action unavailable"
                        }
                    )
                }
                WatchdogStepResult(
                    nextHash = null,
                    nextStaticSinceMs = nowMs,
                    shouldPause = false,
                    didRecoverAction = true
                )
            }

            WatchdogAction.TRIGGER_FALLBACK_THEN_PAUSE -> {
                val fallback = profile.fallbackDismissAnchor
                if (fallback != null) {
                    val fbBounds = fallback.normalizedBounds.toScreenRect(screenWidth, screenHeight)
                    activeInputDriver?.dispatchGesture(
                        bounds = fbBounds,
                        payload = fallback.actionPayload,
                        screenWidth = screenWidth,
                        screenHeight = screenHeight
                    )
                }
                _uiState.update {
                    it.copy(
                        mode = MacroEngineMode.WATCHDOG_PAUSED,
                        watchdogMessage = if (fallback != null) {
                            "Watchdog: triggered '${fallback.label}' & paused"
                        } else {
                            "Watchdog: static screen for ${timeoutSec}s — paused"
                        }
                    )
                }
                Log.w(TAG, "Mode -> WATCHDOG_PAUSED (TRIGGER_FALLBACK_THEN_PAUSE, fallback=${fallback?.label})")
                WatchdogStepResult(
                    nextHash = currentGlobalHash,
                    nextStaticSinceMs = nowMs,
                    shouldPause = true,
                    didRecoverAction = false
                )
            }
        }
    }

    private fun scaleBoundsToScreen(
        captureBounds: RectF,
        captureWidth: Int,
        captureHeight: Int,
        screenWidth: Int,
        screenHeight: Int
    ): RectF {
        val scaleX = screenWidth.toFloat() / captureWidth.coerceAtLeast(1).toFloat()
        val scaleY = screenHeight.toFloat() / captureHeight.coerceAtLeast(1).toFloat()
        return RectF(
            (captureBounds.left * scaleX).coerceIn(0f, screenWidth.toFloat()),
            (captureBounds.top * scaleY).coerceIn(0f, screenHeight.toFloat()),
            (captureBounds.right * scaleX).coerceIn(0f, screenWidth.toFloat()),
            (captureBounds.bottom * scaleY).coerceIn(0f, screenHeight.toFloat())
        )
    }

    private fun handlePause() {
        executionJob?.cancel()
        executionJob = null
        activeInputDriver?.stopTouchRecording()
        overlayController?.setTouchCaptureEnabled(false)
        captureManager?.setTargetFps(idleFps())
        _uiState.update { state ->
            val nextMode = if (state.mode == MacroEngineMode.WATCHDOG_PAUSED) {
                MacroEngineMode.WATCHDOG_PAUSED
            } else {
                MacroEngineMode.PAUSED
            }
            Log.i(TAG, "Mode -> $nextMode (driver=${state.inputDriverMode})")
            state.copy(mode = nextMode)
        }
    }

    private fun handleStop() {
        executionJob?.cancel()
        executionJob = null
        activeInputDriver?.stopTouchRecording()
        overlayController?.setTouchCaptureEnabled(false)
        captureManager?.setTargetFps(idleFps())
        serviceScope.launch {
            recordingsMutex.withLock {
                recordedInteractions.clear()
                _recordedSession.value = emptyList()
            }
            _uiState.update {
                it.copy(
                    mode = MacroEngineMode.IDLE,
                    recordedTapCount = 0,
                    lastMatchedState = null,
                    lastMatchedAnchor = null,
                    lastConfidence = 0f,
                    compileProgress = CompileProgressState(),
                    watchdogMessage = null
                )
            }
            Log.i(TAG, "Mode -> IDLE (stopped, driver=${_uiState.value.inputDriverMode})")
        }
    }

    private fun idleFps(): Float = capabilityProfile?.idleFps ?: IDLE_CAPTURE_FPS

    private fun activeBurstFps(): Float = capabilityProfile?.activeBurstFps ?: ACTIVE_CAPTURE_FPS

    private fun unknownFps(): Float = maxOf(1f, idleFps() * 0.75f)

    private fun resolveTargetPackageCandidate(): String {
        val fg = MacroAccessibilityService.currentForegroundPackage.value.trim()
        if (fg.isNotBlank() &&
            !ForegroundAppSafetyPolicy.isSensitivePackage(fg) &&
            !ForegroundAppSafetyPolicy.isKnownLauncherPackage(fg)
        ) {
            return fg
        }
        return loadedProfile?.targetPackage ?: ""
    }

    private fun resolveScreenDimensions(): Pair<Int, Int> {
        val manager = captureManager
        if (manager != null && manager.screenWidth > 0 && manager.screenHeight > 0) {
            return manager.screenWidth to manager.screenHeight
        }
        val wm = getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            ?: return resources.displayMetrics.widthPixels.coerceAtLeast(1) to
                resources.displayMetrics.heightPixels.coerceAtLeast(1)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        }
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getRealMetrics(metrics)
        return metrics.widthPixels.coerceAtLeast(1) to metrics.heightPixels.coerceAtLeast(1)
    }

    @Suppress("DEPRECATION")
    private fun extractProjectionData(intent: Intent): Intent? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_PROJECTION_DATA)
        }
    }

    private fun ensureNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(NOTIFICATION_CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
            }
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildForegroundNotification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent().setClassName(packageName, "com.adaptivemacro.ui.MainActivity")
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle("Adaptive Macro Active")
            .setContentText("On-device visual capture and gesture engine running")
            .setSmallIcon(R.drawable.ic_stat_macro)
            .setContentIntent(contentPendingIntent)
            .setOngoing(true)
            .build()
    }

    private data class WatchdogStepResult(
        val nextHash: Long?,
        val nextStaticSinceMs: Long,
        val shouldPause: Boolean,
        val didRecoverAction: Boolean
    )

    companion object {
        private const val TAG = "MacroOrchestratorSvc"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_CHANNEL_ID = "adaptive_macro_engine"

        private const val ACTION_START_CAPTURE_AND_OVERLAY =
            "com.adaptivemacro.action.START_CAPTURE_AND_OVERLAY"
        private const val ACTION_STOP_SERVICE =
            "com.adaptivemacro.action.STOP_SERVICE"

        private const val EXTRA_RESULT_CODE = "extra_result_code"
        private const val EXTRA_PROJECTION_DATA = "extra_projection_data"
        private const val EXTRA_PROFILE_ID = "extra_profile_id"

        private const val ACTIVE_CAPTURE_FPS = 4f
        private const val IDLE_CAPTURE_FPS = 2f

        private const val HIT_POLL_INTERVAL_MS = 200L
        private const val DEFAULT_POLL_INTERVAL_MS = 350L
        private const val BACKOFF_STEP_MS = 150L
        private const val BACKOFF_MAX_POLL_MS = 1000L
        private const val NO_FRAME_RETRY_MS = 200L
        private const val WATCHDOG_RECOVERY_DELAY_MS = 650L

        const val EXTRA_OPEN_SESSION_REVIEW = "extra_open_session_review"

        private val _uiState = MutableStateFlow(MacroEngineUiState())
        val uiState: StateFlow<MacroEngineUiState> = _uiState.asStateFlow()

        private val _recordedSession = MutableStateFlow<List<RecordedInteraction>>(emptyList())
        val recordedSession: StateFlow<List<RecordedInteraction>> = _recordedSession.asStateFlow()

        @Volatile
        private var activeInstance: MacroOrchestratorService? = null

        fun startCaptureAndOverlay(
            context: Context,
            resultCode: Int,
            projectionData: Intent,
            profileId: String? = null
        ) {
            val intent = Intent(context, MacroOrchestratorService::class.java).apply {
                action = ACTION_START_CAPTURE_AND_OVERLAY
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
                if (!profileId.isNullOrBlank()) {
                    putExtra(EXTRA_PROFILE_ID, profileId)
                }
            }
            context.startForegroundService(intent)
        }

        fun stopService(context: Context) {
            context.stopService(Intent(context, MacroOrchestratorService::class.java))
        }

        fun setInputDriverMode(mode: InputDriverMode) {
            val instance = activeInstance
            if (instance != null) {
                instance.handleSetInputDriverMode(mode)
            } else {
                _uiState.update { it.copy(inputDriverMode = mode) }
            }
        }

        fun requestStartRecording(targetPackage: String) {
            activeInstance?.handleStartRecording(targetPackage)
        }

        fun requestStopRecordingAndReturnToApp(context: Context) {
            activeInstance?.handleStopRecordingAndReturn(context)
        }

        fun removeRecordedInteraction(interactionId: String) {
            activeInstance?.handleRemoveRecordedInteraction(interactionId)
        }

        fun moveRecordedInteraction(fromIndex: Int, toIndex: Int) {
            activeInstance?.handleMoveRecordedInteraction(fromIndex, toIndex)
        }

        fun renameRecordedInteraction(interactionId: String, label: String) {
            activeInstance?.handleRenameRecordedInteraction(interactionId, label)
        }

        fun discardRecordedSession() {
            activeInstance?.handleDiscardRecordedSession()
        }

        fun requestCompileAndSave(
            profileName: String,
            targetPackage: String,
            preserveOrder: Boolean = false
        ) {
            activeInstance?.handleCompileAndSave(profileName, targetPackage, preserveOrder)
        }

        fun clearCompletedCompileFlag() {
            _uiState.update { it.copy(compileProgress = CompileProgressState()) }
        }

        fun requestStartExecution(profileId: String? = null) {
            activeInstance?.handleStartExecution(profileId)
        }

        fun requestPause() {
            activeInstance?.handlePause()
        }

        fun requestStop() {
            activeInstance?.handleStop()
        }

        fun onRecordedTap(rawX: Float, rawY: Float) {
            activeInstance?.handleRecordedTap(rawX, rawY)
        }
    }
}
