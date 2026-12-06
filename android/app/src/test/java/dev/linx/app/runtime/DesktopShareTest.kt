package dev.linx.app.runtime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.Socket
import java.net.URI

class DesktopShareTest {
    @Test
    fun urlIsTokenGatedAndClosesWithTheSession() {
        val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
        val share = DesktopShare(loopback, File("."), 720, 1200)
        val url = URI(share.url)
        fun request(path: String): String = Socket(url.host, url.port).use { client ->
            client.soTimeout = 2000
            client.getOutputStream().write("GET $path HTTP/1.1\r\nHost: ${url.host}\r\n\r\n".encodeToByteArray())
            client.getInputStream().bufferedReader().readText()
        }
        share.start()
        try {
            assertTrue(request("/other/").startsWith("HTTP/1.1 404"))
            val viewer = request(url.path)
            assertTrue(viewer.startsWith("HTTP/1.1 200"))
            assertTrue(viewer.contains("src=\"frames\""))
            assertTrue(viewer.contains("Referrer-Policy: no-referrer"))
        } finally {
            share.close()
        }
        assertFalse(runCatching { Socket(url.host, url.port).close() }.isSuccess)
    }
}
