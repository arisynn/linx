package dev.linx.app.nativebridge

import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

class LinxPtySession(
    private val onOutput: (String) -> Unit,
    private val onExit: (Int) -> Unit
) {
    companion object {
        init {
            System.loadLibrary("linx_engine")
        }

        @JvmStatic
        external fun nativeCreateSubprocess(
            cmd: String,
            args: Array<String>,
            env: Array<String>,
            cwd: String,
            rows: Int,
            cols: Int,
            outPid: IntArray
        ): Int

        @JvmStatic
        external fun nativeSetPtyWindowSize(fd: Int, rows: Int, cols: Int)

        @JvmStatic
        external fun nativeRead(fd: Int, buffer: ByteArray): Int

        @JvmStatic
        external fun nativeWrite(fd: Int, data: ByteArray, length: Int): Int

        @JvmStatic
        external fun nativeWaitFor(pid: Int): Int

        @JvmStatic
        external fun nativeKillProcess(pid: Int, sig: Int)

        @JvmStatic
        external fun nativeCloseFd(fd: Int)
    }

    @Volatile
    private var masterFd: Int = -1

    @Volatile
    private var childPid: Int = -1

    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    val isRunning: Boolean
        get() = running.get()

    val pid: Int
        get() = childPid

    fun start(
        cmd: String,
        args: Array<String>,
        env: Array<String>,
        cwd: String,
        rows: Int = 32,
        cols: Int = 80
    ): Boolean {
        if (running.get()) return true

        val pidOut = IntArray(1) { -1 }
        val fd = nativeCreateSubprocess(cmd, args, env, cwd, rows, cols, pidOut)
        if (fd < 0 || pidOut[0] <= 0) {
            return false
        }

        masterFd = fd
        childPid = pidOut[0]
        running.set(true)

        readerThread = Thread({
            val buf = ByteArray(4096)
            while (running.get()) {
                val n = nativeRead(masterFd, buf)
                if (n > 0) {
                    val chunk = String(buf, 0, n, StandardCharsets.UTF_8)
                    onOutput(chunk)
                } else {
                    break
                }
            }
            val exitCode = nativeWaitFor(childPid)
            cleanupInternal()
            onExit(exitCode)
        }, "LinxPtyReader-$childPid").apply {
            isDaemon = true
            start()
        }
        return true
    }

    fun write(text: String) {
        val fd = masterFd
        if (!running.get() || fd < 0) return
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.isNotEmpty()) {
            nativeWrite(fd, bytes, bytes.size)
        }
    }

    fun writeBytes(bytes: ByteArray) {
        val fd = masterFd
        if (!running.get() || fd < 0 || bytes.isEmpty()) return
        nativeWrite(fd, bytes, bytes.size)
    }

    fun resize(rows: Int, cols: Int) {
        val fd = masterFd
        if (running.get() && fd >= 0) {
            nativeSetPtyWindowSize(fd, rows.coerceAtLeast(8), cols.coerceAtLeast(20))
        }
    }

    fun stop() {
        val pidVal = childPid
        running.set(false)
        if (pidVal > 0) {
            nativeKillProcess(pidVal, 15) // SIGTERM
        }
        cleanupInternal()
    }

    private fun cleanupInternal() {
        running.set(false)
        val fd = masterFd
        masterFd = -1
        if (fd >= 0) {
            nativeCloseFd(fd)
        }
        childPid = -1
    }
}
