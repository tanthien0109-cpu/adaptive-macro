package com.adaptivemacro.input

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.RectF
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.util.Log
import androidx.annotation.Keep
import com.adaptivemacro.accessibility.GestureHumanizer
import com.adaptivemacro.model.ActionPayload
import com.adaptivemacro.model.GestureType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.math.roundToInt

/**
 * Shared command & device-path allowlist enforced on both the client ([ShizukuInputDriver])
 * and remote Binder host ([ShizukuShellUserService]), eliminating shell interpolation (`sh -c`).
 */
internal object ShellCommandAllowlist {
    private val DEVICE_PATH_REGEX = Regex("""^/dev/input/event\d{1,3}$""")
    private const val MAX_COORD = 32_768
    private const val MAX_SWIPE_DURATION_MS = 60_000
    const val MAX_PROCESS_OUTPUT_CHARS = 65_536

    fun isValidDevicePath(path: String?): Boolean {
        return !path.isNullOrBlank() && DEVICE_PATH_REGEX.matches(path)
    }

    fun isAllowedCommand(args: List<String>): Boolean {
        if (args.isEmpty()) return false
        return when (args[0]) {
            "input" -> when {
                args.size == 4 && args[1] == "tap" ->
                    isIntInRange(args[2], 0, MAX_COORD) && isIntInRange(args[3], 0, MAX_COORD)

                args.size == 7 && args[1] == "swipe" ->
                    isIntInRange(args[2], 0, MAX_COORD) &&
                        isIntInRange(args[3], 0, MAX_COORD) &&
                        isIntInRange(args[4], 0, MAX_COORD) &&
                        isIntInRange(args[5], 0, MAX_COORD) &&
                        isIntInRange(args[6], 1, MAX_SWIPE_DURATION_MS)

                args.size == 3 && args[1] == "keyevent" ->
                    args[2] == "4"

                else -> false
            }

            "getevent" ->
                args.size == 2 && (args[1] == "-lp" || args[1] == "-p")

            else -> false
        }
    }

    fun readBoundedOutput(process: Process, maxChars: Int = MAX_PROCESS_OUTPUT_CHARS): String {
        val sb = StringBuilder()
        BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
            val buf = CharArray(2048)
            while (sb.length < maxChars) {
                val read = reader.read(buf)
                if (read <= 0) break
                val remaining = maxChars - sb.length
                sb.append(buf, 0, minOf(read, remaining))
            }
        }
        return sb.toString()
    }

    private fun isIntInRange(token: String, min: Int, max: Int): Boolean {
        val value = token.toIntOrNull() ?: return false
        return value in min..max
    }
}

/**
 * Privileged shell [InputDriver] powered by Shizuku (sideload flavor only, with strict
 * argument-array execution and `/dev/input/event*` allowlist validation).
 */
class ShizukuInputDriver(
    private val context: Context,
    private val scope: CoroutineScope,
    private val screenSizeProvider: () -> Pair<Int, Int>
) : InputDriver {

    override val mode: InputDriverMode = InputDriverMode.SHIZUKU_PRO

    private val _isReady = MutableStateFlow(false)
    override val isReady: StateFlow<Boolean> = _isReady.asStateFlow()

    @Volatile
    private var remoteShellBinder: IBinder? = null

    @Volatile
    private var isBindingService = false

    @Volatile
    private var recordingJob: Job? = null

    @Volatile
    private var localGetEventProcess: Process? = null

    @Volatile
    private var activeRemoteCallback: IBinder? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("shizuku_shell")
            .debuggable(false)
            .version(USER_SERVICE_VERSION)
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            remoteShellBinder = service
            isBindingService = false
            refreshReadiness()
            Log.i(TAG, "ShizukuShellUserService connected")
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            remoteShellBinder = null
            isBindingService = false
            refreshReadiness()
            Log.w(TAG, "ShizukuShellUserService disconnected")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        refreshReadiness()
        ensureUserServiceBound()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        remoteShellBinder = null
        isBindingService = false
        refreshReadiness()
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { _, grantResult ->
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                ensureUserServiceBound()
            }
            refreshReadiness()
        }

    init {
        registerShizukuListeners()
        refreshReadiness()
        ensureUserServiceBound()
    }

    fun refreshReadiness() {
        val shizukuAvailable = try {
            Shizuku.pingBinder() &&
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        val binderAlive = remoteShellBinder?.isBinderAlive == true
        _isReady.value = shizukuAvailable && binderAlive
    }

    override suspend fun dispatchGesture(
        bounds: RectF,
        payload: ActionPayload,
        screenWidth: Int,
        screenHeight: Int
    ): Boolean = withContext(Dispatchers.IO) {
        val safeW = screenWidth.coerceAtLeast(1)
        val safeH = screenHeight.coerceAtLeast(1)
        val startPt = GestureHumanizer.sampleTapPoint(bounds, payload.spatialJitterRatio)
        val startX = startPt.x.roundToInt().coerceIn(0, safeW - 1)
        val startY = startPt.y.roundToInt().coerceIn(0, safeH - 1)

        val cmdArgs = when (payload.gestureType) {
            GestureType.TAP -> {
                listOf("input", "tap", startX.toString(), startY.toString())
            }

            GestureType.LONG_PRESS -> {
                val durationMs = GestureHumanizer.sampleGestureDurationMs(payload)
                    .coerceIn(1L, 60_000L)
                listOf(
                    "input",
                    "swipe",
                    startX.toString(),
                    startY.toString(),
                    startX.toString(),
                    startY.toString(),
                    durationMs.toString()
                )
            }

            GestureType.SWIPE -> {
                val durationMs = GestureHumanizer.sampleGestureDurationMs(payload)
                    .coerceIn(1L, 60_000L)
                val target = payload.swipeTarget
                if (target != null) {
                    val endX = (target.x.coerceIn(0f, 1f) * safeW).roundToInt().coerceIn(0, safeW - 1)
                    val endY = (target.y.coerceIn(0f, 1f) * safeH).roundToInt().coerceIn(0, safeH - 1)
                    listOf(
                        "input",
                        "swipe",
                        startX.toString(),
                        startY.toString(),
                        endX.toString(),
                        endY.toString(),
                        durationMs.toString()
                    )
                } else {
                    listOf("input", "tap", startX.toString(), startY.toString())
                }
            }
        }

        val (exitCode, _) = execCommandArgs(cmdArgs)
        exitCode == 0
    }

    override fun performBack(): Boolean {
        scope.launch(Dispatchers.IO) {
            execCommandArgs(listOf("input", "keyevent", "4"))
        }
        return true
    }

    override fun startTouchRecording(onTap: (Float, Float) -> Unit) {
        stopTouchRecording()
        ensureUserServiceBound()

        recordingJob = scope.launch(Dispatchers.IO) {
            val (screenW, screenH) = screenSizeProvider()
            val safeScreenW = screenW.coerceAtLeast(1)
            val safeScreenH = screenH.coerceAtLeast(1)

            val calibration = calibrateTouchDevice(safeScreenW, safeScreenH)

            val parser = GetEventTapParser(
                calibration = calibration,
                screenWidth = safeScreenW,
                screenHeight = safeScreenH,
                onTap = onTap
            )

            val safeDevicePath = calibration.devicePath?.takeIf { ShellCommandAllowlist.isValidDevicePath(it) }
            val binder = remoteShellBinder
            if (binder != null && binder.isBinderAlive) {
                startRemoteGetEvent(binder, safeDevicePath, parser)
            } else {
                startLocalGetEventFallback(safeDevicePath, parser)
            }
        }
    }

    override fun stopTouchRecording() {
        recordingJob?.cancel()
        recordingJob = null

        val binder = remoteShellBinder
        if (binder != null && binder.isBinderAlive) {
            try {
                val data = Parcel.obtain()
                val reply = Parcel.obtain()
                try {
                    data.writeInterfaceToken(ShizukuShellUserService.DESCRIPTOR)
                    binder.transact(ShizukuShellUserService.TX_STOP_GETEVENT, data, reply, 0)
                    reply.readException()
                } finally {
                    data.recycle()
                    reply.recycle()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Error stopping remote getevent stream", t)
            }
        }

        try {
            localGetEventProcess?.destroyForcibly()
        } catch (t: Throwable) {
            Log.w(TAG, "Error destroying local getevent process", t)
        }
        localGetEventProcess = null
        activeRemoteCallback = null
    }

    override fun release() {
        stopTouchRecording()
        unregisterShizukuListeners()
        try {
            if (Shizuku.pingBinder()) {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Error unbinding Shizuku user service", t)
        }
        remoteShellBinder = null
        _isReady.value = false
    }

    private fun registerShizukuListeners() {
        try {
            Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
            Shizuku.addBinderDeadListener(binderDeadListener)
            Shizuku.addRequestPermissionResultListener(permissionResultListener)
        } catch (t: Throwable) {
            Log.w(TAG, "Shizuku listeners unavailable", t)
        }
    }

    private fun unregisterShizukuListeners() {
        try {
            Shizuku.removeBinderReceivedListener(binderReceivedListener)
            Shizuku.removeBinderDeadListener(binderDeadListener)
            Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        } catch (_: Throwable) {
        }
    }

    private fun ensureUserServiceBound() {
        if (remoteShellBinder?.isBinderAlive == true || isBindingService) return
        try {
            if (!Shizuku.pingBinder()) return
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) return
            isBindingService = true
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (t: Throwable) {
            isBindingService = false
            Log.w(TAG, "Failed to bind ShizukuShellUserService", t)
        }
    }

    private fun execCommandArgs(args: List<String>): Pair<Int, String> {
        if (!ShellCommandAllowlist.isAllowedCommand(args)) {
            Log.w(TAG, "Rejected disallowed command args")
            return -1 to ""
        }
        val binder = remoteShellBinder
        if (binder != null && binder.isBinderAlive) {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                data.writeInterfaceToken(ShizukuShellUserService.DESCRIPTOR)
                data.writeStringList(args)
                binder.transact(ShizukuShellUserService.TX_EXEC_ONCE, data, reply, 0)
                reply.readException()
                val exitCode = reply.readInt()
                val output = reply.readString() ?: ""
                return exitCode to output
            } catch (t: Throwable) {
                Log.w(TAG, "Remote Shizuku exec failed; trying direct fallback", t)
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
        return execLocalProcessArgs(args)
    }

    private fun execLocalProcessArgs(args: List<String>): Pair<Int, String> {
        if (!ShellCommandAllowlist.isAllowedCommand(args)) return -1 to ""
        var process: Process? = null
        return try {
            process = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val output = ShellCommandAllowlist.readBoundedOutput(process)
            val exitCode = process.waitFor()
            exitCode to output
        } catch (t: Throwable) {
            Log.w(TAG, "Local direct command unavailable for ${args.firstOrNull()}", t)
            -1 to ""
        } finally {
            try {
                process?.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
    }

    private fun startRemoteGetEvent(
        binder: IBinder,
        devicePath: String?,
        parser: GetEventTapParser
    ) {
        val lineReceiver = object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int
            ): Boolean {
                if (code == TX_ON_EVENT_LINE) {
                    data.enforceInterface(CALLBACK_DESCRIPTOR)
                    val line = data.readString()
                    if (!line.isNullOrBlank()) {
                        parser.processLine(line)
                    }
                    return true
                }
                return super.onTransact(code, data, reply, flags)
            }
        }
        activeRemoteCallback = lineReceiver

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuShellUserService.DESCRIPTOR)
            data.writeString(devicePath)
            data.writeStrongBinder(lineReceiver)
            binder.transact(ShizukuShellUserService.TX_START_GETEVENT, data, reply, 0)
            reply.readException()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to start remote getevent stream", t)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private suspend fun CoroutineScope.startLocalGetEventFallback(
        devicePath: String?,
        parser: GetEventTapParser
    ) {
        if (devicePath != null && !ShellCommandAllowlist.isValidDevicePath(devicePath)) {
            Log.w(TAG, "Rejected invalid input device path")
            return
        }
        var process: Process? = null
        try {
            val cmdArgs = buildList {
                add("getevent")
                add("-l")
                if (!devicePath.isNullOrBlank()) {
                    add(devicePath)
                }
            }
            process = ProcessBuilder(cmdArgs)
                .redirectErrorStream(true)
                .start()
            localGetEventProcess = process
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (isActive) {
                    val line = reader.readLine() ?: break
                    parser.processLine(line)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Local getevent stream unavailable (requires Shizuku or permissive shell)", t)
        } finally {
            try {
                process?.destroyForcibly()
            } catch (_: Throwable) {
            }
            if (localGetEventProcess === process) {
                localGetEventProcess = null
            }
        }
    }

    private fun calibrateTouchDevice(screenWidth: Int, screenHeight: Int): TouchCalibration {
        val (exitCode, output) = execCommandArgs(listOf("getevent", "-lp"))
        val fallbackOutput = if (exitCode != 0 || output.isBlank()) {
            execCommandArgs(listOf("getevent", "-p")).second
        } else {
            output
        }
        return parseCalibrationOutput(fallbackOutput, screenWidth, screenHeight)
    }

    private fun parseCalibrationOutput(
        output: String,
        screenWidth: Int,
        screenHeight: Int
    ): TouchCalibration {
        var currentDevice: String? = null
        var currentMinX: Int? = null
        var currentMaxX: Int? = null
        var currentMinY: Int? = null
        var currentMaxY: Int? = null

        var bestCalibration: TouchCalibration? = null

        fun commitDeviceIfTouchscreen() {
            val dev = currentDevice ?: return
            if (currentMaxX != null && currentMaxY != null) {
                bestCalibration = TouchCalibration(
                    devicePath = dev,
                    minX = currentMinX ?: 0,
                    maxX = currentMaxX!!,
                    minY = currentMinY ?: 0,
                    maxY = currentMaxY!!
                )
            }
        }

        val lines = output.lineSequence()
        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.startsWith("add device")) {
                if (bestCalibration == null) {
                    commitDeviceIfTouchscreen()
                }
                val pathIdx = line.indexOf("/dev/input/")
                val candidatePath = if (pathIdx >= 0) {
                    line.substring(pathIdx).trim().split(WHITESPACE_REGEX).firstOrNull()
                } else {
                    null
                }
                currentDevice = candidatePath?.takeIf { ShellCommandAllowlist.isValidDevicePath(it) }
                currentMinX = null
                currentMaxX = null
                currentMinY = null
                currentMaxY = null
                continue
            }

            val isXAxis = line.contains("ABS_MT_POSITION_X") || line.contains("0035")
            val isYAxis = line.contains("ABS_MT_POSITION_Y") || line.contains("0036")
            if (isXAxis) {
                val (minVal, maxVal) = extractMinMax(line)
                if (minVal != null) currentMinX = minVal
                if (maxVal != null) currentMaxX = maxVal
            } else if (isYAxis) {
                val (minVal, maxVal) = extractMinMax(line)
                if (minVal != null) currentMinY = minVal
                if (maxVal != null) currentMaxY = maxVal
            }
        }
        if (bestCalibration == null) {
            commitDeviceIfTouchscreen()
        }

        return bestCalibration ?: TouchCalibration(
            devicePath = null,
            minX = 0,
            maxX = (screenWidth - 1).coerceAtLeast(1),
            minY = 0,
            maxY = (screenHeight - 1).coerceAtLeast(1)
        )
    }

    private fun extractMinMax(line: String): Pair<Int?, Int?> {
        val minMatch = MIN_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val maxMatch = MAX_REGEX.find(line)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return minMatch to maxMatch
    }

    private data class TouchCalibration(
        val devicePath: String?,
        val minX: Int,
        val maxX: Int,
        val minY: Int,
        val maxY: Int
    )

    private class GetEventTapParser(
        private val calibration: TouchCalibration,
        private val screenWidth: Int,
        private val screenHeight: Int,
        private val onTap: (Float, Float) -> Unit
    ) {
        private var pendingX: Int? = null
        private var pendingY: Int? = null
        private var touchDownPending = false

        fun processLine(line: String) {
            val tokens = line.trim().split(WHITESPACE_REGEX)
            if (tokens.size < 3) return

            val offset = if (tokens[0].startsWith("/dev/")) 1 else 0
            if (tokens.size < offset + 3) return

            val code = tokens[offset + 1]
            val valueToken = tokens[offset + 2]

            when {
                code == "ABS_MT_POSITION_X" || code == "0035" -> {
                    pendingX = parseHexOrInt(valueToken)
                }

                code == "ABS_MT_POSITION_Y" || code == "0036" -> {
                    pendingY = parseHexOrInt(valueToken)
                }

                code == "BTN_TOUCH" && valueToken == "DOWN" -> {
                    touchDownPending = true
                }

                code == "ABS_MT_TRACKING_ID" -> {
                    val trackingId = valueToken.lowercase()
                    if (trackingId != "ffffffff" && trackingId != "-1") {
                        touchDownPending = true
                    }
                }

                code == "SYN_REPORT" -> {
                    if (touchDownPending) {
                        val rawAxisX = pendingX
                        val rawAxisY = pendingY
                        if (rawAxisX != null && rawAxisY != null) {
                            touchDownPending = false
                            val normX = ((rawAxisX - calibration.minX).toFloat() /
                                (calibration.maxX - calibration.minX).coerceAtLeast(1).toFloat())
                                .coerceIn(0f, 1f)
                            val normY = ((rawAxisY - calibration.minY).toFloat() /
                                (calibration.maxY - calibration.minY).coerceAtLeast(1).toFloat())
                                .coerceIn(0f, 1f)
                            onTap(normX * screenWidth, normY * screenHeight)
                        }
                    }
                }
            }
        }

        private fun parseHexOrInt(token: String): Int? {
            return token.toLongOrNull(16)?.toInt() ?: token.toIntOrNull()
        }
    }

    companion object {
        private const val TAG = "ShizukuInputDriver"
        private const val USER_SERVICE_VERSION = 2
        private const val TX_ON_EVENT_LINE = IBinder.FIRST_CALL_TRANSACTION + 1
        private const val CALLBACK_DESCRIPTOR = "com.adaptivemacro.input.IGetEventCallback"
        private val MIN_REGEX = Regex("""\bmin\s+(-?\d+)""")
        private val MAX_REGEX = Regex("""\bmax\s+(-?\d+)""")
        private val WHITESPACE_REGEX = Regex("""\s+""")
    }
}

/**
 * Remote Binder service hosted in Shizuku's privileged shell process via [Shizuku.bindUserService].
 */
@Keep
class ShizukuShellUserService : Binder() {

    private val streamLock = Any()
    private var activeGetEventProcess: Process? = null
    private var activeStreamThread: Thread? = null

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return when (code) {
            TX_EXEC_ONCE -> {
                data.enforceInterface(DESCRIPTOR)
                val args = data.createStringArrayList() ?: emptyList()
                val (exitCode, output) = runAllowedArgs(args)
                reply?.writeNoException()
                reply?.writeInt(exitCode)
                reply?.writeString(output)
                true
            }

            TX_START_GETEVENT -> {
                data.enforceInterface(DESCRIPTOR)
                val devicePath = data.readString()
                val callback = data.readStrongBinder()
                startGetEventLoop(devicePath, callback)
                reply?.writeNoException()
                true
            }

            TX_STOP_GETEVENT -> {
                data.enforceInterface(DESCRIPTOR)
                stopGetEventLoop()
                reply?.writeNoException()
                true
            }

            TX_SHIZUKU_DESTROY -> {
                stopGetEventLoop()
                reply?.writeNoException()
                true
            }

            else -> super.onTransact(code, data, reply, flags)
        }
    }

    private fun runAllowedArgs(args: List<String>): Pair<Int, String> {
        if (!ShellCommandAllowlist.isAllowedCommand(args)) {
            return -1 to "Disallowed command"
        }
        var process: Process? = null
        return try {
            process = ProcessBuilder(args)
                .redirectErrorStream(true)
                .start()
            val output = ShellCommandAllowlist.readBoundedOutput(process)
            val exitCode = process.waitFor()
            exitCode to output
        } catch (t: Throwable) {
            -1 to (t.message ?: "")
        } finally {
            try {
                process?.destroyForcibly()
            } catch (_: Throwable) {
            }
        }
    }

    private fun startGetEventLoop(devicePath: String?, callback: IBinder?) {
        stopGetEventLoop()
        if (callback == null) return
        if (devicePath != null && !ShellCommandAllowlist.isValidDevicePath(devicePath)) {
            return
        }

        synchronized(streamLock) {
            val cmdArgs = buildList {
                add("getevent")
                add("-l")
                if (!devicePath.isNullOrBlank()) {
                    add(devicePath)
                }
            }
            val process = try {
                ProcessBuilder(cmdArgs)
                    .redirectErrorStream(true)
                    .start()
            } catch (_: Throwable) {
                return
            }
            activeGetEventProcess = process

            val thread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        while (!Thread.currentThread().isInterrupted && callback.isBinderAlive) {
                            val line = reader.readLine() ?: break
                            val payload = Parcel.obtain()
                            try {
                                payload.writeInterfaceToken(CALLBACK_DESCRIPTOR)
                                payload.writeString(line)
                                callback.transact(TX_ON_EVENT_LINE, payload, null, IBinder.FLAG_ONEWAY)
                            } finally {
                                payload.recycle()
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    try {
                        process.destroyForcibly()
                    } catch (_: Throwable) {
                    }
                }
            }.apply {
                name = "ShizukuGetEventStream"
                isDaemon = true
                start()
            }
            activeStreamThread = thread
        }
    }

    private fun stopGetEventLoop() {
        synchronized(streamLock) {
            try {
                activeStreamThread?.interrupt()
            } catch (_: Throwable) {
            }
            activeStreamThread = null

            try {
                activeGetEventProcess?.destroyForcibly()
            } catch (_: Throwable) {
            }
            activeGetEventProcess = null
        }
    }

    companion object {
        const val DESCRIPTOR = "com.adaptivemacro.input.IShizukuShellUserService"
        private const val CALLBACK_DESCRIPTOR = "com.adaptivemacro.input.IGetEventCallback"
        private const val TX_ON_EVENT_LINE = IBinder.FIRST_CALL_TRANSACTION + 1

        const val TX_EXEC_ONCE = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TX_START_GETEVENT = IBinder.FIRST_CALL_TRANSACTION + 2
        const val TX_STOP_GETEVENT = IBinder.FIRST_CALL_TRANSACTION + 3
        private const val TX_SHIZUKU_DESTROY = IBinder.FIRST_CALL_TRANSACTION + 16777114
    }
}
