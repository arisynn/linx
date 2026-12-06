package dev.linx.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import rikka.shizuku.Shizuku
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.linx.app.nativebridge.HardwareProbeReport
import dev.linx.app.nativebridge.LinxProbeBridge
import dev.linx.app.runtime.InstallResult
import dev.linx.app.runtime.LinxAppEntry
import dev.linx.app.runtime.LinxAudioSession
import dev.linx.app.runtime.LinxEnvironment
import dev.linx.app.runtime.LinxSessionManager
import dev.linx.app.runtime.PerformanceProfile
import dev.linx.app.runtime.RuntimeInstaller
import dev.linx.app.ui.DiagnosticsScreen
import dev.linx.app.ui.FilesScreen
import dev.linx.app.ui.HomeScreen
import dev.linx.app.ui.TerminalScreen
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LinxTheme
import dev.linx.app.ui.theme.LinxAppearance
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
        internal const val PREFS_NAME = "linx_prefs"
    }

    private lateinit var linxEnv: LinxEnvironment
    private var selectedTabState = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        linxEnv = LinxEnvironment(applicationContext).apply {
            ensureDirectories()
            syncBundledAssets()
        }
        handleIntentTab(intent)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        // Start or reattach to persistent background PTY + AAudio + Foreground Service
        LinxSessionManager.ensureStarted(applicationContext, linxEnv)

        setContent {
            var appearance by remember {
                mutableStateOf(LinxAppearance.read(prefs.getString(LinxAppearance.preferenceKey, null)))
            }
            LinxTheme(appearance) {
                val scope = rememberCoroutineScope()
                var selectedTab by selectedTabState

                val savedProfile = remember {
                    val name = prefs.getString("profile", PerformanceProfile.BALANCED.name)
                    PerformanceProfile.entries.firstOrNull { it.name == name } ?: PerformanceProfile.BALANCED
                }
                var probeReport by remember { mutableStateOf<HardwareProbeReport?>(null) }
                var profile by remember { mutableStateOf(savedProfile) }
                var sensitivity by remember { mutableFloatStateOf(prefs.getFloat("sensitivity", 1.35f)) }
                var naturalScroll by remember { mutableStateOf(prefs.getBoolean("natural_scroll", true)) }
                var apps by remember { mutableStateOf(linxEnv.discoverApps()) }

                val terminalSnap by LinxSessionManager.terminalSnap.collectAsState()
                val shellRunning by LinxSessionManager.shellRunning.collectAsState()
                val shellLabel by LinxSessionManager.shellLabel.collectAsState()

                var rootfsInstalled by remember { mutableStateOf(linxEnv.isRootfsInstalled()) }
                var displayInstalled by remember { mutableStateOf(linxEnv.isX11Installed()) }
                var storageGranted by remember { mutableStateOf(linxEnv.hasAllFilesAccess()) }
                val audioState by LinxAudioSession.state.collectAsState()
                var microphoneRecording by remember { mutableStateOf(false) }
                LaunchedEffect(selectedTab, audioState.microphoneReady) {
                    microphoneRecording = false
                    while (selectedTab == 3 && audioState.microphoneReady) {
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
                        // Shizuku service not started yet — open Shizuku app so user can start it
                        runCatching {
                            val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                            if (launch != null) startActivity(launch)
                        }
                        return
                    }
                    shizukuAuthorized = true
                    selectedTab = 1
                    LinxSessionManager.writeInput("rish -c 'id && uname -a'\r")
                }

                fun openShizukuApp() {
                    runCatching {
                        val launch = packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                        if (launch != null) startActivity(launch)
                    }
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
                            displayInstalled = linxEnv.isX11Installed()
                            apps = linxEnv.discoverApps()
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
                        displayInstalled = linxEnv.isX11Installed()
                        storageGranted = linxEnv.hasAllFilesAccess()
                        shizukuInstalled = linxEnv.isShizukuInstalled()
                        rishReady = linxEnv.isRishReady()
                        apps = linxEnv.discoverApps()
                    }
                }

                fun launchSurface(app: LinxAppEntry, extraUrl: String? = null) {
                    val (wideW, wideH) = profile.resolveWidescreen(this@MainActivity)
                    val cmd = if (!extraUrl.isNullOrBlank() && app.id == "firefox") {
                        val safeUrl = extraUrl.replace("'", "'\\''")
                        "${app.execCommand} --new-tab '$safeUrl'"
                    } else {
                        app.execCommand
                    }
                    val surfaceIntent = Intent(this@MainActivity, LinxSurfaceActivity::class.java).apply {
                        putExtra(LinxSurfaceActivity.EXTRA_APP_ID, app.id)
                        putExtra(LinxSurfaceActivity.EXTRA_APP_NAME, app.name)
                        putExtra(LinxSurfaceActivity.EXTRA_EXEC_CMD, cmd)
                        putExtra(LinxSurfaceActivity.EXTRA_PROFILE_W, wideW)
                        putExtra(LinxSurfaceActivity.EXTRA_PROFILE_H, wideH)
                        putExtra(LinxSurfaceActivity.EXTRA_SENSITIVITY, sensitivity)
                        putExtra(LinxSurfaceActivity.EXTRA_NATURAL_SCROLL, naturalScroll)
                    }
                    startActivity(surfaceIntent)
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
                                // Re-apply APK bundled latest core scripts/VFS & bouncers on top of base bundle
                                File(linxEnv.filesDir, ".core_patch_version").delete()
                                linxEnv.syncBundledAssets()
                            }
                            res
                        }
                        isInstallingBundle = false
                        rootfsInstalled = linxEnv.isRootfsInstalled()
                        displayInstalled = linxEnv.isX11Installed()
                        apps = linxEnv.discoverApps()
                        installStatusText = if (result.success) {
                            "Installed (${result.entriesExtracted} files)"
                        } else {
                            result.message
                        }
                        if (result.success && rootfsInstalled) {
                            LinxSessionManager.startOrRestartShell(applicationContext, linxEnv)
                        }
                    }
                }

                // Watch inter-app URL handoff queue + CLI action queue (linx-setup-storage, linx-ctl)
                LaunchedEffect(Unit) {
                    refreshProbe()
                    val handoffFile = File(linxEnv.tmpDir, "linx_handoff_url.txt")
                    val actionFile = File(linxEnv.tmpDir, "linx_action.txt")
                    while (isActive) {
                        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                            delay(180L)
                            continue
                        }
                        if (handoffFile.exists()) {
                            val url = runCatching { handoffFile.readText().trim() }.getOrDefault("")
                            handoffFile.delete()
                            if (url.isNotEmpty() && linxEnv.isFirefoxInstalled()) {
                                val ff = apps.firstOrNull { it.id == "firefox" }
                                if (ff != null) launchSurface(ff, extraUrl = url)
                            }
                        }
                        if (actionFile.exists()) {
                            val action = runCatching { actionFile.readText().trim() }.getOrDefault("")
                            actionFile.delete()
                            when (action) {
                                "setup_storage" -> requestStorageAccess()
                                "open_display" -> {
                                    val disp = apps.firstOrNull { it.id == "firefox" && it.isInstalled }
                                        ?: apps.firstOrNull { it.id == "display" }
                                    if (disp != null) launchSurface(disp)
                                }
                                "open_settings" -> selectedTab = 3
                                "open_files" -> selectedTab = 2
                                "open_shizuku" -> openShizukuApp()
                            }
                        }
                        delay(220L)
                    }
                }

                val (resolvedW, resolvedH) = profile.resolveWidescreen(this@MainActivity)

                Scaffold(
                    containerColor = LinxColors.Bg,
                    bottomBar = {
                        NavigationBar(containerColor = LinxColors.Surface) {
                            val navColors = NavigationBarItemDefaults.colors(
                                selectedIconColor = LinxColors.Accent,
                                selectedTextColor = LinxColors.Accent,
                                unselectedIconColor = LinxColors.TextSecondary,
                                unselectedTextColor = LinxColors.TextSecondary,
                                indicatorColor = LinxColors.Accent.copy(alpha = 0.12f)
                            )
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = {
                                    selectedTab = 0
                                    apps = linxEnv.discoverApps()
                                },
                                icon = { Icon(Icons.Rounded.Apps, contentDescription = null) },
                                label = { Text("Workspace", fontSize = 11.sp) },
                                colors = navColors
                            )
                            NavigationBarItem(
                                selected = selectedTab == 1,
                                onClick = { selectedTab = 1 },
                                icon = { Icon(Icons.Rounded.Terminal, contentDescription = "Terminal") },
                                label = { Text("Terminal", fontSize = 11.sp) },
                                colors = navColors
                            )
                            NavigationBarItem(
                                selected = selectedTab == 2,
                                onClick = { selectedTab = 2 },
                                icon = { Icon(Icons.Rounded.Folder, contentDescription = "Files") },
                                label = { Text("Files", fontSize = 11.sp) },
                                colors = navColors
                            )
                            NavigationBarItem(
                                selected = selectedTab == 3,
                                onClick = { selectedTab = 3 },
                                icon = { Icon(Icons.Rounded.Settings, contentDescription = "Settings") },
                                label = { Text("Settings", fontSize = 11.sp) },
                                colors = navColors
                            )
                        }
                    }
                ) { paddingValues ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(paddingValues)
                    ) {
                        when (selectedTab) {
                            0 -> HomeScreen(
                                probe = probeReport,
                                apps = apps,
                                resolutionLabel = "${resolvedW}×${resolvedH}",
                                rootfsInstalled = rootfsInstalled,
                                displayInstalled = displayInstalled && rootfsInstalled,
                                storageGranted = storageGranted,
                                onLaunchApp = { app ->
                                    when {
                                        app.id == "terminal" -> selectedTab = 1
                                        app.id == "firefox" && !app.isInstalled && rootfsInstalled -> {
                                            selectedTab = 1
                                            LinxSessionManager.writeInput("pkg install firefox\r")
                                        }
                                        app.id == "firefox" && !rootfsInstalled -> selectedTab = 3
                                        else -> launchSurface(app)
                                    }
                                },
                                onOpenDesktop = {
                                    apps.firstOrNull { it.id == "display" }?.let { launchSurface(it) }
                                },
                                onQuickSetupStorage = { requestStorageAccess() },
                                onOpenSettings = { selectedTab = 3 }
                            )
                            1 -> TerminalScreen(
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
                                    val ff = apps.firstOrNull { it.id == "firefox" && it.isInstalled }
                                    if (ff != null) {
                                        launchSurface(ff, extraUrl = url)
                                    }
                                }
                            )
                            2 -> FilesScreen(
                                rootfsDir = linxEnv.rootfsDir,
                                homeDir = File(linxEnv.rootfsDir, "home/linx").apply { mkdirs() },
                                storageGranted = storageGranted,
                                onRequestStorage = { requestStorageAccess() },
                                onOpenInTerminal = { targetDir ->
                                    selectedTab = 1
                                    val linuxPath = if (targetDir == linxEnv.rootfsDir.absolutePath) "/" else
                                        targetDir.removePrefix(linxEnv.rootfsDir.absolutePath + "/")
                                            .let { if (it == targetDir) it else "/$it" }
                                    val escaped = linuxPath.replace("'", "'\\''")
                                    LinxSessionManager.writeInput("cd '$escaped' && ls -la\r")
                                }
                            )
                            3 -> DiagnosticsScreen(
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
                                    selectedTab = 1
                                    LinxSessionManager.writeInput("pkg upgrade -y\r")
                                },
                                onInstallFirefoxInTerminal = {
                                    selectedTab = 1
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
        if (tabExtra in 0..3) {
            selectedTabState.intValue = tabExtra
            return
        }
        when (intent.data?.host) {
            "terminal" -> selectedTabState.intValue = 1
            "files" -> selectedTabState.intValue = 2
            "settings", "diagnostics" -> selectedTabState.intValue = 3
            "home", "apps" -> selectedTabState.intValue = 0
        }
    }
}
