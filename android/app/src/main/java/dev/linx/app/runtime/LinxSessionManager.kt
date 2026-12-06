package dev.linx.app.runtime

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.linx.app.nativebridge.LinxPtySession
import dev.linx.app.terminal.Vt100GridTerminal
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Process-lifetime session holder so Terminal PTY, pkg installs, and background
 * Linux apps survive Activity recreation, app switching, and screen lock.
 */
object LinxSessionManager {
    val terminalGrid = Vt100GridTerminal(initialRows = 32, initialCols = 80)

    private var ptySession: LinxPtySession? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val publishScheduled = AtomicBoolean(false)
    @Volatile
    private var lastPublishMs: Long = 0L

    private val _terminalSnap = MutableStateFlow(terminalGrid.snapshot())
    val terminalSnap: StateFlow<Vt100GridTerminal.Snapshot> = _terminalSnap.asStateFlow()

    private val _shellRunning = MutableStateFlow(false)
    val shellRunning: StateFlow<Boolean> = _shellRunning.asStateFlow()

    private val _shellLabel = MutableStateFlow("sh")
    val shellLabel: StateFlow<String> = _shellLabel.asStateFlow()

    private val _terminalFontSizeSp = MutableStateFlow(12f)
    val terminalFontSizeSp: StateFlow<Float> = _terminalFontSizeSp.asStateFlow()

    fun setTerminalFontSizeSp(size: Float) {
        _terminalFontSizeSp.value = size.coerceIn(8f, 24f)
    }

    private fun scheduleSnapshotPublish() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastPublishMs >= 16L) {
            lastPublishMs = now
            _terminalSnap.value = terminalGrid.snapshot()
            return
        }
        if (publishScheduled.compareAndSet(false, true)) {
            val delayMs = (16L - (now - lastPublishMs)).coerceIn(4L, 16L)
            mainHandler.postDelayed({
                publishScheduled.set(false)
                lastPublishMs = android.os.SystemClock.uptimeMillis()
                _terminalSnap.value = terminalGrid.snapshot()
            }, delayMs)
        }
    }

    @Synchronized
    fun ensureStarted(context: Context, env: LinxEnvironment) {
        if (ptySession?.isRunning == true) {
            LinxAudioSession.ensureStarted(context, env)
            return
        }
        startOrRestartShell(context, env)
    }

    @Synchronized
    fun startOrRestartShell(context: Context, env: LinxEnvironment) {
        LinxAudioSession.ensureStarted(context, env)
        ptySession?.stop()
        terminalGrid.reset()
        val rootfsReady = env.isRootfsInstalled()
        val (cmd, args) = env.resolveShellCommand()
        _shellLabel.value = if (rootfsReady) "bash" else "sh"

        lateinit var session: LinxPtySession
        session = LinxPtySession(
            onOutput = { chunk ->
                if (ptySession !== session) return@LinxPtySession
                terminalGrid.append(chunk)
                scheduleSnapshotPublish()
            },
            onExit = { code ->
                if (ptySession !== session) return@LinxPtySession
                terminalGrid.append("\r\n\u001B[33m[Exited: $code]\u001B[0m\r\n")
                _terminalSnap.value = terminalGrid.snapshot()
                _shellRunning.value = false
            }
        )
        ptySession = session

        val cwdDir = if (rootfsReady) {
            File(env.rootfsDir, "home/linx").apply { mkdirs() }.absolutePath
        } else {
            env.homeDir.absolutePath
        }
        val started = session.start(
            cmd = cmd,
            args = args,
            env = env.buildShellEnvironment(),
            cwd = cwdDir,
            rows = terminalGrid.rows,
            cols = terminalGrid.cols
        )
        _shellRunning.value = started
        if (!rootfsReady) {
            terminalGrid.append(
                "\u001B[1;36mLinx v2.1.0\u001B[0m · PRoot-free ARM64 Linux\r\n" +
                "Belum ada distro terpasang. Ketik langsung di sini:\r\n" +
                "  \u001B[1;32mlinx install ubuntu\u001B[0m   (~30 MB · Ubuntu 24.04 ARM64)\r\n" +
                "  \u001B[1;32mlinx install arch\u001B[0m     (~178 MB · Arch Linux ARM64)\r\n" +
                "Swipe atas tombol ESC (MENU) atau tepi kiri untuk buka sidebar.\r\n\r\n"
            )
        }
        _terminalSnap.value = terminalGrid.snapshot()

    }

    fun appendTerminalText(text: String) {
        terminalGrid.append(text)
        scheduleSnapshotPublish()
    }

    fun writeInput(text: String) {
        ptySession?.write(text)
    }

    fun pasteText(rawText: String) {
        if (rawText.isEmpty()) return
        val payload = if (_terminalSnap.value.bracketedPaste) {
            // Preserve \n inside Bracketed Paste (?2004h) so TUIs (agy/vim/bash) never auto-submit on paste
            val normalized = rawText.replace("\r\n", "\n").replace("\r", "\n")
            "\u001B[200~$normalized\u001B[201~"
        } else {
            rawText.replace("\r\n", "\r").replace("\n", "\r")
        }
        ptySession?.write(payload)
    }

    fun writeRawBytes(bytes: ByteArray) {
        ptySession?.writeBytes(bytes)
    }

    fun resize(rows: Int, cols: Int) {
        terminalGrid.resize(rows, cols)
        ptySession?.resize(rows, cols)
        _terminalSnap.value = terminalGrid.snapshot()
    }

    fun clearTerminal() {
        terminalGrid.reset()
        _terminalSnap.value = terminalGrid.snapshot()
    }

    fun copyAllText(): String = terminalGrid.plainTextAll()

    fun extractUrls(): List<String> = terminalGrid.extractUrls()

    @Synchronized
    fun stopAll(context: Context) {
        ptySession?.stop()
        ptySession = null
        _shellRunning.value = false
        LinxAudioSession.stop()
        runCatching { LinxSessionService.stop(context.applicationContext) }
    }
}
