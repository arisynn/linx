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
    ECO("Eco", 960, 540, 30, "540p · 30 Hz"),
    BALANCED("Balanced", 1280, 720, 60, "720p · 60 Hz"),
    PERFORMANCE("Performance", 1920, 1080, 60, "1080p · 60 Hz")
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
        return resolveLdLoader() != null && resolveBashBinary() != null
    }

    fun isX11Installed(): Boolean {
        return File(rootfsDir, "usr/bin/Xvfb").exists() && File(rootfsDir, "usr/bin/linx-wm").exists()
    }

    fun isFirefoxInstalled(): Boolean {
        return File(rootfsDir, "usr/lib/firefox/firefox").exists() ||
            File(rootfsDir, "usr/bin/firefox").exists()
    }

    fun resolveLdLoader(): File? {
        return listOf(
            File(rootfsDir, "usr/lib/ld-linux-aarch64.so.1"),
            File(rootfsDir, "lib/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() }
    }

    fun resolveBashBinary(): File? {
        return listOf(
            File(rootfsDir, "usr/bin/bash"),
            File(rootfsDir, "bin/bash")
        ).firstOrNull { it.exists() }
    }

    fun buildShellEnvironment(): Array<String> {
        ensureDirectories()
        val rootfsReady = isRootfsInstalled()
        val path = buildString {
            if (rootfsReady) {
                append("/usr/local/bin:/usr/bin:/bin:")
            }
            append(privateBinDir.absolutePath)
            append(":/system/bin:/system/xbin")
        }
        val env = mutableListOf(
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "HOME=${if (rootfsReady) "/home/linx" else homeDir.absolutePath}",
            "TMPDIR=${if (rootfsReady) "/tmp" else tmpDir.absolutePath}",
            "LINX_HOME=${filesDir.absolutePath}",
            "LINX_ROOTFS=${rootfsDir.absolutePath}",
            "LINX_BIN=${privateBinDir.absolutePath}",
            "LINX_AUDIO_SOCK=${File(tmpDir, "linx_audio.sock").absolutePath}",
            "DISPLAY=:0",
            "PATH=$path",
            "LANG=C.UTF-8",
            "GLIBC_TUNABLES=glibc.pthread.rseq=0",
            "VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
            "MESA_LOADER_DRIVER_OVERRIDE=zink",
            "GALLIUM_DRIVER=zink",
            "LIBGL_ALWAYS_SOFTWARE=0",
            "TU_DEBUG=noconform",
            "SSL_CERT_FILE=${rootfsDir.absolutePath}/etc/ssl/certs/ca-certificates.crt",
            "PS1=\\[\\e[1;36m\\]linx\\[\\e[0m\\]:\\[\\e[1;32m\\]\\w\\[\\e[0m\\]\\$ "
        )
        if (rootfsReady) {
            val preloadLibs = listOf(
                File(rootfsDir, "usr/lib/liblinx_vfs.so"),
                File(rootfsDir, "usr/lib/libandroid-shmem.so")
            ).filter { it.exists() }.joinToString(":") { it.absolutePath }
            if (preloadLibs.isNotEmpty()) {
                env.add("LD_PRELOAD=$preloadLibs")
            }
            env.add("LD_LIBRARY_PATH=${rootfsDir.absolutePath}/usr/lib:${rootfsDir.absolutePath}/lib")
        }
        return env.toTypedArray()
    }

    fun resolveShellCommand(): Pair<String, Array<String>> {
        val ldSo = resolveLdLoader()
        val bash = resolveBashBinary()
        if (ldSo != null && bash != null) {
            val preloads = listOf(
                File(rootfsDir, "usr/lib/liblinx_vfs.so"),
                File(rootfsDir, "usr/lib/libandroid-shmem.so")
            ).filter { it.exists() }.joinToString(":") { it.absolutePath }
            val args = mutableListOf(
                ldSo.absolutePath,
                "--argv0",
                "-bash",
                "--library-path",
                "${rootfsDir.absolutePath}/usr/lib:${rootfsDir.absolutePath}/lib"
            )
            if (preloads.isNotEmpty()) {
                args.add("--preload")
                args.add(preloads)
            }
            args.add(bash.absolutePath)
            args.add("-i")
            return ldSo.absolutePath to args.toTypedArray()
        }
        return "/system/bin/sh" to arrayOf("/system/bin/sh", "-i")
    }

    /**
     * Launches a command inside the Linx Linux environment (e.g. starting X11 + Firefox).
     */
    fun runLinuxCommandAsync(script: String): Process? {
        val ldSo = resolveLdLoader() ?: return null
        val bash = resolveBashBinary() ?: return null
        val preloads = listOf(
            File(rootfsDir, "usr/lib/liblinx_vfs.so"),
            File(rootfsDir, "usr/lib/libandroid-shmem.so")
        ).filter { it.exists() }.joinToString(":") { it.absolutePath }

        val cmd = mutableListOf(
            ldSo.absolutePath,
            "--library-path",
            "${rootfsDir.absolutePath}/usr/lib:${rootfsDir.absolutePath}/lib"
        )
        if (preloads.isNotEmpty()) {
            cmd.add("--preload")
            cmd.add(preloads)
        }
        cmd.add(bash.absolutePath)
        cmd.add("-c")
        cmd.add(script)

        val pb = ProcessBuilder(cmd)
        val envMap = pb.environment()
        envMap.clear()
        for (entry in buildShellEnvironment()) {
            val eq = entry.indexOf('=')
            if (eq > 0) envMap[entry.substring(0, eq)] = entry.substring(eq + 1)
        }
        val homeInRoot = File(rootfsDir, "home/linx").apply { mkdirs() }
        pb.directory(homeInRoot)
        pb.redirectErrorStream(true)
        return runCatching { pb.start() }.getOrNull()
    }

    fun discoverApps(): List<LinxAppEntry> {
        val apps = mutableListOf(
            LinxAppEntry(
                id = "firefox",
                name = "Firefox",
                subtitle = if (isFirefoxInstalled()) "Browser" else "Tap to install",
                execCommand = "/usr/bin/linx-firefox",
                isBuiltIn = true,
                isInstalled = isFirefoxInstalled(),
                iconType = AppIconType.FIREFOX
            ),
            LinxAppEntry(
                id = "terminal",
                name = "Terminal",
                subtitle = "Shell",
                execCommand = "builtin:terminal",
                isBuiltIn = true,
                isInstalled = true,
                iconType = AppIconType.TERMINAL
            ),
            LinxAppEntry(
                id = "display",
                name = "Display",
                subtitle = if (isX11Installed()) "Active" else "Surface",
                execCommand = "builtin:surface",
                isBuiltIn = true,
                isInstalled = true,
                iconType = AppIconType.TRACKPAD_LAB
            )
        )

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
            subtitle = "App",
            execCommand = exec!!,
            isBuiltIn = false,
            isInstalled = true,
            iconType = AppIconType.GENERIC
        )
    }
}
