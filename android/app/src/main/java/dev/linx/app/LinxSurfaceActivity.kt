package dev.linx.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.KeyboardHide
import androidx.compose.material.icons.rounded.Mouse
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.ScreenRotation
import androidx.compose.material.icons.rounded.Splitscreen
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.linx.app.input.InputMode
import dev.linx.app.input.LinxTrackpadController
import dev.linx.app.input.MouseButton
import dev.linx.app.input.PointerEventOut
import dev.linx.app.input.TouchPoint
import dev.linx.app.nativebridge.LinxAudioBridge
import dev.linx.app.nativebridge.LinxSurfaceBridge
import dev.linx.app.runtime.LinxAppEntry
import dev.linx.app.runtime.LinxEnvironment
import dev.linx.app.runtime.LinxSessionManager
import dev.linx.app.terminal.TerminalInputView
import dev.linx.app.ui.DesktopHomeLayer
import dev.linx.app.ui.DesktopTopPanel
import dev.linx.app.ui.DesktopWhiskerMenu
import dev.linx.app.ui.TerminalScreen
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LinxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.roundToInt

data class X11WindowInfo(
    val id: Int,
    val active: Boolean,
    val title: String
)

/**
 * Linx Native Desktop Shell (XFCE-inspired, Zero-Bloat).
 * - Hardware TextureView + ARM64 NEON dirty-hash JNI blitter (60fps active, 0% CPU idle).
 * - Slim XFCE-style Top Panel (Whisker App Menu, live window taskbar, Split X11, Split Terminal, Show Desktop, Clock/Battery).
 * - Native Linx Desktop Home (Nebula wallpaper, desktop app icons, bottom dock).
 * - In-app 2-window X11 Split Screen (Top/Bottom Portrait, Left/Right Landscape) + Display/Terminal Split Screen.
 * - Keyboard-aware auto-resize + Draggable Right-Edge Sidekick Handle.
 */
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

    private var currentExecCmd: String = ""
    private var currentProfileW: Int = 1600
    private var currentProfileH: Int = 720
    private val foregroundLaunchTick = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableImmersiveFullscreen()

        val env = LinxEnvironment(applicationContext).apply { syncBundledAssets() }
        LinxSessionManager.ensureStarted(applicationContext, env)
        LinxAudioBridge.nativeStartAudioServer(File(env.tmpDir, "linx_audio.sock").absolutePath)
        LinxAudioBridge.nativeStartMicServer(File(env.tmpDir, "linx_mic.sock").absolutePath)
        val appName = intent.getStringExtra(EXTRA_APP_NAME) ?: "Desktop"
        currentExecCmd = intent.getStringExtra(EXTRA_EXEC_CMD) ?: ""
        currentProfileW = intent.getIntExtra(EXTRA_PROFILE_W, 1600)
        currentProfileH = intent.getIntExtra(EXTRA_PROFILE_H, 720)
        val sensitivity = intent.getFloatExtra(EXTRA_SENSITIVITY, 1.35f)
        val naturalScroll = intent.getBooleanExtra(EXTRA_NATURAL_SCROLL, true)
        val fbPath = File(env.tmpDir, "fb/Xvfb_screen0").absolutePath
        val inputSockPath = File(env.tmpDir, "linx_input.sock").absolutePath
        val windowsFile = File(env.tmpDir, "linx_windows.txt")

        if (savedInstanceState == null) {
            startOrEnsureX11App(env, currentExecCmd, forceRestartX11 = false)
        }

        setContent {
            LinxTheme {
                LinxSurfaceScreen(
                    env = env,
                    activeAppName = appName,
                    isExpectingWindow = currentExecCmd.isNotBlank() && !currentExecCmd.startsWith("builtin:"),
                    foregroundLaunchTick = foregroundLaunchTick.intValue,
                    fbPath = fbPath,
                    inputSockPath = inputSockPath,
                    windowsFile = windowsFile,
                    handoffFile = File(env.tmpDir, "linx_handoff_url.txt"),
                    profileW = currentProfileW,
                    profileH = currentProfileH,
                    initialSensitivity = sensitivity,
                    initialNaturalScroll = naturalScroll,
                    onLaunchLinuxCmd = { cmd ->
                        startOrEnsureX11App(env, cmd, forceRestartX11 = false)
                    },
                    onRestartX11App = {
                        startOrEnsureX11App(env, currentExecCmd, forceRestartX11 = true)
                    },
                    onGoHome = { finish() },
                    onOpenMainTab = { tabIndex ->
                        val intent = Intent(this, MainActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP
                            putExtra(MainActivity.EXTRA_OPEN_TAB, tabIndex)
                        }
                        startActivity(intent)
                        finish()
                    }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newCmd = intent.getStringExtra(EXTRA_EXEC_CMD) ?: ""
        val newW = intent.getIntExtra(EXTRA_PROFILE_W, currentProfileW)
        val newH = intent.getIntExtra(EXTRA_PROFILE_H, currentProfileH)
        if (newCmd != currentExecCmd || newW != currentProfileW || newH != currentProfileH) {
            currentExecCmd = newCmd
            currentProfileW = newW
            currentProfileH = newH
            val env = LinxEnvironment(applicationContext)
            startOrEnsureX11App(env, currentExecCmd, forceRestartX11 = false)
            if (newCmd.isNotBlank() && !newCmd.startsWith("builtin:")) {
                foregroundLaunchTick.intValue++
            }
        }
    }

    private fun startOrEnsureX11App(env: LinxEnvironment, execCmd: String, forceRestartX11: Boolean) {
        if (!env.isRootfsInstalled() || !env.isX11Installed()) return
        val script = buildString {
            if (forceRestartX11) {
                append("linx-ctl x11 restart $currentProfileW $currentProfileH; ")
            } else {
                append("linx-x11-start $currentProfileW $currentProfileH; ")
            }
            if (execCmd.isNotBlank() && !execCmd.startsWith("builtin:")) {
                append("DISPLAY=:0 nohup $execCmd >/tmp/linx_app.log 2>&1 &")
            }
        }
        env.runLinuxCommandAsync(script)
    }

    override fun onResume() {
        super.onResume()
        enableImmersiveFullscreen()
        val env = LinxEnvironment(applicationContext)
        val sock = File(env.tmpDir, "linx_input.sock").absolutePath
        LinxSurfaceBridge.focusWindow(sock, 0)
    }

    override fun onDestroy() {
        super.onDestroy()
        LinxSurfaceBridge.nativeReleaseFb()
    }

    private fun enableImmersiveFullscreen() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }
}

@OptIn(ExperimentalComposeUiApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun LinxSurfaceScreen(
    env: LinxEnvironment,
    activeAppName: String,
    isExpectingWindow: Boolean,
    foregroundLaunchTick: Int,
    fbPath: String,
    inputSockPath: String,
    windowsFile: File,
    handoffFile: File,
    profileW: Int,
    profileH: Int,
    initialSensitivity: Float,
    initialNaturalScroll: Boolean,
    onLaunchLinuxCmd: (String) -> Unit,
    onRestartX11App: () -> Unit,
    onGoHome: () -> Unit,
    onOpenMainTab: (Int) -> Unit
) {
    val context = LocalContext.current
    val configuration = LocalConfiguration.current
    val density = LocalDensity.current
    val clipboard = LocalClipboardManager.current
    val haptics = LocalHapticFeedback.current

    // Check ACTUAL physical phone display orientation (never falsely flips Portrait -> Landscape when keyboard or HyperOS split screen shrinks height!)
    val physLandscape = remember(configuration.orientation, configuration.screenWidthDp, configuration.screenHeightDp) {
        isPhysicalScreenLandscape(context)
    }

    var orientationLock by rememberSaveable { mutableIntStateOf(0) } // 0=Auto, 1=Portrait, 2=Landscape
    LaunchedEffect(orientationLock) {
        val act = context as? Activity ?: return@LaunchedEffect
        act.requestedOrientation = when (orientationLock) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    val controller = remember {
        LinxTrackpadController(
            sensitivity = initialSensitivity,
            naturalScroll = initialNaturalScroll
        )
    }

    var renderSurfaceRef by remember { mutableStateOf<Surface?>(null) }
    var x11InputViewRef by remember { mutableStateOf<TerminalInputView?>(null) }

    var x11Active by remember { mutableStateOf(false) }
    var canvasMaxW by remember { mutableIntStateOf(maxOf(profileW, profileH).coerceIn(1200, 2048)) }
    var canvasMaxH by remember { mutableIntStateOf(maxOf(profileW, profileH).coerceIn(1200, 2048)) }
    val shortTarget = remember(profileW, profileH) { minOf(profileW, profileH).coerceIn(480, 1080) }

    var viewWidth by remember { mutableFloatStateOf(0f) }
    var viewHeight by remember { mutableFloatStateOf(0f) }

    // Keyboard-aware & HyperOS-split-safe Viewport:
    // Width stays locked to physical Portrait (720px) or Landscape (1600px) so text size NEVER jumps or flips!
    val vpW: Int
    val vpH: Int
    if (viewWidth > 64f && viewHeight > 64f) {
        val maxEdge = minOf(canvasMaxW, canvasMaxH).coerceAtLeast(1200)
        if (physLandscape) {
            val baseW = minOf(maxOf(profileW, profileH), canvasMaxW).coerceIn(720, maxEdge)
            val w = (baseW / 8) * 8
            val h = (((w * (viewHeight / viewWidth)).roundToInt() / 8) * 8).coerceIn(320, canvasMaxH)
            vpW = w
            vpH = h
        } else {
            val w = ((shortTarget / 8) * 8).coerceIn(480, canvasMaxW)
            val h = (((w * (viewHeight / viewWidth)).roundToInt() / 8) * 8).coerceIn(320, canvasMaxH)
            vpW = w
            vpH = h
        }
    } else {
        vpW = if (physLandscape) maxOf(profileW, profileH).coerceAtMost(canvasMaxW) else shortTarget.coerceAtMost(canvasMaxW)
        vpH = if (physLandscape) shortTarget.coerceAtMost(canvasMaxH) else maxOf(profileW, profileH).coerceAtMost(canvasMaxH)
    }
    val vpWRef = remember { mutableIntStateOf(vpW) }
    val vpHRef = remember { mutableIntStateOf(vpH) }
    vpWRef.intValue = vpW
    vpHRef.intValue = vpH

    // Always pure native Laptop Trackpad mode on Linx Desktop (never touchscreen jump!)
    val inputMode = InputMode.TRACKPAD
    var trackpadSens by remember { mutableFloatStateOf(initialSensitivity) }
    var cursorX by remember { mutableFloatStateOf(vpW / 2f) }
    var cursorY by remember { mutableFloatStateOf(vpH / 2f) }
    var isDragging by remember { mutableStateOf(false) }

    // XFCE-Style Native Linx Desktop Shell state
    var discoveredApps by remember { mutableStateOf(env.discoverApps()) }
    var showTopPanel by rememberSaveable { mutableStateOf(true) }
    var showDesktopHome by rememberSaveable { mutableStateOf(!isExpectingWindow) }
    var whiskerOpen by remember { mutableStateOf(false) }
    var whiskerSplitPrompt by remember { mutableStateOf(false) }
    var x11SplitMode by rememberSaveable { mutableStateOf(false) }
    var terminalSplitMode by rememberSaveable { mutableStateOf(false) }
    var launchingAppLabel by remember { mutableStateOf(if (isExpectingWindow) activeAppName else "") }

    var showAppSwitcher by remember { mutableStateOf(false) }
    var keyboardVisible by remember { mutableStateOf(false) }
    var ctrlArmed by remember { mutableStateOf(false) }
    var altArmed by remember { mutableStateOf(false) }
    var sidekickOpen by remember { mutableStateOf(false) }
    var sidekickYFraction by rememberSaveable { mutableFloatStateOf(0.54f) }

    // Live Terminal state (for Display + Terminal Split Screen!)
    val terminalSnap by LinxSessionManager.terminalSnap.collectAsState()
    val shellRunning by LinxSessionManager.shellRunning.collectAsState()
    val shellLabel by LinxSessionManager.shellLabel.collectAsState()

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val imeActuallyOpen = imeBottomPx > 0
    var seenImeOpen by remember { mutableStateOf(false) }
    LaunchedEffect(imeActuallyOpen, terminalSplitMode) {
        if (!terminalSplitMode) {
            if (imeActuallyOpen) {
                seenImeOpen = true
                keyboardVisible = true
            } else if (seenImeOpen) {
                seenImeOpen = false
                keyboardVisible = false
            }
        }
    }

    var x11Windows by remember { mutableStateOf<List<X11WindowInfo>>(emptyList()) }
    var hudActive by remember { mutableStateOf(true) }
    var hudInteractionTick by remember { mutableIntStateOf(0) }
    var waitSeconds by remember { mutableIntStateOf(0) }

    LaunchedEffect(trackpadSens, x11Active, vpW, vpH, viewWidth, viewHeight) {
        controller.mode = InputMode.TRACKPAD
        controller.sensitivity = trackpadSens
        if (x11Active) {
            controller.updateSurfaceSize(vpW.toFloat(), vpH.toFloat())
        } else if (viewWidth > 0f && viewHeight > 0f) {
            controller.updateSurfaceSize(viewWidth, viewHeight)
        }
        cursorX = controller.cursorX
        cursorY = controller.cursorY
    }

    LaunchedEffect(foregroundLaunchTick) {
        if (foregroundLaunchTick > 0) {
            showDesktopHome = false
            whiskerOpen = false
        }
    }

    // Watch OAuth / xdg-open URL handoff live while inside Desktop (e.g. agy login in Split Terminal!)
    LaunchedEffect(handoffFile.absolutePath) {
        while (isActive) {
            if (handoffFile.exists()) {
                val url = runCatching { handoffFile.readText().trim() }.getOrDefault("")
                handoffFile.delete()
                if (url.isNotEmpty() && env.isFirefoxInstalled()) {
                    val safeUrl = url.replace("'", "'\\''")
                    showDesktopHome = false
                    whiskerOpen = false
                    launchingAppLabel = "Firefox"
                    onLaunchLinuxCmd("/usr/bin/linx-firefox --new-tab '$safeUrl'")
                }
            }
            delay(220L)
        }
    }

    // Push live Portrait/Landscape & Keyboard-shrunk viewport dimensions to linx-wm
    LaunchedEffect(vpW, vpH, x11Active, x11Windows.size) {
        if (x11Active && vpW >= 320 && vpH >= 320) {
            delay(45L)
            LinxSurfaceBridge.setViewport(inputSockPath, vpW, vpH)
        }
    }

    // Clear startup card once any window maps
    LaunchedEffect(x11Windows.size) {
        if (x11Windows.isNotEmpty() && launchingAppLabel.isNotEmpty()) {
            launchingAppLabel = ""
        }
        if (x11SplitMode && x11Windows.size >= 2) {
            LinxSurfaceBridge.setLayout(inputSockPath, 1, 0)
        }
    }

    LaunchedEffect(hudInteractionTick, showAppSwitcher, keyboardVisible, sidekickOpen, whiskerOpen, x11Active) {
        hudActive = true
        if (x11Active && !showAppSwitcher && !keyboardVisible && !sidekickOpen && !whiskerOpen) {
            delay(3600L)
            hudActive = false
        }
    }

    LaunchedEffect(launchingAppLabel, x11Windows.isEmpty()) {
        if (launchingAppLabel.isNotEmpty() && x11Windows.isEmpty()) {
            waitSeconds = 0
            while (isActive && x11Windows.isEmpty() && launchingAppLabel.isNotEmpty()) {
                delay(1000L)
                waitSeconds++
            }
        } else {
            waitSeconds = 0
        }
    }

    // 60fps X11 Framebuffer Blit Loop
    LaunchedEffect(renderSurfaceRef) {
        withContext(Dispatchers.Default) {
            var tick = 0
            while (isActive) {
                val surf = renderSurfaceRef
                if (surf != null && surf.isValid) {
                    val curW = vpWRef.intValue
                    val curH = vpHRef.intValue
                    val packed = LinxSurfaceBridge.nativeBlitXwdToSurface(fbPath, surf, curW, curH)
                    if (packed != 0) {
                        val cw = (packed ushr 16) and 0xFFFF
                        val ch = packed and 0xFFFF
                        if (!x11Active || cw != canvasMaxW || ch != canvasMaxH) {
                            x11Active = true
                            canvasMaxW = cw
                            canvasMaxH = ch
                        }
                    } else if (x11Active) {
                        x11Active = false
                    }
                }
                if (tick % 20 == 0) {
                    x11Windows = readWindowsManifest(windowsFile)
                }
                tick++
                delay(16L)
            }
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            LinxSurfaceBridge.nativeReleaseFb()
            renderSurfaceRef?.release()
            renderSurfaceRef = null
        }
    }

    fun launchGuiAppInsideDesktop(app: LinxAppEntry) {
        whiskerOpen = false
        whiskerSplitPrompt = false
        showDesktopHome = false
        launchingAppLabel = app.name
        onLaunchLinuxCmd(app.execCommand)
    }

    fun sendX11Key(keysym: Int, forceMods: Int = 0) {
        var mods = forceMods
        if (ctrlArmed) mods = mods or 2
        if (altArmed) mods = mods or 4
        LinxSurfaceBridge.sendKeySym(inputSockPath, keysym, mods)
        if (ctrlArmed || altArmed) {
            ctrlArmed = false
            altArmed = false
        }
    }

    fun dispatchTerminalSequenceToX11(seq: String) {
        when (seq) {
            "\u001B[A", "\u001BOA" -> sendX11Key(0xFF52)
            "\u001B[B", "\u001BOB" -> sendX11Key(0xFF54)
            "\u001B[C", "\u001BOC" -> sendX11Key(0xFF53)
            "\u001B[D", "\u001BOD" -> sendX11Key(0xFF51)
            "\u001B[H", "\u001BOH" -> sendX11Key(0xFF50)
            "\u001B[F", "\u001BOF" -> sendX11Key(0xFF57)
            "\u001B[5~" -> sendX11Key(0xFF55)
            "\u001B[6~" -> sendX11Key(0xFF56)
            "\u001B[3~" -> sendX11Key(0xFFFF)
            "\u001B[Z" -> sendX11Key(0xFF09, forceMods = 1)
            "\u001B" -> sendX11Key(0xFF1B)
            else -> {
                for (ch in seq) {
                    when (ch) {
                        '\r', '\n' -> sendX11Key(0xFF0D)
                        '\t' -> sendX11Key(0xFF09)
                        '\u007F', '\b' -> sendX11Key(0xFF08)
                        else -> if (ch.code in 0x20..0x7E) sendX11Key(ch.code)
                    }
                }
            }
        }
    }

    fun dispatchRawBytesToX11(bytes: ByteArray) {
        for (b in bytes) {
            val v = b.toInt() and 0xFF
            when {
                v == 0x7F || v == 0x08 -> sendX11Key(0xFF08)
                v == 0x0D || v == 0x0A -> sendX11Key(0xFF0D)
                v == 0x09 -> sendX11Key(0xFF09)
                v == 0x1B -> sendX11Key(0xFF1B)
                v in 1..26 -> sendX11Key('a'.code + (v - 1), forceMods = 2)
                v in 0x20..0x7E -> sendX11Key(v)
            }
        }
    }

    LaunchedEffect(x11InputViewRef, ctrlArmed, altArmed) {
        x11InputViewRef?.let { view ->
            view.onTextInput = { text -> dispatchTerminalSequenceToX11(text) }
            view.onRawBytes = { bytes -> dispatchRawBytesToX11(bytes) }
            view.isCtrlActive = { ctrlArmed }
            view.isAltActive = { altArmed }
            view.onConsumeOneShotModifiers = {
                ctrlArmed = false
                altArmed = false
            }
        }
    }

    LaunchedEffect(keyboardVisible, x11InputViewRef) {
        val view = x11InputViewRef ?: return@LaunchedEffect
        if (keyboardVisible) {
            delay(40L)
            view.showKeyboard()
        } else {
            view.hideKeyboard()
        }
    }

    fun mapToX11X(sx: Float): Int {
        if (inputMode == InputMode.TRACKPAD && x11Active) {
            return sx.roundToInt().coerceIn(0, vpW - 1)
        }
        val relX = sx / viewWidth.coerceAtLeast(1f)
        return (relX * vpW).roundToInt().coerceIn(0, vpW - 1)
    }

    fun mapToX11Y(sy: Float): Int {
        if (inputMode == InputMode.TRACKPAD && x11Active) {
            return sy.roundToInt().coerceIn(0, vpH - 1)
        }
        val relY = sy / viewHeight.coerceAtLeast(1f)
        return (relY * vpH).roundToInt().coerceIn(0, vpH - 1)
    }

    fun toX11Button(btn: MouseButton): Int = when (btn) {
        MouseButton.LEFT -> 1
        MouseButton.MIDDLE -> 2
        MouseButton.RIGHT -> 3
    }

    fun handlePointerOutputs(outputs: List<PointerEventOut>) {
        for (ev in outputs) {
            when (ev) {
                is PointerEventOut.Move -> {
                    cursorX = ev.x
                    cursorY = ev.y
                    if (x11Active) LinxSurfaceBridge.sendMove(inputSockPath, mapToX11X(ev.x), mapToX11Y(ev.y))
                }
                is PointerEventOut.Click -> {
                    cursorX = ev.x
                    cursorY = ev.y
                    if (x11Active) {
                        LinxSurfaceBridge.sendMove(inputSockPath, mapToX11X(ev.x), mapToX11Y(ev.y))
                        LinxSurfaceBridge.sendClick(inputSockPath, toX11Button(ev.button))
                    }
                    if (ev.button == MouseButton.RIGHT) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    }
                }
                is PointerEventOut.ButtonDown -> {
                    isDragging = true
                    if (x11Active) {
                        LinxSurfaceBridge.sendMove(inputSockPath, mapToX11X(ev.x), mapToX11Y(ev.y))
                        LinxSurfaceBridge.sendButtonDown(inputSockPath, toX11Button(ev.button))
                    }
                }
                is PointerEventOut.ButtonUp -> {
                    if (isDragging) {
                        isDragging = false
                        if (x11Active) LinxSurfaceBridge.sendButtonUp(inputSockPath, toX11Button(ev.button))
                    }
                }
                is PointerEventOut.Scroll -> {
                    if (x11Active) {
                        if (ev.dy > 3.5f) LinxSurfaceBridge.sendClick(inputSockPath, 4)
                        else if (ev.dy < -3.5f) LinxSurfaceBridge.sendClick(inputSockPath, 5)
                        if (ev.dx > 5f) LinxSurfaceBridge.sendClick(inputSockPath, 6)
                        else if (ev.dx < -5f) LinxSurfaceBridge.sendClick(inputSockPath, 7)
                    }
                }
                is PointerEventOut.PinchZoom -> {
                    if (x11Active) {
                        val key = if (ev.delta > 0f) '+'.code else '-'.code
                        LinxSurfaceBridge.sendKeySym(inputSockPath, key, 2)
                    }
                }
            }
        }
    }

    fun toggleX11Split() {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        x11SplitMode = !x11SplitMode
        if (x11SplitMode) {
            showDesktopHome = false
            LinxSurfaceBridge.setLayout(inputSockPath, 1, 0)
            if (x11Windows.size < 2) {
                discoveredApps = env.discoverApps()
                whiskerSplitPrompt = true
                whiskerOpen = true
            }
        } else {
            whiskerSplitPrompt = false
            LinxSurfaceBridge.setLayout(inputSockPath, 0, 0)
        }
    }

    val displayingDesktopHome = showDesktopHome || (x11Windows.isEmpty() && launchingAppLabel.isEmpty())

    // Root keyboard-aware Column: Top Panel + Workspace (X11 Display or Split X11+Terminal) + Shortcut Strip above Keyboard!
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070A10))
            .imePadding()
    ) {
        // XFCE-Style Top Desktop Panel
        if (showTopPanel) {
            DesktopTopPanel(
                windows = x11Windows,
                showDesktopHome = displayingDesktopHome,
                whiskerOpen = whiskerOpen,
                x11SplitMode = x11SplitMode,
                terminalSplitMode = terminalSplitMode,
                isLandscape = physLandscape,
                onToggleWhisker = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    discoveredApps = env.discoverApps()
                    whiskerSplitPrompt = false
                    whiskerOpen = !whiskerOpen
                    sidekickOpen = false
                },
                onSelectWindow = { win ->
                    showDesktopHome = false
                    whiskerOpen = false
                    LinxSurfaceBridge.focusWindow(inputSockPath, win.id)
                },
                onCloseWindow = { win ->
                    LinxSurfaceBridge.closeWindow(inputSockPath, win.id)
                },
                onToggleX11Split = { toggleX11Split() },
                onSwapX11Split = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    LinxSurfaceBridge.setLayout(inputSockPath, 1, 1)
                },
                onToggleTerminalSplit = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    terminalSplitMode = !terminalSplitMode
                    if (terminalSplitMode) {
                        keyboardVisible = false
                        x11InputViewRef?.hideKeyboard()
                    }
                },
                onToggleShowDesktop = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    whiskerOpen = false
                    showDesktopHome = !showDesktopHome
                }
            )
        }

        // Main Workspace Area (Supports Single, 2-Window X11 Split, AND Display + Live Terminal Split!)
        val workspaceContent: @Composable (Modifier) -> Unit = { displayMod ->
            Box(
                modifier = displayMod.onSizeChanged { sz ->
                    viewWidth = sz.width.toFloat()
                    viewHeight = sz.height.toFloat()
                }
            ) {
                // Hidden 1dp native Android IME receiver (IME_FLAG_NO_FULLSCREEN)
                AndroidView(
                    factory = { ctx ->
                        TerminalInputView(ctx).also { x11InputViewRef = it }
                    },
                    modifier = Modifier.size(1.dp)
                )

                // LAYER 1: Live X11 GPU TextureView
                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = true
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    renderSurfaceRef?.release()
                                    renderSurfaceRef = Surface(st)
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    renderSurfaceRef?.release()
                                    renderSurfaceRef = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                            }
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // LAYER 2: Isolated Trackpad & Direct-Touch Receiver (only active when X11 window is visible)
                if (!displayingDesktopHome) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInteropFilter { motion ->
                                if (motion.actionMasked == MotionEvent.ACTION_DOWN) {
                                    if (sidekickOpen) sidekickOpen = false
                                    if (whiskerOpen) whiskerOpen = false
                                }
                                val activePoints = extractTouchPoints(motion)
                                val outputs = when (motion.actionMasked) {
                                    MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN ->
                                        controller.onDown(activePoints, motion.eventTime)
                                    MotionEvent.ACTION_MOVE ->
                                        controller.onMove(activePoints)
                                    MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                                        val upId = motion.getPointerId(motion.actionIndex)
                                        val remaining = if (motion.actionMasked == MotionEvent.ACTION_CANCEL) {
                                            emptyList()
                                        } else {
                                            activePoints.filter { it.id != upId }
                                        }
                                        controller.onUp(remaining, motion.eventTime)
                                    }
                                    else -> emptyList()
                                }
                                handlePointerOutputs(outputs)
                                true
                            }
                    )
                }

                // LAYER 3: XFCE-Style Native Linx Desktop Home (Wallpaper + Icons + Dock)
                if (displayingDesktopHome) {
                    DesktopHomeLayer(
                        apps = discoveredApps,
                        windows = x11Windows,
                        onLaunchGuiApp = { launchGuiAppInsideDesktop(it) },
                        onOpenTerminalSplit = { terminalSplitMode = true },
                        onOpenFullTerminal = { onOpenMainTab(1) },
                        onOpenFiles = { onOpenMainTab(2) },
                        onOpenSettings = { onOpenMainTab(3) },
                        onOpenWhisker = {
                            discoveredApps = env.discoverApps()
                            whiskerSplitPrompt = false
                            whiskerOpen = !whiskerOpen
                        },
                        onToggleSplit = { toggleX11Split() },
                        onRestoreWindow = { showDesktopHome = false }
                    )
                }

                // LAYER 4: Startup Status Card (shown while launching a Linux GUI app)
                if (launchingAppLabel.isNotEmpty() && x11Windows.isEmpty() && !showDesktopHome) {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = LinxColors.Surface.copy(alpha = 0.94f)),
                        border = BorderStroke(1.dp, LinxColors.Border),
                        modifier = Modifier.align(Alignment.Center)
                    ) {
                        Column(
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 18.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            CircularProgressIndicator(
                                color = LinxColors.Cyan,
                                strokeWidth = 2.5.dp,
                                modifier = Modifier.size(26.dp)
                            )
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Starting $launchingAppLabel...",
                                color = LinxColors.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = if (x11Active) "Display ${vpW}×${vpH} ready · Mapping window" else "Initializing X11 display",
                                color = LinxColors.TextSecondary,
                                fontSize = 11.5.sp
                            )
                            if (waitSeconds >= 5) {
                                Spacer(modifier = Modifier.height(12.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Surface(
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            waitSeconds = 0
                                            onRestartX11App()
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        color = LinxColors.Cyan.copy(alpha = 0.16f),
                                        border = BorderStroke(0.8.dp, LinxColors.Cyan)
                                    ) {
                                        Text(
                                            text = "Reload",
                                            color = LinxColors.Cyan,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                        )
                                    }
                                    Surface(
                                        onClick = {
                                            launchingAppLabel = ""
                                            showDesktopHome = true
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        color = LinxColors.SurfaceElevated,
                                        border = BorderStroke(0.8.dp, LinxColors.Border)
                                    ) {
                                        Text(
                                            text = "Desktop",
                                            color = LinxColors.TextPrimary,
                                            fontSize = 12.sp,
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // LAYER 5: XFCE Whisker Applications Menu Popup
                if (whiskerOpen) {
                    DesktopWhiskerMenu(
                        apps = discoveredApps,
                        splitPrompt = whiskerSplitPrompt,
                        onLaunchGuiApp = { launchGuiAppInsideDesktop(it) },
                        onRunCustomCommand = { cmd ->
                            whiskerOpen = false
                            whiskerSplitPrompt = false
                            showDesktopHome = false
                            launchingAppLabel = cmd.substringBefore(" ")
                            onLaunchLinuxCmd(cmd)
                        },
                        onOpenTerminalSplit = {
                            whiskerOpen = false
                            terminalSplitMode = true
                        },
                        onOpenFullTerminal = {
                            whiskerOpen = false
                            onOpenMainTab(1)
                        },
                        onOpenFiles = {
                            whiskerOpen = false
                            onOpenMainTab(2)
                        },
                        onOpenSettings = {
                            whiskerOpen = false
                            onOpenMainTab(3)
                        },
                        onReloadX11 = {
                            whiskerOpen = false
                            onRestartX11App()
                        },
                        onDismiss = {
                            whiskerOpen = false
                            whiskerSplitPrompt = false
                        },
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .padding(start = 8.dp, top = 6.dp)
                    )
                }

                // LAYER 6: Running X11 Windows Switcher Sheet
                if (showAppSwitcher) {
                    Card(
                        shape = RoundedCornerShape(18.dp),
                        colors = CardDefaults.cardColors(containerColor = LinxColors.Surface.copy(alpha = 0.96f)),
                        border = BorderStroke(1.dp, LinxColors.Border),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp, start = 16.dp, end = 52.dp)
                            .width(420.dp)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "ACTIVE WINDOWS (${x11Windows.size})",
                                    color = LinxColors.Cyan,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.Bold,
                                    letterSpacing = 0.8.sp
                                )
                                Surface(
                                    onClick = {
                                        showAppSwitcher = false
                                        onRestartX11App()
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    color = LinxColors.SurfaceElevated
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(Icons.Rounded.Refresh, null, tint = LinxColors.Cyan, modifier = Modifier.size(13.dp))
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("Reload X11", color = LinxColors.TextPrimary, fontSize = 10.5.sp)
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(8.dp))
                            if (x11Windows.isEmpty()) {
                                Text(
                                    text = "No mapped X11 windows yet",
                                    color = LinxColors.TextSecondary,
                                    fontSize = 12.sp,
                                    modifier = Modifier.padding(vertical = 6.dp)
                                )
                            }
                            x11Windows.forEach { win ->
                                Surface(
                                    onClick = {
                                        showDesktopHome = false
                                        LinxSurfaceBridge.focusWindow(inputSockPath, win.id)
                                        showAppSwitcher = false
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (win.active) LinxColors.Cyan.copy(alpha = 0.16f) else LinxColors.SurfaceElevated,
                                    border = BorderStroke(1.dp, if (win.active) LinxColors.Cyan else LinxColors.Border),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Text(
                                            text = win.title,
                                            color = LinxColors.TextPrimary,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        IconButton(
                                            onClick = { LinxSurfaceBridge.closeWindow(inputSockPath, win.id) },
                                            modifier = Modifier.size(26.dp)
                                        ) {
                                            Icon(Icons.Rounded.Close, "Close", tint = LinxColors.Rose, modifier = Modifier.size(15.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // LAYER 7: Floating Draggable Right-Edge Sidekick Handle (1-Tap Keyboard + Quick Drawer)
                val handleAlpha = if (hudActive || sidekickOpen || keyboardVisible || showAppSwitcher) 0.94f else 0.48f
                val sidekickYOffsetPx = ((viewHeight - with(density) { 120.dp.toPx() }).coerceAtLeast(16f) * sidekickYFraction)
                    .roundToInt()
                    .coerceAtLeast(16)

                if (sidekickOpen) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                        Surface(
                            shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp),
                            color = LinxColors.Surface.copy(alpha = 0.96f),
                            border = BorderStroke(0.9.dp, LinxColors.Cyan.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .width(172.dp)
                        ) {
                            Column(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = "SIDEKICK",
                                        color = LinxColors.Cyan,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                        letterSpacing = 1.2.sp
                                    )
                                    Surface(
                                        onClick = {
                                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            sidekickOpen = false
                                        },
                                        shape = CircleShape,
                                        color = LinxColors.SurfaceElevated
                                    ) {
                                        Icon(
                                            imageVector = Icons.Rounded.ChevronRight,
                                            contentDescription = "Collapse Sidekick",
                                            tint = LinxColors.TextSecondary,
                                            modifier = Modifier.padding(4.dp).size(16.dp)
                                        )
                                    }
                                }
                                HorizontalDivider(color = LinxColors.Border.copy(alpha = 0.55f), modifier = Modifier.padding(vertical = 2.dp))
                                SidekickDrawerAction(
                                    icon = if (keyboardVisible) Icons.Rounded.KeyboardHide else Icons.Rounded.Keyboard,
                                    label = if (keyboardVisible) "Hide Keyboard" else "Keyboard",
                                    highlighted = keyboardVisible
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    hudInteractionTick++
                                    showAppSwitcher = false
                                    sidekickOpen = false
                                    keyboardVisible = !keyboardVisible
                                    if (keyboardVisible) x11InputViewRef?.showKeyboard() else x11InputViewRef?.hideKeyboard()
                                }
                                SidekickDrawerAction(
                                    icon = Icons.Rounded.Mouse,
                                    label = "Trackpad ${String.format("%.1fx", trackpadSens)}",
                                    highlighted = true
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    hudInteractionTick++
                                    trackpadSens = when {
                                        trackpadSens < 1.2f -> 1.4f
                                        trackpadSens < 1.7f -> 1.9f
                                        trackpadSens < 2.2f -> 2.4f
                                        else -> 1.0f
                                    }
                                }
                                SidekickDrawerAction(
                                    icon = Icons.Rounded.Splitscreen,
                                    label = if (x11SplitMode) "Single App" else "Split 2 Apps",
                                    highlighted = x11SplitMode
                                ) {
                                    sidekickOpen = false
                                    toggleX11Split()
                                }
                                SidekickDrawerAction(
                                    icon = Icons.Rounded.Terminal,
                                    label = if (terminalSplitMode) "Close Split Term" else "Split Terminal",
                                    highlighted = terminalSplitMode
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    sidekickOpen = false
                                    terminalSplitMode = !terminalSplitMode
                                }
                                SidekickDrawerAction(
                                    icon = Icons.Rounded.DesktopWindows,
                                    label = if (displayingDesktopHome) "Back to Apps" else "Desktop Home",
                                    highlighted = displayingDesktopHome
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    sidekickOpen = false
                                    showDesktopHome = !showDesktopHome
                                }
                                SidekickDrawerAction(
                                    icon = if (showTopPanel) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    label = if (showTopPanel) "Hide Top Bar" else "Show Top Bar"
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    sidekickOpen = false
                                    showTopPanel = !showTopPanel
                                }
                                SidekickDrawerAction(
                                    icon = Icons.Rounded.ScreenRotation,
                                    label = if (physLandscape) "Portrait" else "Landscape"
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    sidekickOpen = false
                                    orientationLock = if (physLandscape) 1 else 2
                                }
                                SidekickDrawerAction(
                                    icon = Icons.Rounded.Home,
                                    label = "Linx Launcher"
                                ) {
                                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    sidekickOpen = false
                                    onGoHome()
                                }
                            }
                        }
                    }
                } else {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                        Surface(
                            shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                            color = LinxColors.Surface.copy(alpha = handleAlpha),
                            border = BorderStroke(
                                0.8.dp,
                                if (keyboardVisible) LinxColors.Cyan.copy(alpha = 0.85f) else LinxColors.Border.copy(alpha = handleAlpha)
                            ),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .offset { IntOffset(0, sidekickYOffsetPx) }
                                .pointerInput(Unit) {
                                    detectVerticalDragGestures { change, dragAmount ->
                                        change.consume()
                                        val usableH = (viewHeight - 120f).coerceAtLeast(200f)
                                        sidekickYFraction = (sidekickYFraction + dragAmount / usableH).coerceIn(0.08f, 0.88f)
                                        hudInteractionTick++
                                    }
                                }
                        ) {
                            Column(
                                modifier = Modifier.padding(start = 5.dp, end = 4.dp, top = 7.dp, bottom = 7.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .width(16.dp)
                                        .height(3.dp)
                                        .clip(CircleShape)
                                        .background(LinxColors.TextSecondary.copy(alpha = 0.45f))
                                )
                                Surface(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        hudInteractionTick++
                                        showAppSwitcher = false
                                        keyboardVisible = !keyboardVisible
                                        if (keyboardVisible) x11InputViewRef?.showKeyboard() else x11InputViewRef?.hideKeyboard()
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (keyboardVisible) LinxColors.Cyan.copy(alpha = 0.24f) else Color.Transparent
                                ) {
                                    Icon(
                                        imageVector = if (keyboardVisible) Icons.Rounded.KeyboardHide else Icons.Rounded.Keyboard,
                                        contentDescription = "Toggle Keyboard",
                                        tint = if (keyboardVisible) LinxColors.Cyan else LinxColors.TextPrimary,
                                        modifier = Modifier.padding(6.dp).size(19.dp)
                                    )
                                }
                                HorizontalDivider(
                                    color = LinxColors.Border.copy(alpha = 0.55f),
                                    modifier = Modifier.width(18.dp)
                                )
                                Surface(
                                    onClick = {
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        hudInteractionTick++
                                        sidekickOpen = true
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = Color.Transparent
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ChevronLeft,
                                        contentDescription = "Open Sidekick Controls",
                                        tint = LinxColors.Cyan,
                                        modifier = Modifier.padding(5.dp).size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Compose Split Container: either full Desktop OR 55/45 Desktop + Live Linx Terminal Split!
        if (!terminalSplitMode) {
            workspaceContent(Modifier.weight(1f).fillMaxWidth())
        } else if (physLandscape) {
            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                workspaceContent(Modifier.weight(0.56f).fillMaxHeight())
                Box(modifier = Modifier.width(2.dp).fillMaxHeight().background(LinxColors.Cyan.copy(alpha = 0.55f)))
                Box(modifier = Modifier.weight(0.44f).fillMaxHeight()) {
                    TerminalScreen(
                        snapshot = terminalSnap,
                        isRunning = shellRunning,
                        shellLabel = shellLabel,
                        onSendInput = { LinxSessionManager.writeInput(it) },
                        onPasteText = { LinxSessionManager.pasteText(it) },
                        onSendRawBytes = { LinxSessionManager.writeRawBytes(it) },
                        onResize = { r, c -> LinxSessionManager.resize(r, c) },
                        onClear = { LinxSessionManager.clearTerminal() },
                        onRestart = {
                            env.syncBundledAssets()
                            LinxSessionManager.startOrRestartShell(context.applicationContext, env)
                        },
                        onCopyAll = { LinxSessionManager.copyAllText() },
                        onExtractUrls = { LinxSessionManager.extractUrls() },
                        onOpenUrl = { url ->
                            if (env.isFirefoxInstalled()) {
                                val safeUrl = url.replace("'", "'\\''")
                                showDesktopHome = false
                                onLaunchLinuxCmd("/usr/bin/linx-firefox --new-tab '$safeUrl'")
                            }
                        }
                    )
                }
            }
        } else {
            Column(modifier = Modifier.weight(1f).fillMaxWidth()) {
                workspaceContent(Modifier.weight(0.55f).fillMaxWidth())
                Box(modifier = Modifier.height(2.dp).fillMaxWidth().background(LinxColors.Cyan.copy(alpha = 0.55f)))
                Box(modifier = Modifier.weight(0.45f).fillMaxWidth()) {
                    TerminalScreen(
                        snapshot = terminalSnap,
                        isRunning = shellRunning,
                        shellLabel = shellLabel,
                        onSendInput = { LinxSessionManager.writeInput(it) },
                        onPasteText = { LinxSessionManager.pasteText(it) },
                        onSendRawBytes = { LinxSessionManager.writeRawBytes(it) },
                        onResize = { r, c -> LinxSessionManager.resize(r, c) },
                        onClear = { LinxSessionManager.clearTerminal() },
                        onRestart = {
                            env.syncBundledAssets()
                            LinxSessionManager.startOrRestartShell(context.applicationContext, env)
                        },
                        onCopyAll = { LinxSessionManager.copyAllText() },
                        onExtractUrls = { LinxSessionManager.extractUrls() },
                        onOpenUrl = { url ->
                            if (env.isFirefoxInstalled()) {
                                val safeUrl = url.replace("'", "'\\''")
                                showDesktopHome = false
                                onLaunchLinuxCmd("/usr/bin/linx-firefox --new-tab '$safeUrl'")
                            }
                        }
                    )
                }
            }
        }

        // LAYER 8: Desktop Shortcut Strip (sits cleanly BETWEEN Display and Android Keyboard when X11 keyboard is active!)
        if (!terminalSplitMode && (keyboardVisible || imeActuallyOpen)) {
            Surface(
                color = LinxColors.Surface,
                border = BorderStroke(0.6.dp, LinxColors.Border),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 8.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ShortcutKeyChip("ESC") { sendX11Key(0xFF1B) }
                    ShortcutKeyChip("TAB") { sendX11Key(0xFF09) }
                    ShortcutKeyChip("CTRL", active = ctrlArmed) { ctrlArmed = !ctrlArmed }
                    ShortcutKeyChip("ALT", active = altArmed) { altArmed = !altArmed }
                    ShortcutKeyChip("◀") { sendX11Key(0xFF51) }
                    ShortcutKeyChip("▲") { sendX11Key(0xFF52) }
                    ShortcutKeyChip("▼") { sendX11Key(0xFF54) }
                    ShortcutKeyChip("▶") { sendX11Key(0xFF53) }
                    ShortcutKeyChip("URL") { LinxSurfaceBridge.sendKeySym(inputSockPath, 'l'.code, 2) }
                    ShortcutKeyChip("+Tab") { LinxSurfaceBridge.sendKeySym(inputSockPath, 't'.code, 2) }
                    ShortcutKeyChip("Close") { LinxSurfaceBridge.sendKeySym(inputSockPath, 'w'.code, 2) }
                    ShortcutKeyChip("Reload") { LinxSurfaceBridge.sendKeySym(inputSockPath, 'r'.code, 2) }
                    ShortcutKeyChip("Paste") {
                        val clip = clipboard.getText()?.text.orEmpty()
                        for (ch in clip) {
                            if (ch == '\n' || ch == '\r') sendX11Key(0xFF0D)
                            else if (ch.code in 0x20..0x7E) sendX11Key(ch.code)
                        }
                    }
                    Surface(
                        onClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            keyboardVisible = false
                            x11InputViewRef?.hideKeyboard()
                        },
                        shape = RoundedCornerShape(8.dp),
                        color = LinxColors.Cyan.copy(alpha = 0.18f)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.KeyboardHide,
                            contentDescription = "Hide Keyboard",
                            tint = LinxColors.Cyan,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp).size(16.dp)
                        )
                    }
                }
            }
        }
    }
}

private fun isPhysicalScreenLandscape(context: Context): Boolean {
    return runCatching {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (wm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            bounds.width() > bounds.height()
        } else {
            val dm = context.resources.displayMetrics
            dm.widthPixels > dm.heightPixels
        }
    }.getOrDefault(false)
}

@Composable
private fun SidekickDrawerAction(
    icon: ImageVector,
    label: String,
    highlighted: Boolean = false,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(12.dp),
        color = if (highlighted) LinxColors.Cyan.copy(alpha = 0.18f) else Color.Transparent,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(9.dp))
            Text(
                text = label,
                color = if (highlighted) LinxColors.Cyan else LinxColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false
            )
        }
    }
}

@Composable
private fun ShortcutKeyChip(
    label: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val haptics = LocalHapticFeedback.current
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        Surface(
            onClick = {
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
            shape = RoundedCornerShape(8.dp),
            color = if (active) LinxColors.Cyan.copy(alpha = 0.22f) else LinxColors.SurfaceElevated,
            border = BorderStroke(0.7.dp, if (active) LinxColors.Cyan else LinxColors.Border)
        ) {
            Text(
                text = label,
                color = if (active) LinxColors.Cyan else LinxColors.TextPrimary,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
            )
        }
    }
}

private fun extractTouchPoints(event: MotionEvent): List<TouchPoint> {
    val count = event.pointerCount
    val list = ArrayList<TouchPoint>(count)
    for (i in 0 until count) {
        list.add(TouchPoint(event.getPointerId(i), event.getX(i), event.getY(i)))
    }
    return list
}

private fun readWindowsManifest(file: File): List<X11WindowInfo> {
    if (!file.exists()) return emptyList()
    return runCatching {
        file.readLines().mapNotNull { line ->
            val parts = line.split('|', limit = 3)
            if (parts.size < 3) return@mapNotNull null
            val id = parts[0].toIntOrNull() ?: return@mapNotNull null
            X11WindowInfo(id = id, active = parts[1] == "1", title = parts[2])
        }
    }.getOrDefault(emptyList())
}
