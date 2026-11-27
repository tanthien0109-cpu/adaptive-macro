package com.adaptivemacro.ui

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.FiberManualRecord
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.RateReview
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SportsEsports
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.adaptivemacro.accessibility.MacroAccessibilityService
import com.adaptivemacro.engine.MacroEngineMode
import com.adaptivemacro.engine.MacroEngineUiState
import com.adaptivemacro.engine.MacroOrchestratorService
import com.adaptivemacro.input.InputDriverMode
import com.adaptivemacro.input.ProInputPlatform
import com.adaptivemacro.model.AdaptiveMacroProfile
import com.adaptivemacro.repository.AdaptiveProfileRepository
import com.adaptivemacro.ui.theme.AdaptiveMacroTheme
import com.adaptivemacro.ui.theme.AdaptiveSpacing
import com.adaptivemacro.vision.DeviceCapabilityProfile
import com.adaptivemacro.vision.GpuDelegateCrashSentinel
import com.adaptivemacro.vision.LiteRtDelegatePreference
import com.adaptivemacro.vision.SemanticEmbeddingEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val SHIZUKU_PERMISSION_REQUEST_CODE = 4201
private val MAX_CONTENT_WIDTH = 720.dp

private data class ReadinessSnapshot(
    val hasOverlayPermission: Boolean = false,
    val hasNotificationPermission: Boolean = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU,
    val isAccessibilitySystemEnabled: Boolean = false,
    val shizukuBinderAlive: Boolean = false,
    val shizukuPermissionGranted: Boolean = false
)

private data class HardwareAiSummary(
    val capabilityProfile: DeviceCapabilityProfile,
    val plannedDelegateShort: String,
    val tier2AssetPresent: Boolean,
    val sentinelStatus: String
)

private sealed interface ActiveRoute {
    data object Dashboard : ActiveRoute
    data object SessionReview : ActiveRoute
    data class InspectProfile(val profileId: String) : ActiveRoute
}

class MainActivity : ComponentActivity() {

    private val repository by lazy { AdaptiveProfileRepository(this) }
    private var reviewIntentSignal by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val openReview = runCatching {
            intent?.getBooleanExtra(MacroOrchestratorService.EXTRA_OPEN_SESSION_REVIEW, false) == true
        }.getOrDefault(false)
        if (openReview) {
            reviewIntentSignal++
        }
        setContent {
            AdaptiveMacroTheme(darkTheme = true, dynamicColor = true) {
                AdaptiveMacroRoot(
                    repository = repository,
                    reviewIntentSignal = reviewIntentSignal
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        _isForeground.value = true
    }

    override fun onStop() {
        _isForeground.value = false
        super.onStop()
    }

    override fun onDestroy() {
        _isForeground.value = false
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val openReview = runCatching {
            intent.getBooleanExtra(MacroOrchestratorService.EXTRA_OPEN_SESSION_REVIEW, false)
        }.getOrDefault(false)
        if (openReview) {
            reviewIntentSignal++
        }
    }

    companion object {
        private val _isForeground = MutableStateFlow(false)
        val isForeground: StateFlow<Boolean> = _isForeground.asStateFlow()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AdaptiveMacroRoot(
    repository: AdaptiveProfileRepository,
    reviewIntentSignal: Int
) {
    val context = LocalContext.current
    val activity = context as? Activity
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    val isAccessibilityConnected by MacroAccessibilityService.isConnected.collectAsStateWithLifecycle()
    val engineState by MacroOrchestratorService.uiState.collectAsStateWithLifecycle()
    val recordedSession by MacroOrchestratorService.recordedSession.collectAsStateWithLifecycle()

    val localHardwareSummary = remember {
        val detected = DeviceCapabilityProfile.detect(context)
        val sentinel = GpuDelegateCrashSentinel(context)
        val delegateLabel = when (detected.delegatePreference) {
            LiteRtDelegatePreference.XNNPACK_CPU -> "XNNPACK_CPU"
            LiteRtDelegatePreference.GPU_FP16_WITH_XNNPACK_FALLBACK ->
                if (sentinel.isBlacklisted()) "XNNPACK_CPU" else "GPU_FP16"
        }
        HardwareAiSummary(
            capabilityProfile = detected,
            plannedDelegateShort = delegateLabel,
            tier2AssetPresent = SemanticEmbeddingEngine.hasBundledModelAsset(context),
            sentinelStatus = sentinel.statusLabel(detected.delegatePreference)
        )
    }

    val disclosureStore = remember(context) { AccessibilityDisclosureStore(context) }
    var hasAccessibilityConsent by remember {
        mutableStateOf(disclosureStore.hasAcceptedAccessibilityDisclosure())
    }
    var showAccessibilityDisclosure by remember { mutableStateOf(false) }
    var pendingContinueSetupAfterDisclosure by remember { mutableStateOf(false) }
    var showPrivacySheet by remember { mutableStateOf(false) }

    var readiness by remember { mutableStateOf(ReadinessSnapshot()) }
    var autoSetupActive by remember { mutableStateOf(false) }
    var showAdvancedSheet by remember { mutableStateOf(false) }
    var profilePendingDelete by remember { mutableStateOf<AdaptiveMacroProfile?>(null) }

    var pendingStartAfterProjection by remember { mutableStateOf(false) }
    var pendingLaunchPackage by remember { mutableStateOf<String?>(null) }
    var pendingMinimizeAfterOverlay by remember { mutableStateOf(false) }
    var pendingProfileIdForOverlay by remember { mutableStateOf<String?>(null) }

    var profiles by remember { mutableStateOf<List<AdaptiveMacroProfile>>(emptyList()) }
    var activeRoute by remember { mutableStateOf<ActiveRoute>(ActiveRoute.Dashboard) }
    var compiledSummaryProfile by remember { mutableStateOf<AdaptiveMacroProfile?>(null) }

    val refreshHolder = remember {
        object {
            var job: Job? = null
        }
    }

    val showMessage: (String) -> Unit = { message ->
        scope.launch {
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(message)
        }
    }

    val launchOverlayAndMoveToGame: (String?, String?, Boolean) -> Unit = { profileId, launchPkg, minimize ->
        if (!launchPkg.isNullOrBlank()) {
            launchTargetApp(context, launchPkg) {
                if (minimize) {
                    activity?.moveTaskToBack(true)
                } else {
                    showMessage("Overlay started; open $launchPkg manually.")
                }
            }
        } else if (minimize) {
            activity?.moveTaskToBack(true)
        }
        if (profileId != null) {
            MacroOrchestratorService.requestStartExecution(profileId)
        }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            if (pendingStartAfterProjection) {
                pendingStartAfterProjection = false
                val targetPkg = pendingLaunchPackage
                val profileId = pendingProfileIdForOverlay
                val minimize = pendingMinimizeAfterOverlay
                pendingLaunchPackage = null
                pendingProfileIdForOverlay = null
                pendingMinimizeAfterOverlay = false

                MacroOrchestratorService.startCaptureAndOverlay(
                    context = context,
                    resultCode = result.resultCode,
                    projectionData = result.data!!,
                    profileId = profileId
                )
                if (!targetPkg.isNullOrBlank()) {
                    launchTargetApp(context, targetPkg) {
                        if (minimize) {
                            activity?.moveTaskToBack(true)
                        } else {
                            showMessage("Overlay active; open $targetPkg to begin.")
                        }
                    }
                } else if (minimize) {
                    activity?.moveTaskToBack(true)
                }
            }
        } else {
            pendingStartAfterProjection = false
            pendingLaunchPackage = null
            pendingProfileIdForOverlay = null
            pendingMinimizeAfterOverlay = false
            showMessage("Screen capture cancelled. Tap New Recording when ready.")
        }
    }

    val requestScreenCaptureAndStart: (String?, String?, Boolean) -> Unit = { profileId, launchPkg, minimize ->
        pendingStartAfterProjection = true
        pendingProfileIdForOverlay = profileId
        pendingLaunchPackage = launchPkg
        pendingMinimizeAfterOverlay = minimize
        val projectionManager = context.getSystemService(MediaProjectionManager::class.java)
        mediaProjectionLauncher.launch(projectionManager.createScreenCaptureIntent())
    }

    val isBackendReadyFor: (ReadinessSnapshot, InputDriverMode) -> Boolean = { snap, mode ->
        when (mode) {
            InputDriverMode.ACCESSIBILITY_DEFAULT ->
                isAccessibilityConnected || snap.isAccessibilitySystemEnabled
            InputDriverMode.SHIZUKU_PRO ->
                ProInputPlatform.SUPPORTS_PRO_DRIVER ||
                    isAccessibilityConnected ||
                    snap.isAccessibilitySystemEnabled
        }
    }

    val countMissingSteps: (ReadinessSnapshot) -> Int = { snap ->
        var missing = 0
        if (!snap.hasNotificationPermission) missing++
        if (!snap.hasOverlayPermission) missing++
        if (!isBackendReadyFor(snap, engineState.inputDriverMode)) missing++
        missing
    }

    lateinit var runNextSetupStep: (ReadinessSnapshot) -> Unit

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        val notifGranted = granted || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
        val updated = readiness.copy(hasNotificationPermission = notifGranted)
        readiness = updated
        if (autoSetupActive) {
            if (notifGranted) {
                runNextSetupStep(updated)
            } else {
                autoSetupActive = false
                showMessage("Notification permission helps keep background vision capture alive.")
            }
        }
    }

    val openOverlaySettings: () -> Unit = {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
            )
        }.onFailure {
            showMessage("Unable to open Overlay Settings.")
        }
    }

    val openAccessibilitySettingsDirect: () -> Unit = {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            showMessage("Unable to open Accessibility Settings.")
        }
    }

    val requestAccessibilitySettingsWithDisclosure: (Boolean) -> Unit = { fromAutoSetup ->
        if (disclosureStore.hasAcceptedAccessibilityDisclosure()) {
            hasAccessibilityConsent = true
            if (fromAutoSetup) {
                showMessage("Enable Adaptive Macro in Accessibility settings, then return.")
            }
            openAccessibilitySettingsDirect()
        } else {
            pendingContinueSetupAfterDisclosure = fromAutoSetup
            showAccessibilityDisclosure = true
        }
    }

    runNextSetupStep = { snap ->
        when {
            !snap.hasNotificationPermission && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> {
                notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            !snap.hasOverlayPermission -> {
                showMessage("Grant 'Display over other apps', then return.")
                openOverlaySettings()
            }
            !isBackendReadyFor(snap, engineState.inputDriverMode) -> {
                requestAccessibilitySettingsWithDisclosure(true)
            }
            else -> {
                autoSetupActive = false
                requestScreenCaptureAndStart(
                    pendingProfileIdForOverlay,
                    pendingLaunchPackage,
                    pendingMinimizeAfterOverlay
                )
            }
        }
    }

    val refreshReadinessAndProfiles: () -> Unit = {
        refreshHolder.job?.cancel()
        refreshHolder.job = scope.launch {
            coroutineScope {
                val snapshotDeferred = async(Dispatchers.IO) { readReadinessSnapshot(context) }
                val profilesDeferred = async { repository.listProfiles() }
                val newSnapshot = snapshotDeferred.await()
                val loadedProfiles = profilesDeferred.await()

                readiness = newSnapshot
                profiles = loadedProfiles

                if (autoSetupActive) {
                    val missing = countMissingSteps(newSnapshot)
                    autoSetupActive = false
                    if (missing == 0) {
                        requestScreenCaptureAndStart(
                            pendingProfileIdForOverlay,
                            pendingLaunchPackage,
                            pendingMinimizeAfterOverlay
                        )
                    } else {
                        showMessage("$missing permission step${if (missing == 1) "" else "s"} remaining.")
                    }
                }
            }
        }
    }

    DisposableEffect(Unit) {
        val statusObserver = ProInputPlatform.observeStatus(
            onPermissionResult = { requestCode, granted ->
                if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                    scope.launch(Dispatchers.Main) {
                        readiness = readiness.copy(shizukuPermissionGranted = granted)
                    }
                }
            },
            onBinderStateChanged = { alive ->
                if (alive) {
                    scope.launch(Dispatchers.IO) {
                        val granted = checkShizukuPermission()
                        withContext(Dispatchers.Main) {
                            readiness = readiness.copy(
                                shizukuBinderAlive = true,
                                shizukuPermissionGranted = granted
                            )
                        }
                    }
                } else {
                    scope.launch(Dispatchers.Main) {
                        readiness = readiness.copy(
                            shizukuBinderAlive = false,
                            shizukuPermissionGranted = false
                        )
                    }
                }
            }
        )
        onDispose {
            runCatching { statusObserver.close() }
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasAccessibilityConsent = disclosureStore.hasAcceptedAccessibilityDisclosure()
        refreshReadinessAndProfiles()
    }

    // Automatically enter Session Review only when the service genuinely holds recorded taps.
    LaunchedEffect(engineState.mode, recordedSession.size, reviewIntentSignal) {
        if (engineState.mode == MacroEngineMode.REVIEWING && recordedSession.isNotEmpty()) {
            compiledSummaryProfile = null
            activeRoute = ActiveRoute.SessionReview
        }
    }

    // Load compiled profile summary & refresh dashboard list as soon as compilation finishes.
    LaunchedEffect(engineState.compileProgress.completedProfileId) {
        val completedId = engineState.compileProgress.completedProfileId
        if (!completedId.isNullOrBlank()) {
            val loaded = repository.loadProfile(completedId)
            profiles = repository.listProfiles()
            if (loaded != null && activeRoute == ActiveRoute.SessionReview) {
                compiledSummaryProfile = loaded
            }
        }
    }

    val isAccessibilityReady = isAccessibilityConnected || readiness.isAccessibilitySystemEnabled
    val missingSteps = countMissingSteps(readiness)
    val allCorePermissionsReady = missingSteps == 0

    val startOverlayFlow: (String?, String?, Boolean) -> Unit = { profileId, targetPkg, minimizeApp ->
        if (!allCorePermissionsReady) {
            pendingProfileIdForOverlay = profileId
            pendingLaunchPackage = targetPkg
            pendingMinimizeAfterOverlay = minimizeApp
            autoSetupActive = true
            runNextSetupStep(readiness)
        } else if (engineState.isCapturing) {
            launchOverlayAndMoveToGame(profileId, targetPkg, minimizeApp)
        } else {
            requestScreenCaptureAndStart(profileId, targetPkg, minimizeApp)
        }
    }

    when (val route = activeRoute) {
        ActiveRoute.SessionReview -> {
            val targetPkg = engineState.recordingTargetPackage
            val targetAppLabel = remember(targetPkg) { resolveAppLabel(context, targetPkg) }
            SessionReviewScreen(
                interactions = recordedSession,
                mode = engineState.mode,
                compileProgress = engineState.compileProgress,
                compiledProfile = compiledSummaryProfile,
                targetPackage = targetPkg,
                targetAppLabel = targetAppLabel,
                tier2ModelLoaded = if (engineState.isCapturing) {
                    engineState.tier2ModelLoaded
                } else {
                    localHardwareSummary.tier2AssetPresent
                },
                watchdogMessage = engineState.watchdogMessage,
                onRemoveInteraction = { MacroOrchestratorService.removeRecordedInteraction(it) },
                onMoveInteraction = { from, to -> MacroOrchestratorService.moveRecordedInteraction(from, to) },
                onRenameInteraction = { id, label -> MacroOrchestratorService.renameRecordedInteraction(id, label) },
                onAnalyzeAndCompile = { name ->
                    compiledSummaryProfile = null
                    MacroOrchestratorService.requestCompileAndSave(
                        profileName = name,
                        targetPackage = targetPkg,
                        preserveOrder = true
                    )
                },
                onDiscardAndBack = {
                    MacroOrchestratorService.discardRecordedSession()
                    compiledSummaryProfile = null
                    activeRoute = ActiveRoute.Dashboard
                },
                onPlayCompiledProfile = { compiled ->
                    MacroOrchestratorService.clearCompletedCompileFlag()
                    compiledSummaryProfile = null
                    activeRoute = ActiveRoute.Dashboard
                    startOverlayFlow(
                        compiled.profileId,
                        compiled.targetPackage.takeIf { it.isNotBlank() },
                        true
                    )
                },
                onDoneCompiled = {
                    MacroOrchestratorService.clearCompletedCompileFlag()
                    compiledSummaryProfile = null
                    activeRoute = ActiveRoute.Dashboard
                    refreshReadinessAndProfiles()
                }
            )
        }

        is ActiveRoute.InspectProfile -> {
            val targetProfile = profiles.firstOrNull { it.profileId == route.profileId }
            if (targetProfile == null) {
                LaunchedEffect(route.profileId) {
                    activeRoute = ActiveRoute.Dashboard
                }
            } else {
                val appLabel = remember(targetProfile.targetPackage) {
                    resolveAppLabel(context, targetProfile.targetPackage)
                }
                ProfileInspectScreen(
                    profile = targetProfile,
                    appLabel = appLabel,
                    repository = repository,
                    onBack = { activeRoute = ActiveRoute.Dashboard },
                    onSaveProfile = { updated ->
                        scope.launch {
                            repository.saveProfile(updated)
                            profiles = repository.listProfiles()
                            activeRoute = ActiveRoute.Dashboard
                            showMessage("Saved \"${updated.name}\"")
                        }
                    },
                    onLaunchOverlay = { selected ->
                        activeRoute = ActiveRoute.Dashboard
                        startOverlayFlow(
                            selected.profileId,
                            selected.targetPackage.takeIf { it.isNotBlank() },
                            true
                        )
                    }
                )
            }
        }

        ActiveRoute.Dashboard -> {
            Scaffold(
                modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
                containerColor = MaterialTheme.colorScheme.background,
                snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
                topBar = {
                    TopAppBar(
                        title = {
                            Column {
                                Text(
                                    text = "Adaptive Macro",
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Record → Analyze & Compile → Play",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        actions = {
                            IconButton(onClick = { showPrivacySheet = true }) {
                                Icon(
                                    imageVector = Icons.Rounded.Shield,
                                    contentDescription = "Privacy, disclosures and data controls"
                                )
                            }
                            IconButton(onClick = refreshReadinessAndProfiles) {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Refresh dashboard"
                                )
                            }
                            if (ProInputPlatform.SUPPORTS_PRO_DRIVER) {
                                IconButton(onClick = { showAdvancedSheet = true }) {
                                    BadgedBox(
                                        badge = {
                                            if (missingSteps > 0) {
                                                Badge { Text(missingSteps.toString()) }
                                            }
                                        }
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.Tune,
                                            contentDescription = "Input driver settings"
                                        )
                                    }
                                }
                            }
                        },
                        scrollBehavior = scrollBehavior,
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = MaterialTheme.colorScheme.background,
                            scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer
                        )
                    )
                }
            ) { innerPadding ->
                val layoutDirection = LocalLayoutDirection.current
                val listContentPadding = PaddingValues(
                    start = innerPadding.calculateStartPadding(layoutDirection) + AdaptiveSpacing.md,
                    top = innerPadding.calculateTopPadding() + AdaptiveSpacing.xs,
                    end = innerPadding.calculateEndPadding(layoutDirection) + AdaptiveSpacing.md,
                    bottom = innerPadding.calculateBottomPadding() + AdaptiveSpacing.lg
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxSize()
                        .consumeWindowInsets(innerPadding),
                    contentPadding = listContentPadding,
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.md)
                ) {
                    item(key = "hardware_ai_status") {
                        HardwareAiStatusCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = MAX_CONTENT_WIDTH),
                            engineState = engineState,
                            fallbackSummary = localHardwareSummary
                        )
                    }

                    item(key = "permission_checklist") {
                        PermissionChecklistCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = MAX_CONTENT_WIDTH),
                            readiness = readiness,
                            isAccessibilityReady = isAccessibilityReady,
                            isAccessibilityConnected = isAccessibilityConnected,
                            inputDriverMode = engineState.inputDriverMode,
                            onOpenAccessibility = {
                                requestAccessibilitySettingsWithDisclosure(false)
                            },
                            onOpenOverlay = openOverlaySettings,
                            onRequestNotifications = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }
                            }
                        )
                    }

                    item(key = "primary_new_recording_cta") {
                        NewRecordingActionCard(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = MAX_CONTENT_WIDTH),
                            engineState = engineState,
                            recordedCount = recordedSession.size,
                            missingSteps = missingSteps,
                            onNewRecordingClick = {
                                startOverlayFlow(null, null, true)
                            },
                            onResumeReviewClick = {
                                compiledSummaryProfile = null
                                activeRoute = ActiveRoute.SessionReview
                            },
                            onStopOverlayClick = {
                                MacroOrchestratorService.stopService(context)
                            }
                        )
                    }

                    item(key = "saved_profiles_header") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .widthIn(max = MAX_CONTENT_WIDTH)
                                .padding(top = AdaptiveSpacing.xxs),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Saved Profiles (${profiles.size})",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.semantics { heading() }
                            )
                            Text(
                                text = if (ProInputPlatform.SUPPORTS_PRO_DRIVER &&
                                    engineState.inputDriverMode == InputDriverMode.SHIZUKU_PRO
                                ) {
                                    "Shizuku Input"
                                } else {
                                    "Accessibility Input"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (profiles.isEmpty()) {
                        item(key = "empty_profiles") {
                            EmptyProfilesWorkflowCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = MAX_CONTENT_WIDTH)
                            )
                        }
                    } else {
                        items(
                            items = profiles,
                            key = { it.profileId }
                        ) { profile ->
                            val appLabel = remember(profile.targetPackage) {
                                resolveAppLabel(context, profile.targetPackage)
                            }
                            SavedProfileCard(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .widthIn(max = MAX_CONTENT_WIDTH),
                                profile = profile,
                                appLabel = appLabel,
                                onLaunchOverlayClick = {
                                    startOverlayFlow(
                                        profile.profileId,
                                        profile.targetPackage.takeIf { it.isNotBlank() },
                                        true
                                    )
                                },
                                onInspectClick = {
                                    activeRoute = ActiveRoute.InspectProfile(profile.profileId)
                                },
                                onDeleteClick = {
                                    profilePendingDelete = profile
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    profilePendingDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { profilePendingDelete = null },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.DeleteOutline,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error
                )
            },
            title = { Text("Delete \"${target.name}\"?") },
            text = {
                Text("This permanently deletes saved screen states, anchor templates, and Tier 2 embeddings for this profile.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        profilePendingDelete = null
                        scope.launch {
                            repository.deleteProfile(target.profileId)
                            profiles = repository.listProfiles()
                            showMessage("Deleted ${target.name}")
                        }
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    )
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { profilePendingDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (ProInputPlatform.SUPPORTS_PRO_DRIVER && showAdvancedSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAdvancedSheet = false },
            sheetState = sheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            InputDriverAdvancedSheet(
                readiness = readiness,
                selectedDriverMode = engineState.inputDriverMode,
                onSelectDriverMode = { mode ->
                    MacroOrchestratorService.setInputDriverMode(mode)
                    if (mode == InputDriverMode.SHIZUKU_PRO) {
                        scope.launch(Dispatchers.IO) {
                            val alive = checkShizukuBinderAlive()
                            val granted = checkShizukuPermission()
                            withContext(Dispatchers.Main) {
                                readiness = readiness.copy(
                                    shizukuBinderAlive = alive,
                                    shizukuPermissionGranted = granted
                                )
                            }
                        }
                    }
                },
                onRequestShizukuPermission = {
                    val requested = ProInputPlatform.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                    if (!requested) {
                        showMessage("Shizuku is not running.")
                    }
                },
                onClose = { showAdvancedSheet = false }
            )
        }
    }

    if (showAccessibilityDisclosure) {
        AccessibilityProminentDisclosureDialog(
            onAcceptAndOpenSettings = {
                disclosureStore.recordAccessibilityDisclosureAccepted()
                hasAccessibilityConsent = true
                showAccessibilityDisclosure = false
                if (pendingContinueSetupAfterDisclosure) {
                    showMessage("Enable Adaptive Macro in Accessibility settings, then return.")
                }
                pendingContinueSetupAfterDisclosure = false
                openAccessibilitySettingsDirect()
            },
            onDecline = {
                showAccessibilityDisclosure = false
                pendingContinueSetupAfterDisclosure = false
                if (autoSetupActive) {
                    autoSetupActive = false
                    pendingProfileIdForOverlay = null
                    pendingLaunchPackage = null
                    pendingMinimizeAfterOverlay = false
                }
                showMessage("Accessibility consent declined. Review Privacy & Safety details anytime.")
            }
        )
    }

    if (showPrivacySheet) {
        val privacySheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showPrivacySheet = false },
            sheetState = privacySheetState,
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        ) {
            PrivacyAndSafetySheet(
                hasAcceptedDisclosure = hasAccessibilityConsent,
                profileCount = profiles.size,
                isProDriverSupported = ProInputPlatform.SUPPORTS_PRO_DRIVER,
                onResetDisclosureConsent = {
                    disclosureStore.revokeAccessibilityDisclosureConsent()
                    hasAccessibilityConsent = false
                    showMessage("Accessibility disclosure consent reset.")
                },
                onDeleteAllProfiles = {
                    scope.launch {
                        val deleted = repository.deleteAllProfiles()
                        profiles = repository.listProfiles()
                        showPrivacySheet = false
                        showMessage("Deleted $deleted saved profile${if (deleted == 1) "" else "s"} and all screen patches.")
                    }
                },
                onClose = { showPrivacySheet = false }
            )
        }
    }
}

@Composable
private fun HardwareAiStatusCard(
    modifier: Modifier = Modifier,
    engineState: MacroEngineUiState,
    fallbackSummary: HardwareAiSummary
) {
    val semantics = AdaptiveMacroTheme.semanticColors
    val tierText = if (engineState.isCapturing) {
        engineState.hardwareTier
    } else {
        fallbackSummary.capabilityProfile.tier.name
    }
    val delegateText = if (engineState.isCapturing && engineState.activeDelegate != "Initializing") {
        engineState.activeDelegate
    } else {
        fallbackSummary.plannedDelegateShort
    }
    val modelLoaded = if (engineState.isCapturing) {
        engineState.tier2ModelLoaded
    } else {
        fallbackSummary.tier2AssetPresent
    }
    val sentinelText = if (engineState.isCapturing) {
        engineState.gpuSentinelStatus
    } else {
        fallbackSummary.sentinelStatus
    }

    ElevatedCard(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier.padding(AdaptiveSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Memory,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Hardware & Tier 2 AI",
                        style = MaterialTheme.typography.titleMedium
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = if (modelLoaded) semantics.successContainer else MaterialTheme.colorScheme.errorContainer
                ) {
                    Text(
                        text = if (modelLoaded) "Tier 2 Loaded" else "Model Missing",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (modelLoaded) semantics.onSuccessContainer else MaterialTheme.colorScheme.onErrorContainer,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
            ) {
                TelemetryMetricTile(
                    icon = Icons.Rounded.Memory,
                    label = "Device Tier",
                    value = tierText,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    icon = Icons.Rounded.AutoAwesome,
                    label = "LiteRT Delegate",
                    value = delegateText,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
            ) {
                TelemetryMetricTile(
                    icon = Icons.Rounded.Shield,
                    label = "GPU Sentinel",
                    value = sentinelText,
                    modifier = Modifier.weight(1f)
                )
                TelemetryMetricTile(
                    icon = Icons.Rounded.AutoAwesome,
                    label = "MobileNetV3 AI",
                    value = if (modelLoaded) {
                        if (engineState.lastTier2LatencyMs > 0L) {
                            "Loaded (${engineState.lastTier2LatencyMs}ms)"
                        } else {
                            "Loaded (1024-D)"
                        }
                    } else {
                        "Missing"
                    },
                    modifier = Modifier.weight(1f)
                )
            }
        }
    }
}

@Composable
private fun TelemetryMetricTile(
    icon: ImageVector,
    label: String,
    value: String,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun PermissionChecklistCard(
    modifier: Modifier = Modifier,
    readiness: ReadinessSnapshot,
    isAccessibilityReady: Boolean,
    isAccessibilityConnected: Boolean,
    inputDriverMode: InputDriverMode,
    onOpenAccessibility: () -> Unit,
    onOpenOverlay: () -> Unit,
    onRequestNotifications: () -> Unit
) {
    val semantics = AdaptiveMacroTheme.semanticColors
    val touchReady = isAccessibilityReady || inputDriverMode == InputDriverMode.SHIZUKU_PRO

    Card(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier.padding(AdaptiveSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
        ) {
            Text(
                text = "Permission Readiness",
                style = MaterialTheme.typography.titleMedium
            )
            CompactPermissionRow(
                icon = Icons.Rounded.AccessibilityNew,
                title = "Accessibility Service",
                subtitle = when {
                    isAccessibilityConnected -> "Connected"
                    readiness.isAccessibilitySystemEnabled -> "Enabled in Settings"
                    else -> "Tap to enable touch replay"
                },
                ready = touchReady,
                readyColor = semantics.success,
                pendingColor = semantics.warning,
                onClick = onOpenAccessibility
            )
            CompactPermissionRow(
                icon = Icons.Rounded.Layers,
                title = "Display Over Other Apps",
                subtitle = if (readiness.hasOverlayPermission) "Granted" else "Required for floating overlay",
                ready = readiness.hasOverlayPermission,
                readyColor = semantics.success,
                pendingColor = semantics.warning,
                onClick = onOpenOverlay
            )
            CompactPermissionRow(
                icon = Icons.Rounded.NotificationsActive,
                title = "Notifications",
                subtitle = if (readiness.hasNotificationPermission) "Granted" else "Keeps capture service active",
                ready = readiness.hasNotificationPermission,
                readyColor = semantics.success,
                pendingColor = semantics.warning,
                onClick = onRequestNotifications
            )
        }
    }
}

@Composable
private fun CompactPermissionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    ready: Boolean,
    readyColor: Color,
    pendingColor: Color,
    onClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 52.dp)
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = AdaptiveSpacing.sm, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = if (ready) readyColor else pendingColor,
                modifier = Modifier.size(20.dp)
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleSmall)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = if (ready) Icons.Rounded.CheckCircle else Icons.Rounded.ErrorOutline,
                contentDescription = if (ready) "Ready" else "Missing",
                tint = if (ready) readyColor else pendingColor,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@Composable
private fun NewRecordingActionCard(
    modifier: Modifier = Modifier,
    engineState: MacroEngineUiState,
    recordedCount: Int,
    missingSteps: Int,
    onNewRecordingClick: () -> Unit,
    onResumeReviewClick: () -> Unit,
    onStopOverlayClick: () -> Unit
) {
    Card(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(AdaptiveSpacing.lg),
            verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
        ) {
            Text(
                text = when {
                    engineState.isCapturing -> "Overlay Running • ${engineState.mode.toFriendlyLabel()}"
                    missingSteps > 0 -> "Complete $missingSteps Permission${if (missingSteps == 1) "" else "s"} to Start"
                    else -> "Capture New Game Workflow"
                },
                style = MaterialTheme.typography.headlineSmall
            )
            Text(
                text = if (engineState.isCapturing) {
                    "Switch to your game and tap Record on the translucent pill, then Stop & Return to compile."
                } else {
                    "Launches the compact floating pill over your screen and minimizes this window so you can open your game."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f)
            )

            Button(
                onClick = onNewRecordingClick,
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 52.dp)
            ) {
                Icon(Icons.Rounded.FiberManualRecord, contentDescription = null)
                Spacer(Modifier.width(AdaptiveSpacing.xs))
                Text(
                    text = if (missingSteps > 0) "Grant Permissions & New Recording" else "New Recording",
                    style = MaterialTheme.typography.titleSmall
                )
            }

            if (recordedCount > 0 || engineState.isCapturing) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs)
                ) {
                    if (recordedCount > 0) {
                        FilledTonalButton(
                            onClick = onResumeReviewClick,
                            shape = CircleShape,
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Rounded.RateReview, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Review ($recordedCount)")
                        }
                    }
                    if (engineState.isCapturing) {
                        FilledTonalButton(
                            onClick = onStopOverlayClick,
                            shape = CircleShape,
                            colors = ButtonDefaults.filledTonalButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                        ) {
                            Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop Overlay")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyProfilesWorkflowCard(modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow)
    ) {
        Column(
            modifier = Modifier.padding(AdaptiveSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
        ) {
            Text(
                text = "Record → Analyze & Compile → Play",
                style = MaterialTheme.typography.titleMedium
            )
            WorkflowHintRow("1", "New Recording", "Tap above to float the pill and open your game.")
            WorkflowHintRow("2", "Record & Return", "Tap Record on the pill, tap game buttons, then tap Stop & Return.")
            WorkflowHintRow("3", "Analyze & Compile", "Prune or label 64×64 anchors, extract OpenCV + Tier 2 AI, and play.")
        }
    }
}

@Composable
private fun WorkflowHintRow(num: String, title: String, subtitle: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
    ) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(CircleShape)
                .background(MaterialTheme.colorScheme.primaryContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = num,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontWeight = FontWeight.Bold
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.titleSmall)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SavedProfileCard(
    modifier: Modifier = Modifier,
    profile: AdaptiveMacroProfile,
    appLabel: String,
    onLaunchOverlayClick: () -> Unit,
    onInspectClick: () -> Unit,
    onDeleteClick: () -> Unit
) {
    val anchorCount = remember(profile) { profile.states.sumOf { it.targetAnchors.size } }
    val embCount = remember(profile) {
        profile.states.sumOf { s -> s.targetAnchors.count { it.semanticEmbedding != null } }
    }

    ElevatedCard(
        modifier = modifier,
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AdaptiveSpacing.md),
            verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
            ) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.secondaryContainer),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (profile.targetPackage.isBlank()) {
                            Icons.Rounded.TouchApp
                        } else {
                            Icons.Rounded.SportsEsports
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = profile.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = appLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "$anchorCount anchor${if (anchorCount == 1) "" else "s"} • " +
                            "${profile.states.size} state${if (profile.states.size == 1) "" else "s"} • " +
                            "$embCount T2 AI",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(AdaptiveSpacing.xs),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Button(
                    onClick = onLaunchOverlayClick,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Launch Overlay", maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                FilledTonalButton(
                    onClick = onInspectClick,
                    shape = CircleShape,
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Inspect/Edit", maxLines = 1)
                }
                IconButton(
                    onClick = onDeleteClick,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteOutline,
                        contentDescription = "Delete ${profile.name}",
                        tint = MaterialTheme.colorScheme.error
                    )
                }
            }
        }
    }
}

@Composable
private fun InputDriverAdvancedSheet(
    readiness: ReadinessSnapshot,
    selectedDriverMode: InputDriverMode,
    onSelectDriverMode: (InputDriverMode) -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onClose: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AdaptiveSpacing.md)
            .padding(bottom = AdaptiveSpacing.lg),
        verticalArrangement = Arrangement.spacedBy(AdaptiveSpacing.sm)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Input Driver Mode", style = MaterialTheme.typography.titleLarge)
            TextButton(onClick = onClose) { Text("Done") }
        }
        Text(
            text = "Accessibility is the universal default on stock phones and emulators. Shizuku Pro enables raw shell input injection.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        HorizontalDivider()
        val modes = listOf(
            InputDriverMode.ACCESSIBILITY_DEFAULT to "Standard (Accessibility)",
            InputDriverMode.SHIZUKU_PRO to "Shizuku Pro"
        )
        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
            modes.forEachIndexed { index, (mode, label) ->
                SegmentedButton(
                    selected = selectedDriverMode == mode,
                    onClick = { onSelectDriverMode(mode) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = modes.size),
                    label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
        }
        if (selectedDriverMode == InputDriverMode.SHIZUKU_PRO &&
            readiness.shizukuBinderAlive &&
            !readiness.shizukuPermissionGranted
        ) {
            FilledTonalButton(
                onClick = onRequestShizukuPermission,
                shape = CircleShape,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
            ) {
                Text("Authorize Shizuku")
            }
        }
    }
}

private fun MacroEngineMode.toFriendlyLabel(): String = when (this) {
    MacroEngineMode.IDLE -> "Idle"
    MacroEngineMode.RECORDING -> "Recording"
    MacroEngineMode.REVIEWING -> "Reviewing"
    MacroEngineMode.COMPILING -> "Compiling"
    MacroEngineMode.RUNNING -> "Playing"
    MacroEngineMode.PAUSED -> "Paused"
    MacroEngineMode.WATCHDOG_PAUSED -> "Watchdog Paused"
}

private fun resolveAppLabel(context: Context, packageName: String): String {
    if (packageName.isBlank()) return "Any foreground app"
    return runCatching {
        val pm = context.packageManager
        val appInfo = pm.getApplicationInfo(packageName, 0)
        pm.getApplicationLabel(appInfo).toString()
    }.getOrDefault(packageName)
}

private fun launchTargetApp(context: Context, packageName: String, onUnavailable: () -> Unit) {
    val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
    if (launchIntent != null) {
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(launchIntent)
    } else {
        onUnavailable()
    }
}

private fun readReadinessSnapshot(context: Context): ReadinessSnapshot {
    val shizukuAlive = checkShizukuBinderAlive()
    val shizukuGranted = if (shizukuAlive) checkShizukuPermission() else false
    return ReadinessSnapshot(
        hasOverlayPermission = Settings.canDrawOverlays(context),
        hasNotificationPermission = checkNotificationPermission(context),
        isAccessibilitySystemEnabled = isAccessibilityServiceEnabledInSystem(context),
        shizukuBinderAlive = shizukuAlive,
        shizukuPermissionGranted = shizukuGranted
    )
}

private fun isAccessibilityServiceEnabledInSystem(context: Context): Boolean {
    if (MacroAccessibilityService.isConnected.value) return true

    val expectedComponent = ComponentName(context, MacroAccessibilityService::class.java)
    val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    val enabledInManager = runCatching {
        am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            ?.any { info ->
                val serviceInfo = info.resolveInfo?.serviceInfo
                serviceInfo?.packageName == context.packageName &&
                    serviceInfo.name == MacroAccessibilityService::class.java.name
            } == true
    }.getOrDefault(false)
    if (enabledInManager) return true

    val enabledSetting = runCatching {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )
    }.getOrNull().orEmpty()

    if (enabledSetting.isBlank()) return false
    val expectedShort = expectedComponent.flattenToShortString()
    val expectedFull = expectedComponent.flattenToString()
    return enabledSetting.split(':').any { entry ->
        val trimmed = entry.trim()
        trimmed.equals(expectedShort, ignoreCase = true) ||
            trimmed.equals(expectedFull, ignoreCase = true) ||
            ComponentName.unflattenFromString(trimmed) == expectedComponent
    }
}

private fun checkNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

private fun checkShizukuBinderAlive(): Boolean = ProInputPlatform.isBinderAlive()

private fun checkShizukuPermission(): Boolean = ProInputPlatform.isPermissionGranted()

@Preview(name = "Dashboard Dark", uiMode = Configuration.UI_MODE_NIGHT_YES, showBackground = true)
@Composable
private fun HardwareStatusPreview() {
    AdaptiveMacroTheme(darkTheme = true, dynamicColor = false) {
        HardwareAiStatusCard(
            modifier = Modifier.padding(16.dp),
            engineState = MacroEngineUiState(
                isCapturing = true,
                hardwareTier = "EMULATOR_X86",
                activeDelegate = "XNNPACK_CPU",
                tier2ModelLoaded = true,
                gpuSentinelStatus = "CPU-Locked (Standby)"
            ),
            fallbackSummary = HardwareAiSummary(
                capabilityProfile = DeviceCapabilityProfile.classify(true, 4_000_000_000L, 4, listOf("x86_64")),
                plannedDelegateShort = "XNNPACK_CPU",
                tier2AssetPresent = true,
                sentinelStatus = "CPU-Locked (Standby)"
            )
        )
    }
}
