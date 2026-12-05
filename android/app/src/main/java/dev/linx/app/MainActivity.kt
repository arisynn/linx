package dev.linx.app

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.sp
import dev.linx.app.nativebridge.HardwareProbeReport
import dev.linx.app.nativebridge.LinxProbeBridge
import dev.linx.app.nativebridge.LinxPtySession
import dev.linx.app.runtime.AppIconType
import dev.linx.app.runtime.LinxAppEntry
import dev.linx.app.runtime.LinxEnvironment
import dev.linx.app.runtime.PerformanceProfile
import dev.linx.app.runtime.RunningLinxApp
import dev.linx.app.runtime.RuntimeInstaller
import dev.linx.app.terminal.Vt100GridTerminal
import dev.linx.app.ui.DiagnosticsScreen
import dev.linx.app.ui.HomeScreen
import dev.linx.app.ui.TerminalScreen
import dev.linx.app.ui.theme.LinxColors
import dev.linx.app.ui.theme.LinxTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class MainActivity : ComponentActivity() {

    companion object {
        const val EXTRA_OPEN_TAB = "open_tab"
    }

    private lateinit var linxEnv: LinxEnvironment
    private val terminalGrid = Vt100GridTerminal(initialRows = 32, initialCols = 80)
    private var ptySession: LinxPtySession? = null

    private var selectedTabState = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        linxEnv = LinxEnvironment(applicationContext).apply { ensureDirectories() }
        handleIntentTab(intent)

        setContent {
            LinxTheme {
                val scope = rememberCoroutineScope()
                var selectedTab by selectedTabState
                var probeReport by remember { mutableStateOf<HardwareProbeReport?>(null) }
                var profile by remember { mutableStateOf(PerformanceProfile.BALANCED) }
                var sensitivity by remember { mutableFloatStateOf(1.35f) }
                var naturalScroll by remember { mutableStateOf(true) }
                var apps by remember { mutableStateOf(linxEnv.discoverApps()) }
                val runningApps = remember { mutableStateListOf<RunningLinxApp>() }

                var terminalSnap by remember { mutableStateOf(terminalGrid.snapshot()) }
                var shellRunning by remember { mutableStateOf(false) }
                var shellLabel by remember { mutableStateOf("Linx Native PTY") }
                var rootfsInstalled by remember { mutableStateOf(linxEnv.isRootfsInstalled()) }
                var installStatusText by remember { mutableStateOf("") }
                var isInstallingBundle by remember { mutableStateOf(false) }

                fun refreshProbe() {
                    scope.launch {
                        val report = withContext(Dispatchers.IO) {
                            LinxProbeBridge.runProbe(linxEnv.privateBinDir.absolutePath)
                        }
                        probeReport = report
                        rootfsInstalled = linxEnv.isRootfsInstalled()
                        apps = linxEnv.discoverApps()
                    }
                }

                fun startOrRestartShell() {
                    ptySession?.stop()
                    terminalGrid.reset()
                    rootfsInstalled = linxEnv.isRootfsInstalled()
                    val banner = buildString {
                        append("\u001B[1;36m=== LINX FULL-TUI TERMINAL (Zero-PRoot PTY) ===\u001B[0m\r\n")
                        append("\u001B[32mRootFS:\u001B[0m ${if (rootfsInstalled) "Arch ARM64 glibc + liblinx_vfs.so (Active)" else "Slim Core (/system/bin/sh)"}\r\n")
                        append("\u001B[90mKetuk layar untuk mengetik langsung (mendukung agy, nano, htop, bash).\u001B[0m\r\n\r\n")
                    }
                    terminalGrid.append(banner)
                    terminalSnap = terminalGrid.snapshot()

                    val (cmd, args) = linxEnv.resolveShellCommand()
                    shellLabel = if (rootfsInstalled) "Arch ARM64 bash" else "Linx PTY"

                    lateinit var session: LinxPtySession
                    session = LinxPtySession(
                        onOutput = { chunk ->
                            if (ptySession !== session) return@LinxPtySession
                            terminalGrid.append(chunk)
                            val snap = terminalGrid.snapshot()
                            runOnUiThread { terminalSnap = snap }
                        },
                        onExit = { code ->
                            if (ptySession !== session) return@LinxPtySession
                            terminalGrid.append("\r\n\u001B[33m[Process exited with code $code]\u001B[0m\r\n")
                            val snap = terminalGrid.snapshot()
                            runOnUiThread {
                                shellRunning = false
                                terminalSnap = snap
                                runningApps.removeAll { it.id == "terminal" }
                            }
                        }
                    )
                    ptySession = session
                    val cwdDir = if (rootfsInstalled) {
                        java.io.File(linxEnv.rootfsDir, "home/linx").apply { mkdirs() }.absolutePath
                    } else {
                        linxEnv.homeDir.absolutePath
                    }
                    val started = session.start(
                        cmd = cmd,
                        args = args,
                        env = linxEnv.buildShellEnvironment(),
                        cwd = cwdDir,
                        rows = terminalGrid.rows,
                        cols = terminalGrid.cols
                    )
                    shellRunning = started
                    if (started) {
                        runningApps.removeAll { it.id == "terminal" }
                        runningApps.add(
                            RunningLinxApp(
                                id = "terminal",
                                name = "Terminal",
                                statusText = "PTY pid ${session.pid}",
                                iconType = AppIconType.TERMINAL
                            )
                        )
                    }
                }

                val bundlePicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument()
                ) { uri: Uri? ->
                    if (uri == null) return@rememberLauncherForActivityResult
                    scope.launch {
                        isInstallingBundle = true
                        installStatusText = "Membuka arsip .tar.gz..."
                        val result = withContext(Dispatchers.IO) {
                            contentResolver.openInputStream(uri)?.use { stream ->
                                RuntimeInstaller.extractTarGz(stream, linxEnv.rootfsDir) { prog ->
                                    runOnUiThread {
                                        installStatusText = "Ekstrak ${prog.entriesExtracted} file: ${prog.currentEntry}"
                                    }
                                }
                            } ?: dev.linx.app.runtime.InstallResult(false, 0, "", "Gagal membuka stream file.")
                        }
                        isInstallingBundle = false
                        rootfsInstalled = linxEnv.isRootfsInstalled()
                        apps = linxEnv.discoverApps()
                        installStatusText = if (result.success) {
                            "SUKSES (${result.entriesExtracted} file) • SHA256: ${result.sha256Hex.take(16)}..."
                        } else {
                            result.message
                        }
                        if (result.success && rootfsInstalled) {
                            startOrRestartShell()
                        }
                    }
                }

                fun launchSurface(app: LinxAppEntry) {
                    if (runningApps.none { it.id == app.id }) {
                        runningApps.add(
                            RunningLinxApp(
                                id = app.id,
                                name = app.name,
                                statusText = "${profile.label} • Trackpad",
                                iconType = app.iconType
                            )
                        )
                    }
                    val surfaceIntent = Intent(this@MainActivity, LinxSurfaceActivity::class.java).apply {
                        putExtra(LinxSurfaceActivity.EXTRA_APP_ID, app.id)
                        putExtra(LinxSurfaceActivity.EXTRA_APP_NAME, app.name)
                        putExtra(LinxSurfaceActivity.EXTRA_SENSITIVITY, sensitivity)
                        putExtra(LinxSurfaceActivity.EXTRA_NATURAL_SCROLL, naturalScroll)
                    }
                    startActivity(surfaceIntent)
                }

                LaunchedEffect(Unit) {
                    refreshProbe()
                    startOrRestartShell()
                }

                Scaffold(
                    containerColor = LinxColors.Bg,
                    bottomBar = {
                        NavigationBar(containerColor = LinxColors.Surface) {
                            val navColors = NavigationBarItemDefaults.colors(
                                selectedIconColor = LinxColors.Cyan,
                                selectedTextColor = LinxColors.Cyan,
                                unselectedIconColor = LinxColors.TextSecondary,
                                unselectedTextColor = LinxColors.TextSecondary,
                                indicatorColor = LinxColors.Cyan.copy(alpha = 0.14f)
                            )
                            NavigationBarItem(
                                selected = selectedTab == 0,
                                onClick = { selectedTab = 0 },
                                icon = { Icon(Icons.Rounded.Apps, contentDescription = "Home") },
                                label = { Text("Home", fontSize = 11.sp) },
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
                                icon = { Icon(Icons.Rounded.Memory, contentDescription = "Diagnostics") },
                                label = { Text("Diagnostics", fontSize = 11.sp) },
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
                                runningApps = runningApps,
                                profile = profile,
                                rootfsInstalled = rootfsInstalled,
                                onLaunchApp = { app ->
                                    if (app.id == "terminal") {
                                        selectedTab = 1
                                    } else {
                                        launchSurface(app)
                                    }
                                },
                                onSwitchRunningApp = { running ->
                                    if (running.id == "terminal") {
                                        selectedTab = 1
                                    } else {
                                        val match = apps.firstOrNull { it.id == running.id }
                                        if (match != null) launchSurface(match)
                                    }
                                },
                                onCloseRunningApp = { running ->
                                    if (running.id == "terminal") {
                                        ptySession?.stop()
                                        shellRunning = false
                                    }
                                    runningApps.removeAll { it.id == running.id }
                                },
                                onOpenDiagnostics = { selectedTab = 2 }
                            )
                            1 -> TerminalScreen(
                                snapshot = terminalSnap,
                                isRunning = shellRunning,
                                shellLabel = shellLabel,
                                onSendInput = { text -> ptySession?.write(text) },
                                onSendRawBytes = { bytes -> ptySession?.writeBytes(bytes) },
                                onResize = { r, c ->
                                    terminalGrid.resize(r, c)
                                    ptySession?.resize(r, c)
                                    terminalSnap = terminalGrid.snapshot()
                                },
                                onClear = {
                                    terminalGrid.reset()
                                    terminalSnap = terminalGrid.snapshot()
                                },
                                onRestart = { startOrRestartShell() },
                                onCopyAll = { terminalGrid.plainTextAll() }
                            )
                            2 -> DiagnosticsScreen(
                                probe = probeReport,
                                profile = profile,
                                rootfsInstalled = rootfsInstalled,
                                installStatusText = installStatusText,
                                isInstallingBundle = isInstallingBundle,
                                trackpadSensitivity = sensitivity,
                                naturalScroll = naturalScroll,
                                onSelectProfile = { profile = it },
                                onImportBundle = { bundlePicker.launch(arrayOf("*/*")) },
                                onSensitivityChange = { sensitivity = it },
                                onNaturalScrollChange = { naturalScroll = it },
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntentTab(intent)
    }

    private fun handleIntentTab(intent: Intent?) {
        if (intent == null) return
        val tabExtra = intent.getIntExtra(EXTRA_OPEN_TAB, -1)
        if (tabExtra in 0..2) {
            selectedTabState.intValue = tabExtra
            return
        }
        when (intent.data?.host) {
            "terminal" -> selectedTabState.intValue = 1
            "diagnostics" -> selectedTabState.intValue = 2
            "home" -> selectedTabState.intValue = 0
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ptySession?.stop()
    }
}
