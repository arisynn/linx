package dev.linx.app.runtime

import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import dev.linx.app.nativebridge.LinxSurfaceBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

object LinxScreenShare {
    private val _url = MutableStateFlow<String?>(null)
    val url = _url.asStateFlow()
    private var session: DesktopShare? = null

    @Synchronized
    fun start(context: Context, env: LinxEnvironment, width: Int, height: Int): String? {
        if (session != null) return null
        return runCatching {
            val manager = context.getSystemService(ConnectivityManager::class.java)
                ?: error("Network details are unavailable.")
            @Suppress("DEPRECATION")
            val address = manager.allNetworks.asSequence().mapNotNull { network ->
                val capabilities = manager.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
                manager.getLinkProperties(network)?.linkAddresses?.map { it.address }
                    ?.filterIsInstance<Inet4Address>()?.firstOrNull { !it.isLoopbackAddress }
            }.firstOrNull() ?: error("Connect this phone to Wi-Fi or Ethernet to share the desktop.")

            val server = DesktopShare(address, env.tmpDir, width, height)
            try {
                server.start()
            } catch (failure: Throwable) {
                server.close()
                throw failure
            }
            session = server
            _url.value = server.url
        }.exceptionOrNull()?.let { it.message ?: "Could not start desktop sharing." }
    }

    @Synchronized
    fun updateViewport(width: Int, height: Int) {
        session?.viewport = width to height
    }

    @Synchronized
    fun stop() {
        session?.close()
        session = null
        _url.value = null
    }
}

internal class DesktopShare(address: Inet4Address, directory: File, width: Int, height: Int) {
    @Volatile var viewport = width to height

    private val framebuffer = File(directory, "fb/Xvfb_screen0").absolutePath
    private val cursor = File(directory, "linx_cursor.bin").absolutePath
    private val closed = AtomicBoolean(false)
    @Volatile private var acceptThread: Thread? = null
    private val clients = ConcurrentHashMap.newKeySet<Socket>()
    private val workers = ThreadPoolExecutor(0, 4, 15, TimeUnit.SECONDS, SynchronousQueue())
    private val server = ServerSocket().apply {
        try {
            bind(InetSocketAddress(address, 0), 8)
        } catch (error: Exception) {
            close()
            throw error
        }
    }
    private val token = ByteArray(18).apply { SecureRandom().nextBytes(this) }
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    val url = "http://${address.hostAddress}:${server.localPort}/$token/"

    fun start() {
        acceptThread = thread(name = "Linx screen share") {
            try {
                while (!closed.get()) {
                    val client = server.accept()
                    clients.add(client)
                    try {
                        if (closed.get()) client.close()
                        workers.execute {
                            try {
                                client.use { serve(it) }
                            } catch (_: IOException) {
                                // A viewer can disconnect at any time.
                            } finally {
                                clients.remove(client)
                            }
                        }
                    } catch (_: RejectedExecutionException) {
                        client.close()
                        clients.remove(client)
                    }
                }
            } catch (_: IOException) {
                // Closing the listener interrupts accept().
            }
        }
    }

    fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { server.close() }
        for (client in clients) runCatching { client.close() }
        workers.shutdownNow()
        runCatching { acceptThread?.join(500L) }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 3500
        val input = BufferedInputStream(client.getInputStream())
        val path = readLine(input)?.split(' ', limit = 3)?.let {
            if (it.size == 3 && it[0] == "GET" && it[2].startsWith("HTTP/1.")) it[1] else null
        } ?: return

        var headersComplete = false
        for (header in 0 until 32) {
            val line = readLine(input) ?: return
            if (line.isEmpty()) {
                headersComplete = true
                break
            }
        }
        if (!headersComplete) return
        val out = BufferedOutputStream(client.getOutputStream(), 32768)
        when (path) {
            "/$token/" -> {
                val page = """<!doctype html><html lang="en"><meta charset="utf-8">
                    <meta name="viewport" content="width=device-width,initial-scale=1">
                    <title>Linx desktop</title><style>
                    html,body{margin:0;width:100%;height:100%;background:#0d1625}
                    img{display:block;width:100%;height:100%;object-fit:contain}</style>
                    <img src="frames" alt="Live Linx desktop"></html>""".encodeToByteArray()
                out.write("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${page.size}\r\n$HEADERS\r\n".encodeToByteArray())
                out.write(page)
                out.flush()
            }
            "/$token/frames" -> stream(out)
            else -> {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n$HEADERS\r\n".encodeToByteArray())
                out.flush()
            }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val line = StringBuilder()
        while (line.length < 2048) {
            val value = input.read()
            when (value) {
                -1 -> return null
                '\n'.code -> return line.toString().trimEnd('\r')
                else -> line.append(value.toChar())
            }
        }
        return null
    }

    private fun stream(out: BufferedOutputStream) {
        out.write("HTTP/1.1 200 OK\r\nContent-Type: multipart/x-mixed-replace; boundary=linxframe\r\n$HEADERS\r\n".encodeToByteArray())
        out.flush()
        val jpeg = ByteArrayOutputStream(96 * 1024)
        var bitmap: Bitmap? = null
        try {
            while (!closed.get() && !Thread.currentThread().isInterrupted) {
                val started = android.os.SystemClock.uptimeMillis()
                val (sourceW, sourceH) = viewport
                val longest = maxOf(sourceW, sourceH)
                val outputW = if (longest <= 1280) sourceW else sourceW * 1280 / longest
                val outputH = if (longest <= 1280) sourceH else sourceH * 1280 / longest
                val cached = bitmap
                val frame = if (cached != null && cached.width == outputW && cached.height == outputH) {
                    cached
                } else {
                    cached?.recycle()
                    Bitmap.createBitmap(outputW, outputH, Bitmap.Config.ARGB_8888).also { bitmap = it }
                }
                if (LinxSurfaceBridge.nativeCaptureDesktop(framebuffer, cursor, sourceW, sourceH, frame)) {
                    jpeg.reset()
                    frame.compress(Bitmap.CompressFormat.JPEG, 78, jpeg)
                    out.write("--linxframe\r\nContent-Type: image/jpeg\r\nContent-Length: ${jpeg.size()}\r\n\r\n".encodeToByteArray())
                    jpeg.writeTo(out)
                    out.write("\r\n".encodeToByteArray())
                    out.flush()
                }
                val delay = 83L - (android.os.SystemClock.uptimeMillis() - started)
                if (delay > 0) Thread.sleep(delay)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            bitmap?.recycle()
        }
    }

    private companion object {
        const val HEADERS = "Cache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n"
    }
}
