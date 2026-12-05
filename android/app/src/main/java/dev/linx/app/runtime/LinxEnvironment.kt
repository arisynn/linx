package dev.linx.app.runtime

import android.content.Context
import java.io.File

enum class PerformanceProfile(
    val label: String,
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val summary: String
) {
    ECO("Eco", 960, 540, 30, "540p • 30 FPS • Hemat daya & adem"),
    BALANCED("Balanced", 1280, 720, 60, "720p • 60 FPS • Seimbang harian"),
    PERFORMANCE("Performance", 1920, 1080, 60, "1080p • 60 FPS • Tajam penuh")
}

data class LinxAppEntry(
    val id: String,
    val name: String,
    val subtitle: String,
    val execCommand: String,
    val isBuiltIn: Boolean = false,
    val isInstalled: Boolean = true,
    val iconType: AppIconType = AppIconType.GENERIC
)

enum class AppIconType {
    FIREFOX,
    TERMINAL,
    TRACKPAD_LAB,
    GENERIC
}

data class RunningLinxApp(
    val id: String,
    val name: String,
    val statusText: String,
    val iconType: AppIconType
)

class LinxEnvironment(context: Context) {
    val filesDir: File = context.filesDir
    val rootfsDir: File = File(filesDir, "rootfs")
    val privateBinDir: File = File(filesDir, "bin")
    val homeDir: File = File(filesDir, "home")
    val tmpDir: File = File(filesDir, "tmp")
    val logsDir: File = File(filesDir, "logs")
    val stagingDir: File = File(filesDir, "staging")

    fun ensureDirectories() {
        listOf(rootfsDir, privateBinDir, homeDir, tmpDir, logsDir, stagingDir).forEach { dir ->
            if (!dir.exists()) dir.mkdirs()
        }
    }

    fun isRootfsInstalled(): Boolean {
        val ldSo = File(rootfsDir, "lib/ld-linux-aarch64.so.1")
        val bash = File(rootfsDir, "bin/bash")
        return ldSo.exists() && bash.exists()
    }

    fun isFirefoxInstalled(): Boolean {
        val ff = File(rootfsDir, "usr/bin/firefox")
        return ff.exists()
    }

    fun buildShellEnvironment(): Array<String> {
        ensureDirectories()
        val path = buildString {
            append(privateBinDir.absolutePath)
            if (isRootfsInstalled()) {
                append(":/usr/local/bin:/usr/bin:/bin")
            }
            append(":/system/bin:/system/xbin")
        }
        val env = mutableListOf(
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "HOME=${homeDir.absolutePath}",
            "TMPDIR=${tmpDir.absolutePath}",
            "LINX_HOME=${filesDir.absolutePath}",
            "LINX_ROOTFS=${rootfsDir.absolutePath}",
            "LINX_BIN=${privateBinDir.absolutePath}",
            "PATH=$path",
            "LANG=en_US.UTF-8",
            "PS1=\\[\\e[1;36m\\]linx\\[\\e[0m\\]:\\[\\e[1;32m\\]\\w\\[\\e[0m\\]\\$ "
        )
        val vfsLib = File(privateBinDir, "liblinx_vfs.so")
        if (isRootfsInstalled() && vfsLib.exists()) {
            env.add("LD_PRELOAD=${vfsLib.absolutePath}")
        }
        return env.toTypedArray()
    }

    fun resolveShellCommand(): Pair<String, Array<String>> {
        val ldSo = File(rootfsDir, "lib/ld-linux-aarch64.so.1")
        val bash = File(rootfsDir, "bin/bash")
        if (ldSo.exists() && bash.exists()) {
            return ldSo.absolutePath to arrayOf(
                ldSo.absolutePath,
                "--library-path",
                "${rootfsDir.absolutePath}/lib:${rootfsDir.absolutePath}/usr/lib",
                bash.absolutePath,
                "-l"
            )
        }
        return "/system/bin/sh" to arrayOf("/system/bin/sh", "-i")
    }

    fun discoverApps(): List<LinxAppEntry> {
        val apps = mutableListOf(
            LinxAppEntry(
                id = "firefox",
                name = "Firefox",
                subtitle = if (isFirefoxInstalled()) "Linux Desktop ARM64 • GPU" else "Menunggu bundle M4",
                execCommand = "/usr/bin/firefox",
                isBuiltIn = true,
                isInstalled = isFirefoxInstalled(),
                iconType = AppIconType.FIREFOX
            ),
            LinxAppEntry(
                id = "terminal",
                name = "Terminal",
                subtitle = if (isRootfsInstalled()) "Arch ARM64 glibc • Zero PRoot" else "Linx Native PTY Shell",
                execCommand = "builtin:terminal",
                isBuiltIn = true,
                isInstalled = true,
                iconType = AppIconType.TERMINAL
            ),
            LinxAppEntry(
                id = "trackpad_lab",
                name = "Surface & Trackpad",
                subtitle = "Uji trackpad laptop & App Switcher",
                execCommand = "builtin:surface_lab",
                isBuiltIn = true,
                isInstalled = true,
                iconType = AppIconType.TRACKPAD_LAB
            )
        )

        // Discover user-installed Linux GUI apps from $LINX_ROOTFS/usr/share/applications/*.desktop
        val desktopDir = File(rootfsDir, "usr/share/applications")
        if (desktopDir.isDirectory) {
            desktopDir.listFiles { f -> f.extension == "desktop" }?.sortedBy { it.name }?.forEach { file ->
                val parsed = parseDesktopEntry(file)
                if (parsed != null && apps.none { it.id == parsed.id }) {
                    apps.add(parsed)
                }
            }
        }
        return apps
    }

    private fun parseDesktopEntry(file: File): LinxAppEntry? {
        var name: String? = null
        var exec: String? = null
        var noDisplay = false
        var inMainSection = false
        runCatching {
            file.forEachLine { raw ->
                val line = raw.trim()
                if (line.startsWith("[")) {
                    inMainSection = line == "[Desktop Entry]"
                } else if (inMainSection) {
                    when {
                        line.startsWith("Name=") && name == null -> name = line.substringAfter("Name=")
                        line.startsWith("Exec=") && exec == null -> exec = line.substringAfter("Exec=").substringBefore(" %")
                        line.equals("NoDisplay=true", ignoreCase = true) -> noDisplay = true
                    }
                }
            }
        }
        if (noDisplay || name.isNullOrBlank() || exec.isNullOrBlank()) return null
        val id = file.nameWithoutExtension.lowercase()
        return LinxAppEntry(
            id = id,
            name = name!!,
            subtitle = "Linux ARM64 App",
            execCommand = exec!!,
            isBuiltIn = false,
            isInstalled = true,
            iconType = AppIconType.GENERIC
        )
    }
}
