package dev.linx.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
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
import dev.linx.app.terminal.AnsiTerminalBuffer
import dev.linx.app.terminal.TerminalLine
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
    private val terminalBuffer = AnsiTerminalBuffer()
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

                var terminalLines by remember { mutableStateOf<List<TerminalLine>>(emptyList()) }
                var shellRunning by remember { mutableStateOf(false) }
                var shellLabel by remember { mutableStateOf("Linx Native PTY") }

                fun refreshProbe() {
                    scope.launch {
                        val report = withContext(Dispatchers.IO) {
                            LinxProbeBridge.runProbe(linxEnv.privateBinDir.absolutePath)
                        }
                        probeReport = report
                        apps = linxEnv.discoverApps()
                    }
                }

                fun startOrRestartShell() {
                    ptySession?.stop()
                    terminalBuffer.reset()
                    val banner = buildString {
                        append("\u001B[1;36m=== LINX NATIVE TERMINAL (Zero-PRoot PTY) ===\u001B[0m\n")
                        append("\u001B[32mHome:\u001B[0m ${linxEnv.homeDir.absolutePath}\n")
                        append("\u001B[32mRootFS:\u001B[0m ${if (linxEnv.isRootfsInstalled()) "Arch ARM64 glibc (Active)" else "Slim Core M1 (/system/bin/sh)"}\n")
                        append("\u001B[90mKetik 'uname -a', 'id', 'ls -la /dev/kgsl-3d0' untuk uji cepat.\u001B[0m\n\n")
                    }
                    terminalBuffer.append(banner)
                    terminalLines = terminalBuffer.snapshot()

                    val (cmd, args) = linxEnv.resolveShellCommand()
                    shellLabel = if (linxEnv.isRootfsInstalled()) "Arch ARM64 bash" else "Linx PTY (/system/bin/sh)"

                    val session = LinxPtySession(
                        onOutput = { chunk ->
                            terminalBuffer.append(chunk)
                            val snap = terminalBuffer.snapshot()
                            runOnUiThread { terminalLines = snap }
                        },
                        onExit = { code ->
                            terminalBuffer.append("\n\u001B[33m[Process exited with code $code]\u001B[0m\n")
                            val snap = terminalBuffer.snapshot()
                            runOnUiThread {
                                shellRunning = false
                                terminalLines = snap
                                runningApps.removeAll { it.id == "terminal" }
                            }
                        }
                    )
                    ptySession = session
                    val started = session.start(
                        cmd = cmd,
                        args = args,
                        env = linxEnv.buildShellEnvironment(),
                        cwd = linxEnv.homeDir.absolutePath,
                        rows = 32,
                        cols = 80
                    )
                    shellRunning = started
                    if (started && runningApps.none { it.id == "terminal" }) {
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
                                rootfsInstalled = linxEnv.isRootfsInstalled(),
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
                                lines = terminalLines,
                                isRunning = shellRunning,
                                shellLabel = shellLabel,
                                onSendInput = { text -> ptySession?.write(text) },
                                onSendRawBytes = { bytes -> ptySession?.writeBytes(bytes) },
                                onClear = {
                                    terminalBuffer.reset()
                                    terminalLines = terminalBuffer.snapshot()
                                },
                                onRestart = { startOrRestartShell() },
                                onCopyAll = { terminalBuffer.plainTextAll() }
                            )
                            2 -> DiagnosticsScreen(
                                probe = probeReport,
                                profile = profile,
                                trackpadSensitivity = sensitivity,
                                naturalScroll = naturalScroll,
                                onSelectProfile = { profile = it },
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
