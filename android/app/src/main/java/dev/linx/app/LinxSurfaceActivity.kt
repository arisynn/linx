package dev.linx.app

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Point
import android.graphics.SurfaceTexture
import android.os.Bundle
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.linx.app.input.InputMode
import dev.linx.app.input.LinxTrackpadController
import dev.linx.app.input.MouseButton
import dev.linx.app.input.PointerEventOut
import dev.linx.app.input.TouchPoint
import dev.linx.app.nativebridge.LinxSurfaceBridge as X11
import dev.linx.app.runtime.LinxAudioSession
import dev.linx.app.runtime.LinxEnvironment
import dev.linx.app.runtime.LinxSessionManager
import dev.linx.app.runtime.LinxScreenShare
import dev.linx.app.runtime.MicInputMode
import dev.linx.app.terminal.TerminalInputView
import dev.linx.app.ui.TerminalScreen
import dev.linx.app.ui.theme.LinxAppearance
import dev.linx.app.ui.theme.LinxTheme
import dev.linx.app.ui.theme.LocalLinxDark
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt

class LinxSurfaceActivity : ComponentActivity() {
    companion object {
        const val EXTRA_APP_ID = "app_id"
        const val EXTRA_APP_NAME = "app_name"
        const val EXTRA_EXEC_CMD = "exec_cmd"
        const val EXTRA_PROFILE_W = "profile_w"
        const val EXTRA_PROFILE_H = "profile_h"
        const val EXTRA_SENSITIVITY = "sensitivity"
        const val EXTRA_NATURAL_SCROLL = "natural_scroll"
    }

    private lateinit var env: LinxEnvironment
    private lateinit var socketPath: String
    private var request by mutableStateOf(DisplayRequest())
    private var resumed by mutableStateOf(false)
    private var lastSyncedAndroidClip: String? = null
    private var clipboardManager: android.content.ClipboardManager? = null
    private val clipListener = android.content.ClipboardManager.OnPrimaryClipChangedListener {
        if (resumed) syncAndroidClipboardToX11()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enterImmersiveMode()
        env = LinxEnvironment(applicationContext).apply { syncBundledAssets() }
        socketPath = File(env.tmpDir, "linx_input.sock").absolutePath
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
        runCatching { clipboardManager?.addPrimaryClipChangedListener(clipListener) }
        LinxSessionManager.ensureStarted(applicationContext, env)
        request = readRequest(intent)
        launchDesktop(command = if (savedInstanceState == null) request.command else "")
        val prefs = getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)

        setContent {
            LinxTheme(LinxAppearance.read(prefs.getString(LinxAppearance.preferenceKey, null))) {
                LinxDisplay(
                    env = env, request = request, socketPath = socketPath, resumed = resumed,
                    onRotate = { requestedOrientation = it },
                    onSpeedChange = { prefs.edit().putFloat("sensitivity", it).apply() },
                    onRestart = { launchDesktop(request.command, restart = true) },
                    onOpenUrl = { url ->
                        if (env.isFirefoxInstalled()) {
                            val escaped = url.replace("'", "'\\''")
                            launchDesktop("/usr/bin/linx-firefox --new-tab '$escaped'")
                        }
                    },
                    onOpenTab = { tab ->
                        startActivity(Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra(MainActivity.EXTRA_OPEN_TAB, tab)
                        })
                        finish()
                    },
                    onExit = { finish() },
                    onSyncClipboard = { syncAndroidClipboardToX11() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val old = request
        request = readRequest(intent)
        if (request != old || request.command.contains(" --new-tab ")) launchDesktop(request.command)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        LinxAudioSession.ensureStarted(applicationContext, env)
        enterImmersiveMode()
        window.decorView.post { syncAndroidClipboardToX11() }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) syncAndroidClipboardToX11()
    }

    override fun onPause() {
        resumed = false
        X11.releaseButtons(socketPath)
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { clipboardManager?.removePrimaryClipChangedListener(clipListener) }
        X11.nativeReleaseFb()
        super.onDestroy()
    }

    private fun syncAndroidClipboardToX11() {
        runCatching {
            val clip = clipboardManager?.primaryClip ?: return
            if (clip.itemCount <= 0) return
            val text = clip.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
            if (text.isEmpty() || text.length > 65536 || text == lastSyncedAndroidClip) return
            lastSyncedAndroidClip = text
            val dst = File(env.tmpDir, "linx_clipboard.txt")
            val tmp = File(env.tmpDir, ".linx_clipboard.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(dst)) dst.writeText(text)
            X11.syncClipboard(socketPath)
        }
    }

    private fun readRequest(intent: Intent) = DisplayRequest(
        label = intent.getStringExtra(EXTRA_APP_NAME) ?: "Desktop",
        command = intent.getStringExtra(EXTRA_EXEC_CMD).orEmpty(),
        width = intent.getIntExtra(EXTRA_PROFILE_W, 1600).coerceIn(480, 2048),
        height = intent.getIntExtra(EXTRA_PROFILE_H, 720).coerceIn(480, 2048),
        sensitivity = intent.getFloatExtra(EXTRA_SENSITIVITY, 1.35f),
        naturalScroll = intent.getBooleanExtra(EXTRA_NATURAL_SCROLL, true)
    )

    private fun launchDesktop(command: String, restart: Boolean = false) {
        if (!env.isRootfsInstalled() || !env.isX11Installed()) return
        val start = if (restart) "linx-ctl x11 restart" else "linx-x11-start"
        val script = buildString {
            append("$start ${request.width} ${request.height}")
            if (command.isNotBlank() && !command.startsWith("builtin:")) {
                append(" || exit \$?; DISPLAY=:0 nohup $command >/tmp/linx_app.log 2>&1 &")
            }
        }
        env.runLinuxCommandAsync(script)
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}

private data class DisplayRequest(
    val label: String = "Desktop",
    val command: String = "",
    val width: Int = 1600,
    val height: Int = 720,
    val sensitivity: Float = 1.35f,
    val naturalScroll: Boolean = true
)

private val MouseButton.xButton: Int
    get() = when (this) {
        MouseButton.LEFT -> 1
        MouseButton.MIDDLE -> 2
        MouseButton.RIGHT -> 3
    }

private class X11Pointer(private val socket: String) {
    private var wheelX = 0f
    private var wheelY = 0f
    private var zoom = 0f

    fun clearScroll() {
        wheelX = 0f
        wheelY = 0f
        zoom = 0f
    }

    fun dispatch(events: List<PointerEventOut>, latched: Boolean) {
        for (event in events) {
            when (event) {
                is PointerEventOut.Move -> move(event.x, event.y)
                is PointerEventOut.Click -> {
                    move(event.x, event.y)
                    if (!latched || event.button != MouseButton.LEFT) X11.sendClick(socket, event.button.xButton)
                }
                is PointerEventOut.ButtonDown -> {
                    move(event.x, event.y)
                    if (!latched) X11.sendButtonDown(socket, event.button.xButton)
                }
                is PointerEventOut.ButtonUp -> if (!latched) X11.sendButtonUp(socket, event.button.xButton)
                is PointerEventOut.Scroll -> {
                    wheelX += event.dx
                    wheelY += event.dy
                    wheelX = ticks(wheelX, 28f, 6, 7) { X11.sendClick(socket, it) }
                    wheelY = ticks(wheelY, 24f, 4, 5) { X11.sendClick(socket, it) }
                }
                is PointerEventOut.PinchZoom -> {
                    zoom += event.delta
                    zoom = ticks(zoom, 0.34f, '+'.code, '-'.code) { X11.sendKeySym(socket, it, 2) }
                }
            }
        }
    }

    fun move(x: Float, y: Float) = X11.sendMove(socket, x.roundToInt(), y.roundToInt())

    private fun ticks(value: Float, threshold: Float, positive: Int, negative: Int, send: (Int) -> Unit): Float {
        val count = (abs(value) / threshold).toInt().coerceAtMost(12)
        repeat(count) { send(if (value > 0) positive else negative) }
        return value - count * if (value > 0) threshold else -threshold
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun LinxDisplay(
    env: LinxEnvironment,
    request: DisplayRequest,
    socketPath: String,
    resumed: Boolean,
    onRotate: (Int) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onRestart: () -> Unit,
    onOpenUrl: (String) -> Unit,
    onOpenTab: (Int) -> Unit,
    onExit: () -> Unit,
    onSyncClipboard: () -> Unit
) {
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val dark = LocalLinxDark.current
    val pointer = remember(socketPath) { X11Pointer(socketPath) }
    val prefs = remember(context) { context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE) }
    var directTouch by rememberSaveable { mutableStateOf(prefs.getBoolean("direct_touch", false)) }
    val shareUrl by LinxScreenShare.url.collectAsState()
    val audioState by LinxAudioSession.state.collectAsState()
    var sharingSheet by rememberSaveable { mutableStateOf(false) }
    var audioSheet by rememberSaveable { mutableStateOf(false) }
    var sharingError by remember { mutableStateOf<String?>(null) }
    var installingTerminal by remember { mutableStateOf(false) }
    var terminalInstallError by remember { mutableStateOf<String?>(null) }
    var shareStarting by remember { mutableStateOf(false) }
    var linkCopied by remember { mutableStateOf(false) }
    val trackpad = remember { LinxTrackpadController() }
    var surface by remember { mutableStateOf<Surface?>(null) }
    var ime by remember { mutableStateOf<TerminalInputView?>(null) }
    var hold by remember { mutableStateOf<Job?>(null) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    var controls by rememberSaveable { mutableStateOf(false) }
    var terminalSplit by rememberSaveable { mutableStateOf(false) }
    var holdLatched by remember { mutableStateOf(false) }
    var speed by remember(request.sensitivity) { mutableFloatStateOf(request.sensitivity) }
    var keyboardRequested by remember { mutableStateOf(false) }
    var ctrl by remember { mutableStateOf(false) }
    var alt by remember { mutableStateOf(false) }
    var startupExpired by remember { mutableStateOf(false) }
    var restartCount by remember { mutableIntStateOf(0) }
    var canvas by remember { mutableStateOf(IntSize.Zero) }
    var windowCount by remember { mutableIntStateOf(0) }

    val isReady = canvas.width > 0 && canvas.height > 0
    val landscape = remember(config.orientation, config.screenWidthDp, config.screenHeightDp) {
        @Suppress("DEPRECATION")
        val physicalSize = Point().also { context.getSystemService(WindowManager::class.java)?.defaultDisplay?.getRealSize(it) }
        if (physicalSize.x == 0) config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        else physicalSize.x > physicalSize.y
    }
    val profileLong = maxOf(request.width, request.height)
    val profileShort = minOf(request.width, request.height)
    val canvasW = canvas.width.takeIf { it > 0 } ?: profileLong.coerceAtLeast(1200)
    val canvasH = canvas.height.takeIf { it > 0 } ?: profileLong.coerceAtLeast(1200)
    val width = ((if (landscape) profileLong else profileShort).coerceAtMost(canvasW) / 8) * 8
    val height = if (size.width > 0 && size.height > 0) {
        ((width * size.height.toFloat() / size.width).roundToInt() / 8 * 8).coerceIn(320, canvasH)
    } else {
        (if (landscape) profileShort else profileLong).coerceAtMost(canvasH)
    }
    val crop by rememberUpdatedState(IntSize(width, height))
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    var wasImeVisible by remember { mutableStateOf(false) }

    fun sendKey(keysym: Int, required: Int = 0) {
        X11.sendKeySym(socketPath, keysym, required or (if (ctrl) 2 else 0) or (if (alt) 4 else 0))
        ctrl = false
        alt = false
    }

    fun sendText(text: String) {
        when (text) {
            "\u001B[A", "\u001BOA" -> sendKey(0xff52)
            "\u001B[B", "\u001BOB" -> sendKey(0xff54)
            "\u001B[C", "\u001BOC" -> sendKey(0xff53)
            "\u001B[D", "\u001BOD" -> sendKey(0xff51)
            "\u001B[H", "\u001BOH" -> sendKey(0xff50)
            "\u001B[F", "\u001BOF" -> sendKey(0xff57)
            "\u001B[5~" -> sendKey(0xff55)
            "\u001B[6~" -> sendKey(0xff56)
            "\u001B[3~" -> sendKey(0xffff)
            "\u001B[Z" -> sendKey(0xff09, 1)
            else -> text.forEach {
                when (it) {
                    '\r', '\n' -> sendKey(0xff0d)
                    '\t' -> sendKey(0xff09)
                    '\b', '\u007f' -> sendKey(0xff08)
                    '\u001b' -> sendKey(0xff1b)
                    in '\u0001'..'\u001a' -> sendKey('a'.code + it.code - 1, 2)
                    in ' '..'~' -> sendKey(it.code)
                }
            }
        }
    }

    fun releasePointer() {
        hold?.cancel()
        trackpad.onCancel()
        holdLatched = false
        pointer.clearScroll()
        X11.releaseButtons(socketPath)
    }

    val fbPath = remember(env) { File(env.tmpDir, "fb/Xvfb_screen0").absolutePath }
    val cursorPath = remember(env) { File(env.tmpDir, "linx_cursor.bin").absolutePath }
    val socketFile = remember(socketPath) { File(socketPath) }
    LaunchedEffect(surface, resumed) {
        val screen = surface ?: return@LaunchedEffect
        if (!resumed) return@LaunchedEffect
        val manifest = File(env.tmpDir, "linx_windows.txt")
        var frame = 0
        while (isActive && screen.isValid) {
            val dimensions = crop
            val result = withContext(Dispatchers.Default) {
                if (socketFile.exists()) X11.nativeBlitXwdToSurface(fbPath, cursorPath, screen, dimensions.width, dimensions.height) else 0
            }
            if (result != 0) {
                canvas = IntSize(result ushr 16, result and 0xffff)
            } else {
                canvas = IntSize.Zero
            }
            if (frame++ % 15 == 0) {
                windowCount = withContext(Dispatchers.IO) {
                    if (result == 0) 0 else runCatching { manifest.useLines { it.count() } }.getOrDefault(0)
                }
            }
            delay(if (result == 0) 85 else 16)
        }
    }

    LaunchedEffect(resumed) {
        if (!resumed) {
            releasePointer()
            return@LaunchedEffect
        }
        val handoff = File(env.tmpDir, "linx_handoff_url.txt")
        val nativeAction = File(env.tmpDir, "linx_desktop_action")
        fun readRequest(file: File): String {
            if (!file.isFile) return ""
            val value = runCatching { file.readText().trim() }.getOrDefault("")
            return if (file.delete()) value else ""
        }
        while (isActive) {
            val (url, destination) = withContext(Dispatchers.IO) {
                readRequest(handoff) to readRequest(nativeAction)
            }
            if (url.isNotBlank()) onOpenUrl(url)
            when (destination) {
                "terminal" -> { onOpenTab(1); break }
                "install_terminal" -> if (!installingTerminal) {
                    terminalInstallError = null
                    installingTerminal = true
                    scope.launch {
                        try {
                            val installedTerminal = withContext(Dispatchers.IO) {
                                runCatching {
                                    val install = env.runLinuxCommandAsync("pkg install -y xterm ttf-dejavu")
                                        ?: return@runCatching false
                                    install.inputStream.bufferedReader().useLines { lines -> lines.forEach { } }
                                    install.waitFor() == 0 &&
                                        File(env.rootfsDir, "usr/bin/xterm").canExecute()
                                }.getOrDefault(false)
                            }
                            if (installedTerminal) env.runLinuxCommandAsync("DISPLAY=:0 nohup linx-x11-terminal >/tmp/linx_terminal.log 2>&1 &")
                            else terminalInstallError = "The X11 terminal package could not be downloaded. Check the network and try from the desktop shortcut again."
                        } finally {
                            installingTerminal = false
                        }
                    }
                }
                "files" -> { onOpenTab(2); break }
                "settings" -> { onOpenTab(3); break }
            }
            delay(120)
        }
    }

    LaunchedEffect(width, height, isReady, resumed) {
        releasePointer()
        trackpad.updateSurfaceSize(width.toFloat(), height.toFloat())
        if (isReady && resumed) {
            X11.setViewport(socketPath, width, height)
            LinxScreenShare.updateViewport(width, height)
            pointer.move(trackpad.cursorX, trackpad.cursorY)
        }
    }
    LaunchedEffect(directTouch) {
        releasePointer()
        trackpad.mode = if (directTouch) InputMode.DIRECT_TOUCH else InputMode.TRACKPAD
    }
    LaunchedEffect(size, width, height, speed, request.naturalScroll, density.density) {
        trackpad.motionScaleX = width.toFloat() / size.width.coerceAtLeast(1)
        trackpad.motionScaleY = height.toFloat() / size.height.coerceAtLeast(1)
        trackpad.touchScale = density.density
        trackpad.sensitivity = speed
        trackpad.naturalScroll = request.naturalScroll
    }
    LaunchedEffect(isReady, resumed, request.command) {
        if (isReady && resumed && request.command == "/usr/bin/linx-firefox") X11.focusBrowser(socketPath)
    }
    LaunchedEffect(isReady, resumed, dark) {
        if (isReady && resumed) X11.setTheme(socketPath, !dark)
    }
    LaunchedEffect(isReady, restartCount) {
        startupExpired = false
        if (!isReady) {
            delay(4500L)
            startupExpired = true
        }
    }
    LaunchedEffect(ime, ctrl, alt) {
        ime?.onTextInput = ::sendText
        ime?.onRawBytes = { bytes -> sendText(bytes.decodeToString()) }
        ime?.isCtrlActive = { ctrl }
        ime?.isAltActive = { alt }
    }
    LaunchedEffect(ime, keyboardRequested, terminalSplit) {
        if (keyboardRequested) {
            delay(60L)
            ime?.showKeyboard()
        } else if (!terminalSplit) {
            ime?.hideKeyboard()
        }
    }
    LaunchedEffect(imeVisible) {
        if (!imeVisible && wasImeVisible) keyboardRequested = false
        wasImeVisible = imeVisible
    }
    BackHandler(enabled = sharingSheet || controls || keyboardRequested || terminalSplit) {
        when {
            sharingSheet -> sharingSheet = false
            controls -> controls = false
            keyboardRequested -> keyboardRequested = false
            else -> terminalSplit = false
        }
    }

    fun output(events: List<PointerEventOut>) {
        if (events.isEmpty()) return
        if (events.any { it is PointerEventOut.Click && it.button == MouseButton.RIGHT }) {
            onSyncClipboard()
        }
        pointer.dispatch(events, holdLatched)
        if (events.any { it is PointerEventOut.ButtonDown || it is PointerEventOut.Click && it.button != MouseButton.LEFT }) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        }
    }

    val display: @Composable (Modifier) -> Unit = { modifier ->
        Box(modifier.onSizeChanged { size = it }) {
            AndroidView(factory = { TerminalInputView(it).also { view -> ime = view } }, modifier = Modifier.size(1.dp))
            AndroidView(
                factory = { context ->
                    TextureView(context).apply {
                        isOpaque = true
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                                surface?.release()
                                surface = Surface(texture)
                            }
                            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
                            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
                            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                                surface?.release()
                                surface = null
                                return true
                            }
                        }
                    }
                },
                modifier = Modifier.fillMaxSize()
            )
            if (isReady) {
                Box(Modifier.fillMaxSize().pointerInteropFilter { event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            controls = false
                            pointer.clearScroll()
                            output(trackpad.onDown(event.points(), event.eventTime))
                            hold = scope.launch {
                                delay(LinxTrackpadController.HOLD_DURATION_MS)
                                output(trackpad.onHoldTimeout(SystemClock.uptimeMillis()))
                            }
                        }
                        MotionEvent.ACTION_POINTER_DOWN -> {
                            hold?.cancel()
                            output(trackpad.onDown(event.points(), event.eventTime))
                        }
                        MotionEvent.ACTION_MOVE -> output(trackpad.onMove(event.points()))
                        MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                            hold?.cancel()
                            output(trackpad.onUp(event.points(event.actionIndex), event.eventTime))
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            hold?.cancel()
                            output(trackpad.onCancel())
                        }
                    }
                    true
                })
            } else {
                val installed = env.isX11Installed() && env.isRootfsInstalled()
                Surface(
                    modifier = Modifier.align(Alignment.Center).padding(22.dp).widthIn(max = 380.dp),
                    shape = MaterialTheme.shapes.extraLarge,
                    tonalElevation = 4.dp
                ) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(Icons.Rounded.DesktopWindows, null, tint = MaterialTheme.colorScheme.primary)
                        Text(if (installed && !startupExpired) "Opening Linux desktop" else "Linux desktop", style = MaterialTheme.typography.titleLarge)
                        Text(when {
                            !installed -> "Import the Arch Linux ARM64 runtime and X11 bundle in Settings."
                            startupExpired -> "The display is taking longer to start. Retry or check the runtime in Settings."
                            else -> "Starting X11 for ${request.label}."
                        })
                        if (installed && !startupExpired) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (!installed || startupExpired) {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (installed) Button(onClick = { restartCount++; onRestart() }) { Text("Retry") }
                                OutlinedButton(onClick = { onOpenTab(3) }) { Text("Settings") }
                            }
                        }
                    }
                }
            }

        }
    }

    fun toggleKeyboard() {
        controls = false
        keyboardRequested = terminalSplit || !(keyboardRequested || imeVisible)
        terminalSplit = false
    }

    fun toggleHold() {
        val next = !holdLatched
        pointer.move(trackpad.cursorX, trackpad.cursorY)
        if (next) X11.sendButtonDown(socketPath, 1) else X11.sendButtonUp(socketPath, 1)
        holdLatched = next
    }

    fun rightClick() {
        if (holdLatched) toggleHold()
        onSyncClipboard()
        pointer.move(trackpad.cursorX, trackpad.cursorY)
        X11.sendClick(socketPath, 3)
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        if (terminalSplit && landscape) {
            Row(Modifier.fillMaxWidth().weight(1f)) {
                display(Modifier.weight(0.57f).fillMaxHeight())
                VerticalDivider()
                Box(Modifier.weight(0.43f)) { SplitTerminal(env, onOpenUrl) }
            }
        } else if (terminalSplit) {
            display(Modifier.fillMaxWidth().weight(0.55f))
            HorizontalDivider()
            Box(Modifier.weight(0.45f)) { SplitTerminal(env, onOpenUrl) }
        } else {
            display(Modifier.fillMaxWidth().weight(1f))
        }
        if (isReady) {
            HorizontalDivider()
            Surface(color = MaterialTheme.colorScheme.surface) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(1.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = ::toggleKeyboard,
                        modifier = Modifier.weight(1f).heightIn(min = 46.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        val showing = keyboardRequested || imeVisible
                        Icon(if (showing) Icons.Rounded.KeyboardHide else Icons.Rounded.Keyboard, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (showing) "Hide keys" else "Keyboard", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    IconButton(onClick = ::rightClick) {
                        Icon(Icons.Rounded.Mouse, "Right click")
                    }
                    IconButton(onClick = ::toggleHold) {
                        Icon(
                            if (holdLatched) Icons.Rounded.Lock else Icons.Rounded.PanTool,
                            if (holdLatched) "Release left button" else "Hold left button",
                            tint = if (holdLatched) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = { audioSheet = true }) {
                        val micMode = audioState.micInputMode
                        Icon(
                            when (micMode) {
                                MicInputMode.PHONE_MIC -> Icons.Rounded.Mic
                                MicInputMode.SYSTEM_AUDIO -> Icons.Rounded.MusicNote
                                MicInputMode.MIXED -> Icons.Rounded.GraphicEq
                            },
                            "Audio & Mic source: ${micMode.label}",
                            tint = if (micMode != MicInputMode.PHONE_MIC) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = {
                        sharingError = null
                        linkCopied = false
                        sharingSheet = true
                    }) {
                        Icon(
                            if (shareUrl != null) Icons.Rounded.CastConnected else Icons.Rounded.Cast,
                            if (shareUrl != null) "Desktop sharing is active" else "Share desktop",
                            tint = if (shareUrl != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                    IconButton(onClick = { controls = true }) {
                        Icon(Icons.Rounded.Tune, "Display controls")
                    }
                }
            }
        }
        if (keyboardRequested && !terminalSplit) {
            Surface(tonalElevation = 2.dp) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    AssistChip(onClick = { sendKey(0xff1b) }, label = { Text("Esc") })
                    AssistChip(onClick = { sendKey(0xff09) }, label = { Text("Tab") })
                    FilterChip(selected = ctrl, onClick = { ctrl = !ctrl }, label = { Text("Ctrl") })
                    FilterChip(selected = alt, onClick = { alt = !alt }, label = { Text("Alt") })
                    listOf("←" to 0xff51, "↑" to 0xff52, "↓" to 0xff54, "→" to 0xff53).forEach { (label, key) ->
                        AssistChip(onClick = { sendKey(key) }, label = { Text(label) })
                    }
                    AssistChip(onClick = { sendText(clipboard.getText()?.text.orEmpty()) }, label = { Text("Paste") })
                    IconButton(onClick = { keyboardRequested = false }) { Icon(Icons.Rounded.KeyboardHide, "Hide keyboard") }
                }
            }
        }
    }

    if (installingTerminal || terminalInstallError != null) {
        AlertDialog(
            onDismissRequest = { if (!installingTerminal) terminalInstallError = null },
            title = { Text("X11 Terminal") },
            text = {
                if (installingTerminal) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Installing the Linux terminal.")
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                } else Text(terminalInstallError.orEmpty())
            },
            confirmButton = {
                if (!installingTerminal) TextButton(onClick = { terminalInstallError = null }) { Text("Close") }
            }
        )
    }

    if (audioSheet) {
        ModalBottomSheet(onDismissRequest = { audioSheet = false }) {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 22.dp, end = 22.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Sumber Mikrofon & Musik", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "Pilih suara apa yang masuk saat mikrofon dibuka di Telegram atau aplikasi Linux (berubah langsung tanpa restart):",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                MicInputMode.entries.forEach { mode ->
                    val selected = audioState.micInputMode == mode
                    Surface(
                        onClick = { LinxAudioSession.setMicInputMode(mode) },
                        shape = MaterialTheme.shapes.large,
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                when (mode) {
                                    MicInputMode.PHONE_MIC -> Icons.Rounded.Mic
                                    MicInputMode.SYSTEM_AUDIO -> Icons.Rounded.MusicNote
                                    MicInputMode.MIXED -> Icons.Rounded.GraphicEq
                                },
                                contentDescription = null,
                                tint = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Column(Modifier.weight(1f)) {
                                Text(
                                    mode.label,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    mode.subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            RadioButton(selected = selected, onClick = { LinxAudioSession.setMicInputMode(mode) })
                        }
                    }
                }
                HorizontalDivider()
                FilledTonalButton(
                    onClick = {
                        audioSheet = false
                        scope.launch(Dispatchers.IO) {
                            env.runLinuxCommandAsync("DISPLAY=:0 nohup /usr/bin/linx-music >/tmp/linx_music.log 2>&1 &")
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Rounded.LibraryMusic, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Buka Linx Music (Lagu HP / Local Storage)")
                }
            }
        }
    }

    if (sharingSheet) {
        ModalBottomSheet(onDismissRequest = { sharingSheet = false }) {
            Column(
                Modifier.fillMaxWidth().navigationBarsPadding().padding(start = 22.dp, end = 22.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Share Linux desktop", style = MaterialTheme.typography.headlineMedium)
                val link = shareUrl
                if (link != null) {
                    Text("Add this link to an OBS Browser Source on the same local network.")
                    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh, shape = MaterialTheme.shapes.medium) {
                        Text(link, Modifier.fillMaxWidth().padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { clipboard.setText(AnnotatedString(link)); linkCopied = true }) {
                            Text(if (linkCopied) "Copied" else "Copy link")
                        }
                        OutlinedButton(onClick = { LinxScreenShare.stop(); linkCopied = false }) { Text("Stop sharing") }
                    }
                } else {
                    Text("Send the Linux display and cursor as live video to another device on your Wi-Fi or Ethernet.")
                    sharingError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(
                        enabled = isReady && !shareStarting,
                        onClick = {
                            shareStarting = true
                            scope.launch {
                                sharingError = withContext(Dispatchers.IO) { LinxScreenShare.start(context, env, width, height) }
                                shareStarting = false
                            }
                        }
                    ) { Text(if (shareStarting) "Starting" else "Start sharing") }
                }
            }
        }
    }

    if (controls) {
        ModalBottomSheet(onDismissRequest = { controls = false }) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Display controls", style = MaterialTheme.typography.headlineMedium)
                Text("${width} × ${height}  ·  $windowCount Linux windows", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    OutlinedButton(
                        onClick = { pointer.move(trackpad.cursorX, trackpad.cursorY); X11.sendClick(socketPath, 1); controls = false },
                        enabled = !holdLatched,
                        modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)
                    ) { Text("Left click") }
                    OutlinedButton(
                        onClick = { pointer.move(trackpad.cursorX, trackpad.cursorY); X11.sendClick(socketPath, 3); controls = false },
                        modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)
                    ) { Text("Right click") }
                    OutlinedButton(
                        onClick = { pointer.move(trackpad.cursorX, trackpad.cursorY); X11.sendClick(socketPath, 2); controls = false },
                        modifier = Modifier.weight(1f), contentPadding = PaddingValues(4.dp)
                    ) { Text("Middle click") }
                }
                Text("Sumber Mikrofon", style = MaterialTheme.typography.titleMedium)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MicInputMode.entries.forEach { mode ->
                        FilterChip(
                            selected = audioState.micInputMode == mode,
                            onClick = { LinxAudioSession.setMicInputMode(mode) },
                            label = { Text(mode.label) }
                        )
                    }
                }
                Text("Input mode", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = !directTouch,
                        onClick = { directTouch = false; prefs.edit().putBoolean("direct_touch", false).apply() },
                        label = { Text("Trackpad") }
                    )
                    FilterChip(
                        selected = directTouch,
                        onClick = { directTouch = true; prefs.edit().putBoolean("direct_touch", true).apply() },
                        label = { Text("Touch") }
                    )
                }
                Text(
                    if (directTouch) "Tap where you want to click. Touch and hold for a context menu."
                    else "Slide to move the pointer. Tap with two fingers for a context menu.",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text("Pointer speed  ${"%.2f".format(speed)}×", style = MaterialTheme.typography.titleMedium)
                Slider(
                    value = speed, onValueChange = { speed = it }, valueRange = 0.6f..2.6f,
                    onValueChangeFinished = { onSpeedChange(speed) }
                )
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = {
                        controls = false
                        X11.openDesktopSettings(socketPath)
                    }, modifier = Modifier.weight(1f)) { Text("Desktop settings") }
                    OutlinedButton(onClick = {
                        keyboardRequested = false
                        ime?.hideKeyboard()
                        terminalSplit = !terminalSplit
                        controls = false
                    }, modifier = Modifier.weight(1f)) { Text(if (terminalSplit) "Hide terminal" else "Split terminal") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { X11.toggleDesktop(socketPath); controls = false }, modifier = Modifier.weight(1f)) { Text("Desktop") }
                    TextButton(onClick = { X11.toggleMenu(socketPath); controls = false }, modifier = Modifier.weight(1f)) { Text("Apps") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = {
                        onRotate(if (landscape) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE)
                        controls = false
                    }, modifier = Modifier.weight(1f)) { Text("Rotate") }
                    TextButton(onClick = {
                        onRotate(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED)
                        controls = false
                    }, modifier = Modifier.weight(1f)) { Text("Auto rotate") }
                    TextButton(onClick = onExit, modifier = Modifier.weight(1f)) { Text("Linx home") }
                }
            }
        }
    }
}

@Composable
private fun SplitTerminal(env: LinxEnvironment, onOpenUrl: (String) -> Unit) {
    val context = LocalContext.current
    val snapshot by LinxSessionManager.terminalSnap.collectAsState()
    val running by LinxSessionManager.shellRunning.collectAsState()
    val label by LinxSessionManager.shellLabel.collectAsState()
    TerminalScreen(
        snapshot = snapshot,
        isRunning = running,
        shellLabel = label,
        onSendInput = { LinxSessionManager.writeInput(it) },
        onPasteText = { LinxSessionManager.pasteText(it) },
        onSendRawBytes = { LinxSessionManager.writeRawBytes(it) },
        onResize = { rows, cols -> LinxSessionManager.resize(rows, cols) },
        onClear = { LinxSessionManager.clearTerminal() },
        onRestart = { LinxSessionManager.startOrRestartShell(context.applicationContext, env) },
        onCopyAll = { LinxSessionManager.copyAllText() },
        onExtractUrls = { LinxSessionManager.extractUrls() },
        onOpenUrl = onOpenUrl
    )
}

private fun MotionEvent.points(skip: Int = -1): List<TouchPoint> = buildList {
    for (i in 0 until pointerCount) {
        if (i != skip) add(TouchPoint(getPointerId(i), getX(i), getY(i)))
    }
}
