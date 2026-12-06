package dev.linx.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.NavigationDrawerItemDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.linx.app.nativebridge.HardwareProbeReport
import dev.linx.app.nativebridge.LinxProbeBridge
import dev.linx.app.runtime.InstallResult
import dev.linx.app.runtime.LinxAudioSession
import dev.linx.app.runtime.LinxBootstrapInstaller
import dev.linx.app.runtime.LinxEnvironment
import dev.linx.app.runtime.LinxSessionManager
import dev.linx.app.runtime.MicInputMode
import dev.linx.app.runtime.PerformanceProfile
import dev.linx.app.runtime.RuntimeInstaller
import dev.linx.app.ui.DiagnosticsScreen
import dev.linx.app.ui.TerminalScreen
import dev.linx.app.ui.theme.LinxAppearance
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LinxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import rikka.shizuku.Shizuku
import java.io.File

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
        internal const val PREFS_NAME = "linx_prefs"
    }

    private lateinit var linxEnv: LinxEnvironment
    // 0 = Full-screen Terminal (default, Arch-style), 1 = Settings/Setup overlay
    private var selectedScreenState = mutableIntStateOf(0)

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        linxEnv = LinxEnvironment(applicationContext).apply {
            ensureDirectories()
            syncBundledAssets()
        }
        handleIntentTab(intent)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Start or reattach to persistent background PTY + AAudio/Loopback + Foreground Service
        LinxSessionManager.ensureStarted(applicationContext, linxEnv)

        setContent {
            var appearance by remember {
                mutableStateOf(LinxAppearance.read(prefs.getString(LinxAppearance.preferenceKey, null)))
            }
            LinxTheme(appearance) {
                val scope = rememberCoroutineScope()
                var selectedScreen by selectedScreenState
                val drawerState = rememberDrawerState(DrawerValue.Closed)

                val savedProfile = remember {
                    val name = prefs.getString("profile", PerformanceProfile.BALANCED.name)
                    PerformanceProfile.entries.firstOrNull { it.name == name } ?: PerformanceProfile.BALANCED
                }
                var probeReport by remember { mutableStateOf<HardwareProbeReport?>(null) }
                var profile by remember { mutableStateOf(savedProfile) }
                var sensitivity by remember { mutableFloatStateOf(prefs.getFloat("sensitivity", 1.35f)) }
                var naturalScroll by remember { mutableStateOf(prefs.getBoolean("natural_scroll", true)) }

                val terminalSnap by LinxSessionManager.terminalSnap.collectAsState()
                val shellRunning by LinxSessionManager.shellRunning.collectAsState()
                val shellLabel by LinxSessionManager.shellLabel.collectAsState()

                var rootfsInstalled by remember { mutableStateOf(linxEnv.isRootfsInstalled()) }
                var storageGranted by remember { mutableStateOf(linxEnv.hasAllFilesAccess()) }
                val audioState by LinxAudioSession.state.collectAsState()
                var microphoneRecording by remember { mutableStateOf(false) }

                LaunchedEffect(selectedScreen, audioState.microphoneReady) {
                    microphoneRecording = false
                    while (selectedScreen == 1 && audioState.microphoneReady) {
                        if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                            microphoneRecording = LinxAudioSession.isMicrophoneRecording()
                        }
                        delay(350)
                    }
                }
                var audioTestRunning by remember { mutableStateOf(false) }
                var audioTestResult by remember { mutableStateOf("") }
                var shizukuInstalled by remember { mutableStateOf(linxEnv.isShizukuInstalled()) }
                var shizukuAuthorized by remember { mutableStateOf(checkShizukuAuthorized()) }
                var rishReady by remember { mutableStateOf(linxEnv.isRishReady()) }
                var installStatusText by remember { mutableStateOf("") }
                var isInstallingBundle by remember { mutableStateOf(false) }

                BackHandler(enabled = drawerState.isOpen || selectedScreen != 0) {
                    if (drawerState.isOpen) {
                        scope.launch { drawerState.close() }
                    } else {
                        selectedScreen = 0
                    }
                }

                DisposableEffect(Unit) {
                    val permListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
                        shizukuAuthorized = grantResult == PackageManager.PERMISSION_GRANTED
                    }
                    val binderListener = Shizuku.OnBinderReceivedListener {
                        shizukuAuthorized = checkShizukuAuthorized()
                    }
                    runCatching {
                        Shizuku.addRequestPermissionResultListener(permListener)
                        Shizuku.addBinderReceivedListenerSticky(binderListener)
                    }
                    onDispose {
                        runCatching {
                            Shizuku.removeRequestPermissionResultListener(permListener)
                            Shizuku.removeBinderReceivedListener(binderListener)
                        }
                    }
                }

                val legacyStoragePermLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestMultiplePermissions()
                ) {
                    storageGranted = linxEnv.hasAllFilesAccess()
                    linxEnv.setupStorageSymlinks()
                }

                val micPermLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { granted ->
                    LinxAudioSession.ensureStarted(applicationContext, linxEnv)
                    if (!granted) audioTestResult = "Allow microphone access for Linx in Android Settings."
                }

                fun configureOrTestAudio() {
                    if (audioTestRunning) return
                    audioTestResult = ""
                    if (!linxEnv.hasMicrophoneAccess()) {
                        micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        return
                    }
                    LinxAudioSession.ensureStarted(applicationContext, linxEnv)
                    audioTestRunning = true
                    scope.launch {
                        try {
                            audioTestResult = withContext(Dispatchers.IO) {
                                runCatching { LinxAudioSession.testLoopback(linxEnv) }
                                    .getOrDefault("Could not complete the Linux audio test.")
                            }
                        } finally {
                            audioTestRunning = false
                        }
                    }
                }

                fun requestStorageAccess() {
                    linxEnv.setupStorageSymlinks()
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        if (!linxEnv.hasAllFilesAccess()) {
                            runCatching {
                                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                                    data = Uri.parse("package:$packageName")
                                }
                                startActivity(intent)
                            }.onFailure {
                                runCatching {
                                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                                }
                            }
                        }
                    } else {
                        legacyStoragePermLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                            )
                        )
                    }
                    storageGranted = linxEnv.hasAllFilesAccess()
                }

                fun openShizukuOrConnectRish() {
                    if (!linxEnv.isShizukuInstalled()) {
                        runCatching {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/")))
                        }
                        return
                    }
                    val binderReady = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                    if (binderReady && !checkShizukuAuthorized()) {
                        runCatching { Shizuku.requestPermission(1001) }
                        return
                    }
                    if (!binderReady) {
                        runCatching {
                            val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                            if (launch != null) startActivity(launch)
                        }
                        return
                    }
                    shizukuAuthorized = true
                    selectedScreen = 0
                    LinxSessionManager.writeInput("rish -c 'id && uname -a'\r")
                }

                fun openShizukuApp() {
                    runCatching {
                        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                        if (launch != null) startActivity(launch)
                    }
                }

                fun launchDisplay(
                    appId: String = "display",
                    appName: String = "Linx Display",
                    execCmd: String = "",
                    skipAutoStart: Boolean = false
                ) {
                    val (wideW, wideH) = profile.resolveWidescreen(this@MainActivity)
                    val surfaceIntent = Intent(this@MainActivity, LinxSurfaceActivity::class.java).apply {
                        putExtra(LinxSurfaceActivity.EXTRA_APP_ID, appId)
                        putExtra(LinxSurfaceActivity.EXTRA_APP_NAME, appName)
                        putExtra(LinxSurfaceActivity.EXTRA_EXEC_CMD, execCmd)
                        putExtra(LinxSurfaceActivity.EXTRA_PROFILE_W, wideW)
                        putExtra(LinxSurfaceActivity.EXTRA_PROFILE_H, wideH)
                        putExtra(LinxSurfaceActivity.EXTRA_SENSITIVITY, sensitivity)
                        putExtra(LinxSurfaceActivity.EXTRA_NATURAL_SCROLL, naturalScroll)
                        putExtra(LinxSurfaceActivity.EXTRA_SKIP_AUTO_START, skipAutoStart)
                    }
                    startActivity(surfaceIntent)
                }

                DisposableEffect(Unit) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            storageGranted = linxEnv.hasAllFilesAccess()
                            LinxAudioSession.ensureStarted(applicationContext, linxEnv)
                            shizukuInstalled = linxEnv.isShizukuInstalled()
                            shizukuAuthorized = checkShizukuAuthorized()
                            rishReady = linxEnv.isRishReady()
                            rootfsInstalled = linxEnv.isRootfsInstalled()
                            sensitivity = prefs.getFloat("sensitivity", 1.35f)
                            naturalScroll = prefs.getBoolean("natural_scroll", true)
                        }
                    }
                    lifecycle.addObserver(observer)
                    onDispose { lifecycle.removeObserver(observer) }
                }

                fun refreshProbe() {
                    scope.launch {
                        val report = withContext(Dispatchers.IO) {
                            LinxProbeBridge.runProbe(linxEnv.privateBinDir.absolutePath)
                        }
                        probeReport = report
                        rootfsInstalled = linxEnv.isRootfsInstalled()
                        storageGranted = linxEnv.hasAllFilesAccess()
                        shizukuInstalled = linxEnv.isShizukuInstalled()
                        rishReady = linxEnv.isRishReady()
                    }
                }

                val bundlePicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri: Uri? ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    scope.launch {
                        isInstallingBundle = true
                        installStatusText = "Extracting package..."
                        val result = withContext(Dispatchers.IO) {
                            val res = contentResolver.openInputStream(uri)?.use { stream ->
                                RuntimeInstaller.extractTarGz(stream, linxEnv.rootfsDir) { prog ->
                                    runOnUiThread {
                                        installStatusText = "${prog.entriesExtracted} files · ${prog.currentEntry}"
                                    }
                                }
                            } ?: InstallResult(false, 0, "", "Unable to open selected file.")
                            if (res.success) {
                                File(linxEnv.filesDir, ".core_patch_version").delete()
                                linxEnv.syncBundledAssets()
                            }
                            res
                        }
                        isInstallingBundle = false
                        rootfsInstalled = linxEnv.isRootfsInstalled()
                        installStatusText = if (result.success) {
                            "Installed (${result.entriesExtracted} files)"
                        } else {
                            result.message
                        }
                        if (result.success && rootfsInstalled) {
                            LinxSessionManager.startOrRestartShell(applicationContext, linxEnv)
                            selectedScreen = 0
                        }
                    }
                }

                // Watch bash-driven HTTPS bootstrap requests (`linx install ubuntu|arch`, `linx update`)
                // Runs even if the user briefly switches apps mid-download!
                LaunchedEffect(Unit) {
                    val reqFile = File(linxEnv.tmpDir, "linx_bootstrap_req")
                    val doneFile = File(linxEnv.tmpDir, "linx_bootstrap_done")
                    while (isActive) {
                        if (reqFile.exists()) {
                            val req = runCatching { reqFile.readText().trim() }.getOrDefault("")
                            reqFile.delete()
                            if (req.isNotEmpty() && !isInstallingBundle) {
                                isInstallingBundle = true
                                val success = withContext(Dispatchers.IO) {
                                    when {
                                        req.startsWith("install:") -> {
                                            val distro = req.removePrefix("install:").ifBlank { "ubuntu" }
                                            LinxBootstrapInstaller.installDistro(linxEnv, distro) { line ->
                                                LinxSessionManager.appendTerminalText(line)
                                            }
                                        }
                                        req == "update" -> {
                                            LinxBootstrapInstaller.updateCorePatch(linxEnv) { line ->
                                                LinxSessionManager.appendTerminalText(line)
                                            }
                                        }
                                        else -> false
                                    }
                                }
                                runCatching { doneFile.writeText(if (success) "ok" else "err") }
                                isInstallingBundle = false
                                rootfsInstalled = linxEnv.isRootfsInstalled()
                                if (success && req.startsWith("install:") && rootfsInstalled) {
                                    delay(350L)
                                    LinxSessionManager.startOrRestartShell(applicationContext, linxEnv)
                                }
                            }
                        }
                        delay(220L)
                    }
                }

                // Watch bash-driven commands (startx, linx display, linx display-demo, linx audio-mode, URL handoff)
                LaunchedEffect(Unit) {
                    refreshProbe()
                    val handoffFile = File(linxEnv.tmpDir, "linx_handoff_url.txt")
                    val actionFile = File(linxEnv.tmpDir, "linx_action.txt")
                    val audioModeFile = File(linxEnv.tmpDir, "linx_audio_mode")
                    while (isActive) {
                        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            delay(180L)
                            continue
                        }
                        if (audioModeFile.exists()) {
                            val modeVal = runCatching { audioModeFile.readText().trim().toIntOrNull() }.getOrNull()
                            audioModeFile.delete()
                            MicInputMode.entries.firstOrNull { it.nativeValue == modeVal }?.let {
                                LinxAudioSession.setMicInputMode(it)
                            }
                        }
                        if (handoffFile.exists()) {
                            val url = runCatching { handoffFile.readText().trim() }.getOrDefault("")
                            handoffFile.delete()
                            if (url.isNotEmpty() && linxEnv.isFirefoxInstalled()) {
                                val safeUrl = url.replace("'", "'\\''")
                                launchDisplay("firefox", "Firefox", "/usr/bin/linx-firefox --new-tab '$safeUrl'")
                            }
                        }
                        if (actionFile.exists()) {
                            val action = runCatching { actionFile.readText().trim() }.getOrDefault("")
                            if (action != "close_display") {
                                actionFile.delete()
                            }
                            when (action) {
                                "setup_storage" -> requestStorageAccess()
                                "open_display" -> launchDisplay("display", "Linx Display", "")
                                "open_display_direct" -> launchDisplay("display", "Linx Desktop", "", skipAutoStart = true)
                                "open_display_demo" -> launchDisplay("demo", "Linx Display Demo", "/usr/bin/linx-display-demo")
                                "open_settings" -> selectedScreen = 1
                                "open_shizuku" -> openShizukuApp()
                            }
                        }
                        delay(200L)
                    }
                }

                val (resolvedW, resolvedH) = profile.resolveWidescreen(this@MainActivity)
                val x11Running = File(linxEnv.tmpDir, "linx_input.sock").exists()

                ModalNavigationDrawer(
                    drawerState = drawerState,
                    gesturesEnabled = selectedScreen == 0,
                    drawerContent = {
                        ModalDrawerSheet(
                            drawerContainerColor = LinxColors.Surface,
                            modifier = Modifier.width(288.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .statusBarsPadding()
                                    .navigationBarsPadding()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 14.dp, vertical = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(8.dp)
                                            .background(
                                                if (shellRunning) LinxColors.Emerald else LinxColors.Rose,
                                                RoundedCornerShape(99.dp)
                                            )
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column {
                                        Text(
                                            "Linx",
                                            style = MaterialTheme.typography.titleLarge,
                                            color = LinxColors.TextPrimary
                                        )
                                        Text(
                                            "$shellLabel · ${terminalSnap.cols}×${terminalSnap.rows}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = LinxColors.TextSecondary
                                        )
                                    }
                                }

                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = LinxColors.Border)

                                val drawerItemColors = NavigationDrawerItemDefaults.colors(
                                    unselectedContainerColor = LinxColors.Surface,
                                    unselectedIconColor = LinxColors.TextSecondary,
                                    unselectedTextColor = LinxColors.TextPrimary
                                )

                                NavigationDrawerItem(
                                    label = {
                                        Column {
                                            Text(if (x11Running) "Switch to Desktop (X11)" else "Open Display (X11)")
                                            Text(
                                                if (x11Running) "Active X11 session" else "Or run startx in terminal",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = LinxColors.TextSecondary
                                            )
                                        }
                                    },
                                    icon = { Icon(Icons.Rounded.DesktopWindows, null, tint = LinxColors.Accent) },
                                    selected = false,
                                    colors = drawerItemColors,
                                    onClick = {
                                        scope.launch { drawerState.close() }
                                        launchDisplay(
                                            appId = "display",
                                            appName = "Linx Desktop",
                                            execCmd = "",
                                            skipAutoStart = File(linxEnv.tmpDir, "linx_input.sock").exists()
                                        )
                                    }
                                )

                                NavigationDrawerItem(
                                    label = { Text("Clear Terminal") },
                                    icon = { Icon(Icons.Rounded.DeleteSweep, null) },
                                    selected = false,
                                    colors = drawerItemColors,
                                    onClick = {
                                        scope.launch { drawerState.close() }
                                        LinxSessionManager.clearTerminal()
                                    }
                                )

                                NavigationDrawerItem(
                                    label = { Text("Restart Shell") },
                                    icon = { Icon(Icons.Rounded.Refresh, null) },
                                    selected = false,
                                    colors = drawerItemColors,
                                    onClick = {
                                        scope.launch { drawerState.close() }
                                        linxEnv.syncBundledAssets()
                                        LinxSessionManager.startOrRestartShell(applicationContext, linxEnv)
                                    }
                                )

                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = LinxColors.Border)

                                Text(
                                    "Audio & Mic Loopback",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = LinxColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                                )
                                Column(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    MicInputMode.entries.forEach { mode ->
                                        val selected = audioState.micInputMode == mode
                                        FilterChip(
                                            selected = selected,
                                            onClick = { LinxAudioSession.setMicInputMode(mode) },
                                            label = { Text(mode.label, modifier = Modifier.fillMaxWidth()) },
                                            leadingIcon = {
                                                Icon(
                                                    when (mode) {
                                                        MicInputMode.PHONE_MIC -> Icons.Rounded.Mic
                                                        MicInputMode.SYSTEM_AUDIO -> Icons.Rounded.MusicNote
                                                        MicInputMode.MIXED -> Icons.Rounded.GraphicEq
                                                    },
                                                    contentDescription = null,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                }

                                HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp), color = LinxColors.Border)

                                NavigationDrawerItem(
                                    label = { Text("Settings") },
                                    icon = { Icon(Icons.Rounded.Settings, null) },
                                    selected = false,
                                    colors = drawerItemColors,
                                    onClick = {
                                        scope.launch { drawerState.close() }
                                        selectedScreen = 1
                                    }
                                )

                                Spacer(Modifier.height(8.dp))
                                Text(
                                    if (rootfsInstalled) "Tip: ketik `startx` untuk desktop penuh, `linx update` untuk update dari GitHub."
                                    else "Belum ada distro. Ketik `linx install ubuntu` atau `linx install arch` di terminal.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = LinxColors.TextSecondary,
                                    modifier = Modifier.padding(horizontal = 8.dp)
                                )
                            }
                        }
                    }
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(LinxColors.Bg)
                    ) {
                        if (selectedScreen == 0) {
                            TerminalScreen(
                                snapshot = terminalSnap,
                                isRunning = shellRunning,
                                shellLabel = shellLabel,
                                onSendInput = { text -> LinxSessionManager.writeInput(text) },
                                onPasteText = { text -> LinxSessionManager.pasteText(text) },
                                onSendRawBytes = { bytes -> LinxSessionManager.writeRawBytes(bytes) },
                                onResize = { r, c -> LinxSessionManager.resize(r, c) },
                                onClear = { LinxSessionManager.clearTerminal() },
                                onRestart = {
                                    linxEnv.syncBundledAssets()
                                    LinxSessionManager.startOrRestartShell(applicationContext, linxEnv)
                                },
                                onCopyAll = { LinxSessionManager.copyAllText() },
                                onExtractUrls = { LinxSessionManager.extractUrls() },
                                onOpenUrl = { url ->
                                    if (linxEnv.isFirefoxInstalled()) {
                                        val safeUrl = url.replace("'", "'\\''")
                                        launchDisplay("firefox", "Firefox", "/usr/bin/linx-firefox --new-tab '$safeUrl'")
                                    } else {
                                        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                                    }
                                },
                                onOpenSidebar = { scope.launch { drawerState.open() } }
                            )
                        } else {
                            Column(
                                Modifier
                                    .fillMaxSize()
                                    .background(LinxColors.Bg)
                                    .statusBarsPadding()
                                    .navigationBarsPadding()
                            ) {
                                Surface(color = LinxColors.Surface) {
                                    Row(
                                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        IconButton(onClick = { selectedScreen = 0 }) {
                                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to Terminal", tint = LinxColors.TextPrimary)
                                        }
                                        Spacer(Modifier.width(4.dp))
                                        Text("Settings", style = MaterialTheme.typography.titleLarge, color = LinxColors.TextPrimary)
                                    }
                                }
                                HorizontalDivider()
                                DiagnosticsScreen(
                                    appearance = appearance,
                                    onAppearanceChange = {
                                        appearance = it
                                        prefs.edit().putString(LinxAppearance.preferenceKey, it.name).apply()
                                    },
                                    probe = probeReport,
                                    profile = profile,
                                    resolvedResolution = "${resolvedW}×${resolvedH}",
                                    rootfsInstalled = rootfsInstalled,
                                    storageGranted = storageGranted,
                                    audioState = audioState,
                                    microphoneRecording = microphoneRecording,
                                    audioTestRunning = audioTestRunning,
                                    audioTestResult = audioTestResult,
                                    shizukuInstalled = shizukuInstalled,
                                    shizukuAuthorized = shizukuAuthorized,
                                    rishReady = rishReady,
                                    installStatusText = installStatusText,
                                    isInstallingBundle = isInstallingBundle,
                                    trackpadSensitivity = sensitivity,
                                    naturalScroll = naturalScroll,
                                    onSelectProfile = {
                                        profile = it
                                        prefs.edit().putString("profile", it.name).apply()
                                    },
                                    onSetupStorage = { requestStorageAccess() },
                                    onSetupMicrophone = { configureOrTestAudio() },
                                    onConnectShizuku = { openShizukuOrConnectRish() },
                                    onOpenShizukuApp = { openShizukuApp() },
                                    onImportBundle = { bundlePicker.launch(arrayOf("*/*")) },
                                    onRunPkgUpgrade = {
                                        selectedScreen = 0
                                        LinxSessionManager.writeInput("linx update\r")
                                    },
                                    onInstallFirefoxInTerminal = {
                                        selectedScreen = 0
                                        LinxSessionManager.writeInput("pkg install firefox\r")
                                    },
                                    onSensitivityChange = {
                                        sensitivity = it
                                        prefs.edit().putFloat("sensitivity", it).apply()
                                    },
                                    onNaturalScrollChange = {
                                        naturalScroll = it
                                        prefs.edit().putBoolean("natural_scroll", it).apply()
                                    },
                                    onRerunProbe = { refreshProbe() },
                                    onExportReport = {
                                        val json = Json { prettyPrint = true }
                                        probeReport?.let { json.encodeToString(it) } ?: "{}"
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    private fun checkShizukuAuthorized(): Boolean {
        return runCatching {
            Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntentTab(intent)
    }

    private fun handleIntentTab(intent: Intent?) {
        if (intent == null) return
        val tabExtra = intent.getIntExtra(EXTRA_OPEN_TAB, -1)
        if (tabExtra == 1 || tabExtra == 3) {
            selectedScreenState.intValue = 1
            return
        }
        if (tabExtra == 0) {
            selectedScreenState.intValue = 0
            return
        }
        when (intent.data?.host) {
            "settings", "diagnostics" -> selectedScreenState.intValue = 1
            else -> selectedScreenState.intValue = 0
        }
    }
}
