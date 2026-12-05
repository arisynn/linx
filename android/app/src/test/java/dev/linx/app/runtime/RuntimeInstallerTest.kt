package dev.linx.app.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class RuntimeInstallerTest {

    @Test
    fun relativizesAbsoluteFhsSymlinks() {
        assertEquals(
            "../xkeyboard-config-2",
            RuntimeInstaller.relativizeFhsSymlink("usr/share/X11/xkb", "/usr/share/xkeyboard-config-2")
        )
        assertEquals(
            "../lib/firefox/firefox",
            RuntimeInstaller.relativizeFhsSymlink("usr/bin/firefox", "/usr/lib/firefox/firefox")
        )
        assertEquals(
            "../etc/ca-certificates/trust-source",
            RuntimeInstaller.relativizeFhsSymlink("usr/trust", "/etc/ca-certificates/trust-source")
        )
    }

    @Test
    fun preservesRelativeAndNonFhsSymlinks() {
        assertEquals(
            "bash",
            RuntimeInstaller.relativizeFhsSymlink("usr/bin/sh", "bash")
        )
        assertEquals(
            "/dev/null",
            RuntimeInstaller.relativizeFhsSymlink("etc/machine-id", "/dev/null")
        )
        assertEquals(
            "/proc/self/mounts",
            RuntimeInstaller.relativizeFhsSymlink("etc/mtab", "/proc/self/mounts")
        )
    }
}
