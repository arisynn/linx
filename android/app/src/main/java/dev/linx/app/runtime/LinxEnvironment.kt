package dev.linx.app.runtime

import android.content.Context
import android.os.Build
import android.os.Environment
import dev.linx.app.BuildConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class PerformanceProfile(
    val label: String,
    val width: Int,
    val height: Int,
    val targetFps: Int,
    val summary: String
) {
    ECO("Eco", 1200, 540, 30, "540p · Saving"),
    BALANCED("Balanced", 1600, 720, 60, "720p · 60 Hz"),
    PERFORMANCE("Sharp", 2000, 900, 60, "900p · Crisp");

    fun resolveWidescreen(context: Context): Pair<Int, Int> {
        val dm = context.resources.displayMetrics
        val longPx = max(dm.widthPixels, dm.heightPixels).toFloat()
        val shortPx = min(dm.widthPixels, dm.heightPixels).toFloat().coerceAtLeast(1f)
        val ratio = (longPx / shortPx).coerceIn(1.6f, 2.35f)
        val h = ((height / 8) * 8).coerceAtLeast(480)
        val rawW = (h * ratio).roundToInt()
        val w = ((rawW / 8) * 8).coerceIn(800, 2560)
        return w to h
    }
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

class LinxEnvironment(private val appContext: Context) {
    val filesDir: File = appContext.filesDir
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

    fun hasAllFilesAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            File("/sdcard/Download").canRead()
        }
    }

    fun hasMicrophoneAccess(): Boolean {
        return appContext.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
    }

    fun isShizukuInstalled(): Boolean {
        return runCatching {
            appContext.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
            true
        }.getOrDefault(false)
    }

    fun isRishReady(): Boolean {
        return File(privateBinDir, "rish_shizuku.dex").exists()
    }

    fun resolveLdLoader(): File? {
        return listOf(
            File(rootfsDir, "usr/lib/ld-linux-aarch64.so.1"),
            File(rootfsDir, "lib/ld-linux-aarch64.so.1"),
            File(rootfsDir, "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1"),
            File(rootfsDir, "lib/aarch64-linux-gnu/ld-linux-aarch64.so.1")
        ).firstOrNull { it.exists() }
    }

    fun resolveBashBinary(): File? {
        return listOf(
            File(rootfsDir, "usr/bin/bash"),
            File(rootfsDir, "bin/bash")
        ).firstOrNull { it.exists() }
    }

    // Synchronizes APK-bundled core assets (rish_shizuku.dex, linx-core-patch.tgz, host bouncers, ~/storage)
    fun syncBundledAssets() {
        ensureDirectories()

        // 1. Stage rish_shizuku.dex as read-only (0400) for Shizuku rish on Android 14-16
        runCatching {
            val dexOut = File(privateBinDir, "rish_shizuku.dex")
            if (!dexOut.exists() || dexOut.length() < 1024L) {
                if (dexOut.exists()) {
                    dexOut.setWritable(true, true)
                    dexOut.delete()
                }
                appContext.assets.open("rish_shizuku.dex").use { input ->
                    dexOut.outputStream().use { out -> input.copyTo(out) }
                }
            }
            dexOut.setWritable(false, false)
            dexOut.setReadable(false, false)
            dexOut.setReadable(true, true)
        }

        if (!isRootfsInstalled()) {
            stageBootstrapLinxCli()
            return
        }

        // 2. Auto-upgrade core VFS, linx-wm, pkg, rish, storage & Firefox launchers from the bundled core patch
        runCatching {
            val stampFile = File(filesDir, ".core_patch_version")
            val currentStamp = "${BuildConfig.VERSION_CODE}:${BuildConfig.VERSION_NAME}"
            val prevStamp = if (stampFile.exists()) stampFile.readText().trim() else ""
            if (prevStamp != currentStamp) {
                appContext.assets.open("linx-core-patch.tgz").use { stream ->
                    val res = RuntimeInstaller.extractTarGz(stream, rootfsDir)
                    if (res.success) {
                        stampFile.writeText(currentStamp)
                    }
                }
            }
        }

        // 3. Sync host bouncers for Go (agy), setup ~/storage & agy YOLO defaults, and async-patch Go faccessat2 (#439->#48)
        syncHostBouncers()
        setupStorageSymlinks()
        ensureAgySystemGuide()
        scheduleAutoPatchGoBinaries()
    }

    private fun stageBootstrapLinxCli() {
        ensureDirectories()
        runCatching {
            val hostLinx = File(privateBinDir, "linx")
            hostLinx.writeText(
                """
                #!/system/bin/sh
                TMP_DIR="${tmpDir.absolutePath}"
                REQ_FILE="${'$'}TMP_DIR/linx_bootstrap_req"
                DONE_FILE="${'$'}TMP_DIR/linx_bootstrap_done"
                case "${'$'}1" in
                    install)
                        DISTRO="${'$'}{2:-ubuntu}"
                        rm -f "${'$'}DONE_FILE"
                        echo "install:${'$'}DISTRO" > "${'$'}REQ_FILE"
                        echo "[linx] Memulai instalasi ${'$'}DISTRO..."
                        while [ ! -f "${'$'}DONE_FILE" ]; do sleep 1; done
                        ;;
                    update)
                        rm -f "${'$'}DONE_FILE"
                        echo "update" > "${'$'}REQ_FILE"
                        while [ ! -f "${'$'}DONE_FILE" ]; do sleep 1; done
                        ;;
                    storage)
                        echo "setup_storage" > "${'$'}TMP_DIR/linx_action.txt"
                        echo "[linx] Membuka izin penyimpanan Android..."
                        ;;
                    settings)
                        echo "open_settings" > "${'$'}TMP_DIR/linx_action.txt"
                        ;;
                    *)
                        echo "Linx Bootstrap CLI — Belum ada distro terpasang."
                        echo "Perintah:"
                        echo "  linx install ubuntu   Unduh & pasang Ubuntu 24.04 ARM64 (~30 MB)"
                        echo "  linx install arch     Unduh & pasang Arch Linux ARM64 (~178 MB)"
                        echo "  linx storage          Aktifkan akses /sdcard"
                        echo "  linx settings         Buka pengaturan"
                        ;;
                esac
                """.trimIndent() + "\n"
            )
            hostLinx.setExecutable(true, false)
        }
    }

    fun syncHostBouncers() {
        if (!isRootfsInstalled()) {
            stageBootstrapLinxCli()
            return
        }
        ensureDirectories()
        val bouncer = File(privateBinDir, ".linx-exec")
        val script = """
            #!/system/bin/sh
            unset LD_PRELOAD LD_LIBRARY_PATH
            TOOL="${'$'}{0##*/}"
            FILES_DIR="${filesDir.absolutePath}"
            ROOTFS="${rootfsDir.absolutePath}"
            BIN_DIR="${privateBinDir.absolutePath}"
            if [ "${'$'}{TOOL}" = "rish" ]; then
                exec "${'$'}{ROOTFS}/usr/bin/rish" "${'$'}@"
            fi
            TARGET=""
            for cand in "${'$'}{ROOTFS}/home/linx/.local/bin/${'$'}{TOOL}" "${'$'}{ROOTFS}/usr/local/bin/${'$'}{TOOL}" "${'$'}{ROOTFS}/usr/bin/${'$'}{TOOL}" "${'$'}{ROOTFS}/bin/${'$'}{TOOL}"; do
                if [ -x "${'$'}{cand}" ]; then
                    TARGET="${'$'}{cand}"
                    break
                fi
            done
            if [ -z "${'$'}{TARGET}" ]; then
                echo "linx-exec: ${'$'}{TOOL}: command not found" >&2
                exit 127
            fi
            export LINX_HOME="${'$'}{FILES_DIR}"
            export LINX_ROOTFS="${'$'}{ROOTFS}"
            export LINX_BIN="${'$'}{BIN_DIR}"
            export HOME="${'$'}{ROOTFS}/home/linx"
            export TMPDIR="${'$'}{ROOTFS}/tmp"
            export SHELL="${'$'}{BIN_DIR}/bash"
            export LINX_AUDIO_SOCK="${'$'}{FILES_DIR}/tmp/linx_audio.sock"
            export LINX_MIC_SOCK="${'$'}{FILES_DIR}/tmp/linx_mic.sock"
            export LINX_LOOPBACK_SOCK="${'$'}{FILES_DIR}/tmp/linx_loopback.sock"
            export ALSA_CONFIG_PATH="/usr/share/alsa/alsa.conf"
            export ALSA_PLUGIN_DIR="/usr/lib/alsa-lib"
            export BROWSER="${'$'}{BIN_DIR}/linx-open"
            export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS="1"
            export WEBKIT_FORCE_SANDBOX="0"
            export WEBKIT_DISABLE_DMABUF_RENDERER="1"
            export WEBKIT_DISABLE_COMPOSITING_MODE="1"
            export GIGACAGE_ENABLED="0"
            export Malloc="1"
            export JSC_useJIT="0"
            export JSC_useDFGJIT="0"
            export JSC_useFTLJIT="0"
            export JavaScriptCoreUseJIT="0"
            export GDK_BACKEND="x11"
            export QT_QPA_PLATFORM="xcb"
            export XDG_SESSION_TYPE="x11"
            export DISPLAY="${'$'}{DISPLAY:-:0}"
            export XAUTHORITY="${'$'}{XAUTHORITY:-${filesDir.absolutePath}/tmp/linx_x11_authority}"
            export LANG="C.UTF-8"
            export PATH="${'$'}{ROOTFS}/home/linx/.local/bin:/home/linx/.local/bin:/usr/local/bin:/usr/bin:/bin:${'$'}{BIN_DIR}:/system/bin:/system/xbin"
            export GLIBC_TUNABLES="glibc.pthread.rseq=0"
            export SSL_CERT_FILE="${'$'}{ROOTFS}/etc/ssl/certs/ca-certificates.crt"
            FIRST_LINE="${'$'}(head -n 1 "${'$'}{TARGET}" 2>/dev/null || true)"
            case "${'$'}{FIRST_LINE}" in
                '#!'*/system/bin/sh*)
                    exec /system/bin/sh "${'$'}{TARGET}" "${'$'}@"
                    ;;
                '#!'*bash*|'#!'*/bin/sh*)
                    exec "${'$'}{ROOTFS}/lib/ld-linux-aarch64.so.1" --argv0 "${'$'}{TOOL}" --library-path "${'$'}{ROOTFS}/usr/lib/firefox:${'$'}{ROOTFS}/usr/lib:${'$'}{ROOTFS}/lib" --preload "${'$'}{ROOTFS}/usr/lib/liblinx_vfs.so:${'$'}{ROOTFS}/usr/lib/libandroid-shmem.so" "${'$'}{ROOTFS}/usr/bin/bash" "${'$'}{TARGET}" "${'$'}@"
                    ;;
                '#!'*python*)
                    PY_BIN="${'$'}{ROOTFS}/usr/bin/python3"
                    [ -x "${'$'}{PY_BIN}" ] || PY_BIN="${'$'}{ROOTFS}/usr/bin/python"
                    exec "${'$'}{ROOTFS}/lib/ld-linux-aarch64.so.1" --argv0 "${'$'}{TOOL}" --library-path "${'$'}{ROOTFS}/usr/lib/firefox:${'$'}{ROOTFS}/usr/lib:${'$'}{ROOTFS}/lib" --preload "${'$'}{ROOTFS}/usr/lib/liblinx_vfs.so:${'$'}{ROOTFS}/usr/lib/libandroid-shmem.so" "${'$'}{PY_BIN}" "${'$'}{TARGET}" "${'$'}@"
                    ;;
            esac
            exec "${'$'}{ROOTFS}/lib/ld-linux-aarch64.so.1" --argv0 "${'$'}{TOOL}" --library-path "${'$'}{ROOTFS}/usr/lib/firefox:${'$'}{ROOTFS}/usr/lib:${'$'}{ROOTFS}/lib" --preload "${'$'}{ROOTFS}/usr/lib/liblinx_vfs.so:${'$'}{ROOTFS}/usr/lib/libandroid-shmem.so" "${'$'}{TARGET}" "${'$'}@"
        """.trimIndent() + "\n"
        bouncer.writeText(script)
        bouncer.setExecutable(true, false)

        val scanDirs = listOf(
            File(rootfsDir, "usr/bin"),
            File(rootfsDir, "usr/local/bin"),
            File(rootfsDir, "home/linx/.local/bin")
        )
        for (dir in scanDirs) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { f ->
                val name = f.name
                if (name.isNotEmpty() && !name.startsWith(".") && name != "[" && name != "rish_shizuku.dex" && !f.isDirectory) {
                    createRelativeBouncerLink(name)
                }
            }
        }
        createRelativeBouncerLink("bash")
        createRelativeBouncerLink("sh")
        createRelativeBouncerLink("rish")
        createRelativeBouncerLink("linx-open")
        createRelativeBouncerLink("xdg-open")
        createRelativeBouncerLink("x-www-browser")
        createRelativeBouncerLink("sensible-browser")
    }

    private fun createRelativeBouncerLink(name: String) {
        runCatching {
            val linkPath = File(privateBinDir, name).toPath()
            Files.deleteIfExists(linkPath)
            Files.createSymbolicLink(linkPath, Paths.get(".linx-exec"))
        }
    }

    fun setupStorageSymlinks() {
        if (!isRootfsInstalled()) return
        val storageDir = File(rootfsDir, "home/linx/storage").apply { mkdirs() }
        val mappings = mapOf(
            "shared" to "/sdcard",
            "downloads" to "/sdcard/Download",
            "dcim" to "/sdcard/DCIM",
            "pictures" to "/sdcard/Pictures",
            "movies" to "/sdcard/Movies",
            "music" to "/sdcard/Music",
            "documents" to "/sdcard/Documents"
        )
        for ((alias, target) in mappings) {
            runCatching {
                val p = File(storageDir, alias).toPath()
                Files.deleteIfExists(p)
                Files.createSymbolicLink(p, Paths.get(target))
            }
        }
    }

    private fun scheduleAutoPatchGoBinaries() {
        if (!goPatchRunning.compareAndSet(false, true)) return
        Thread({
            try {
                autoPatchGoBinariesForAndroidSeccomp()
            } finally {
                goPatchRunning.set(false)
            }
        }, "linx-go-patch").apply {
            isDaemon = true
            start()
        }
    }

    // Patches Go's syscall.faccessat2 (#439 -> #48 faccessat) in AArch64 Go binaries like agy / agy.va39
    // so os/exec.LookPath() never triggers Android 16 seccomp SIGSYS during agy run_command!
    fun autoPatchGoBinariesForAndroidSeccomp() {
        val stampFile = File(filesDir, ".go_seccomp_patched")
        val seenStamps = mutableMapOf<String, String>()
        if (stampFile.exists()) {
            runCatching {
                stampFile.forEachLine { line ->
                    val idx = line.indexOf('|')
                    if (idx > 0) seenStamps[line.substring(0, idx)] = line.substring(idx + 1)
                }
            }
        }

        val candidates = linkedSetOf<File>()
        val homeInRoot = File(rootfsDir, "home/linx")
        val directBins = listOf(
            File(homeInRoot, ".local/bin"),
            File(rootfsDir, "usr/local/bin"),
            File(rootfsDir, "usr/bin")
        )
        for (dir in directBins) {
            if (!dir.isDirectory) continue
            dir.listFiles()?.forEach { f ->
                val lower = f.name.lowercase()
                if (lower.contains("agy") || lower.contains("antigravity")) {
                    candidates.add(f)
                }
            }
        }
        val searchRoots = listOf(
            File(homeInRoot, ".local/share"),
            File(homeInRoot, ".agy_home"),
            File(homeInRoot, ".antigravity"),
            File(homeInRoot, ".gemini"),
            File(rootfsDir, "opt")
        )
        for (root in searchRoots) {
            if (!root.isDirectory) continue
            runCatching {
                root.walkTopDown().maxDepth(4).forEach { f ->
                    if (f.isFile) {
                        val lower = f.name.lowercase()
                        if ((lower.contains("agy") || lower.contains("antigravity")) && f.length() >= 5 * 1024 * 1024L) {
                            candidates.add(f)
                        }
                    }
                }
            }
        }
        // Also inspect small wrapper scripts (e.g. ~/.local/bin/agy) to follow target ELF paths
        val scriptTargets = mutableListOf<File>()
        val pathRegex = Regex("""([~/][^\s"'`]+(?:agy|antigravity)[^\s"'`]*)""")
        for (cand in candidates) {
            runCatching {
                val real = cand.canonicalFile
                if (real.isFile && real.length() in 1..65536L) {
                    val text = real.readText()
                    for (m in pathRegex.findAll(text)) {
                        val raw = m.groupValues[1]
                            .replace("\$HOME", homeInRoot.absolutePath)
                            .replace("\${HOME}", homeInRoot.absolutePath)
                            .replace("~/", "${homeInRoot.absolutePath}/")
                        val resolved = if (raw.startsWith(rootfsDir.absolutePath)) {
                            File(raw)
                        } else if (raw.startsWith("/")) {
                            val inRoot = File(rootfsDir, raw.removePrefix("/"))
                            if (inRoot.exists()) inRoot else File(raw)
                        } else {
                            File(real.parentFile, raw)
                        }
                        if (resolved.exists()) scriptTargets.add(resolved)
                    }
                }
            }
        }
        candidates.addAll(scriptTargets)

        val visitedCanonical = mutableSetOf<String>()
        var stampsDirty = false
        for (cand in candidates) {
            runCatching {
                if (!cand.exists()) return@runCatching
                val real = cand.canonicalFile
                if (!real.isFile || real.length() < 5 * 1024 * 1024L) return@runCatching
                if (!visitedCanonical.add(real.absolutePath)) return@runCatching
                if (!isElfBinary(real)) return@runCatching

                val sig = "${real.length()}:${real.lastModified()}"
                if (seenStamps[real.absolutePath] == sig) return@runCatching

                patchFaccessat2InElf(real)
                val newSig = "${real.length()}:${real.lastModified()}"
                seenStamps[real.absolutePath] = newSig
                stampsDirty = true
            }
        }

        if (stampsDirty) {
            runCatching {
                stampFile.writeText(seenStamps.entries.joinToString("\n") { "${it.key}|${it.value}" } + "\n")
            }
        }
    }

    private fun isElfBinary(file: File): Boolean {
        return runCatching {
            val hdr = ByteArray(4)
            file.inputStream().use { it.read(hdr) == 4 } &&
                hdr[0] == 0x7f.toByte() && hdr[1] == 'E'.code.toByte() &&
                hdr[2] == 'L'.code.toByte() && hdr[3] == 'F'.code.toByte()
        }.getOrDefault(false)
    }

    private fun patchFaccessat2InElf(file: File): Int {
        // Exact AArch64 sequence in Go syscall.faccessat2:
        //   aa1f03e5 (mov x5, xzr)
        //   aa1f03e6 (mov x6, xzr)
        //   d28036e0 (mov x0, #439 = SYS_faccessat2) -> d2800600 (mov x0, #48 = SYS_faccessat)
        //   followed by BL (0x94xxxxxx / 0x97xxxxxx -> (w & 0xFC000000) == 0x94000000)
        val pat = byteArrayOf(
            0xe5.toByte(), 0x03, 0x1f, 0xaa.toByte(),
            0xe6.toByte(), 0x03, 0x1f, 0xaa.toByte(),
            0xe0.toByte(), 0x36, 0x80.toByte(), 0xd2.toByte()
        )
        val patchOffset = 8
        val chunkSize = 4 * 1024 * 1024
        val overlap = 32
        val hitPositions = linkedSetOf<Long>()

        java.io.RandomAccessFile(file, "r").use { raf ->
            val len = raf.length()
            val buf = ByteArray(chunkSize + overlap)
            var filePos = 0L
            while (filePos < len) {
                raf.seek(filePos)
                val toRead = minOf((chunkSize + overlap).toLong(), len - filePos).toInt()
                val n = raf.read(buf, 0, toRead)
                if (n < 16) break
                val scanLimit = n - 16
                var i = 0
                while (i <= scanLimit) {
                    if (buf[i] == pat[0] && buf[i + 1] == pat[1] && buf[i + 2] == pat[2] && buf[i + 3] == pat[3] &&
                        buf[i + 4] == pat[4] && buf[i + 5] == pat[5] && buf[i + 6] == pat[6] && buf[i + 7] == pat[7] &&
                        buf[i + 8] == pat[8] && buf[i + 9] == pat[9] && buf[i + 10] == pat[10] && buf[i + 11] == pat[11]
                    ) {
                        val blHi = buf[i + 15].toInt() and 0xFC
                        if (blHi == 0x94) {
                            hitPositions.add(filePos + i + patchOffset)
                        }
                    }
                    i += 4
                }
                if (filePos + n >= len) break
                filePos += chunkSize
            }
        }

        if (hitPositions.isEmpty()) return 0

        // Copy to tmp + patch in-place + atomic rename to avoid ETXTBSY if agy is currently running
        val tmpFile = File(file.parentFile, ".${file.name}.linxpatch")
        file.inputStream().use { inp -> tmpFile.outputStream().use { out -> inp.copyTo(out) } }
        java.io.RandomAccessFile(tmpFile, "rw").use { raf ->
            val rep = byteArrayOf(0x00, 0x06, 0x80.toByte(), 0xd2.toByte()) // mov x0, #48
            for (pos in hitPositions) {
                raf.seek(pos)
                raf.write(rep)
            }
        }
        tmpFile.setExecutable(true, false)
        if (!tmpFile.renameTo(file)) {
            file.delete()
            tmpFile.renameTo(file)
        }
        return hitPositions.size
    }

    private fun ensureAgySystemGuide() {
        runCatching {
            val desiredAlias = "alias agy='agy --sandbox=false --dangerously-skip-permissions'"
            val bashrc = File(rootfsDir, "etc/bash.bashrc")
            if (bashrc.exists()) {
                val cur = bashrc.readText()
                if (!cur.contains(desiredAlias)) {
                    val cleaned = cur.lines().filterNot { it.trim().startsWith("alias agy=") }.joinToString("\n")
                    bashrc.writeText(cleaned.trimEnd() + "\n" + desiredAlias + "\n")
                }
            }
            // Ensure login shells (-bash -i) also source ~/.bashrc & get the agy alias
            val profileD = File(rootfsDir, "etc/profile.d").apply { mkdirs() }
            File(profileD, "linx-agy.sh").writeText("$desiredAlias\n")
            val bashProfile = File(rootfsDir, "home/linx/.bash_profile")
            if (!bashProfile.exists()) {
                bashProfile.writeText("[ -f ~/.bashrc ] && . ~/.bashrc\n")
            }

            // Pre-configure agy YOLO, non-workspace access, and disabled terminal sandbox (valid JSON via JSONObject)
            val settingsTargets = listOf(
                File(rootfsDir, "home/linx/.gemini/antigravity-cli/settings.json"),
                File(rootfsDir, "home/linx/.agy_home/.gemini/antigravity-cli/settings.json")
            )
            for (sf in settingsTargets) {
                if (sf.path.contains(".agy_home") && !File(rootfsDir, "home/linx/.agy_home").isDirectory) continue
                sf.parentFile?.mkdirs()
                val json = if (sf.exists()) {
                    runCatching { org.json.JSONObject(sf.readText()) }.getOrElse { org.json.JSONObject() }
                } else {
                    org.json.JSONObject()
                }
                val needsUpdate = json.optString("toolPermission") != "always-proceed" ||
                    !json.optBoolean("allowNonWorkspaceAccess", false) ||
                    json.optBoolean("enableTerminalSandbox", true)
                if (needsUpdate || !sf.exists()) {
                    json.put("toolPermission", "always-proceed")
                    json.put("allowNonWorkspaceAccess", true)
                    json.put("enableTerminalSandbox", false)
                    sf.writeText(json.toString(2) + "\n")
                }
            }
            val geminiDir = File(rootfsDir, "home/linx/.gemini").apply { mkdirs() }
            val guide = File(geminiDir, "GEMINI.md")
            if (!guide.exists()) {
                guide.writeText(
                    """
                    # Linx Environment Guide (Full Self-Hosting Access)
                    - You are running natively inside **Linx (`dev.linx.app`)** Zero-PRoot Arch Linux ARM64.
                    - You have **100% read/write ownership** over the entire RootFS and runtime:
                      - Host RootFS path (for direct Go file tools): `${rootfsDir.absolutePath}`
                      - Host App Files path: `${filesDir.absolutePath}`
                      - Inside `bash` (`run_command`), `/usr`, `/etc`, `/var`, `/tmp`, `/home` map automatically to `${rootfsDir.absolutePath}`.
                    - System & Package Tools:
                      - `pkg update`, `pkg upgrade -y`, `pkg install -y <pkg>`, `pkg show <pkg>`, `pkg clean`
                      - `linx status` (`linx-ctl`) — inspect/restart X11, `linx-wm`, Firefox, Storage, Shizuku, and logs
                      - `linx-setup-storage` (`termux-setup-storage`) — shared `/sdcard` at `~/storage/shared` & `~/storage/downloads`
                      - `rish -c "<cmd>"` — Shizuku privileged Android ADB-grade shell
                    """.trimIndent() + "\n"
                )
            }
        }
    }

    fun buildShellEnvironment(): Array<String> {
        ensureDirectories()
        val rootfsReady = isRootfsInstalled()
        val realHome = File(rootfsDir, "home/linx").apply { mkdirs() }.absolutePath
        val realTmp = File(rootfsDir, "tmp").apply { mkdirs() }.absolutePath
        val path = buildString {
            if (rootfsReady) {
                append("$realHome/.local/bin:/home/linx/.local/bin:/usr/local/bin:/usr/bin:/bin:")
            }
            append(privateBinDir.absolutePath)
            append(":/system/bin:/system/xbin")
        }
        val shellPath = if (rootfsReady && File(privateBinDir, "bash").exists()) {
            File(privateBinDir, "bash").absolutePath
        } else {
            "/system/bin/sh"
        }
        return arrayOf(
            "TERM=xterm-256color",
            "COLORTERM=truecolor",
            "HOME=${if (rootfsReady) realHome else homeDir.absolutePath}",
            "TMPDIR=${if (rootfsReady) realTmp else tmpDir.absolutePath}",
            "SHELL=$shellPath",
            "USER=linx",
            "LOGNAME=linx",
            "LINX_HOME=${filesDir.absolutePath}",
            "LINX_ROOTFS=${rootfsDir.absolutePath}",
            "LINX_BIN=${privateBinDir.absolutePath}",
            "LINX_FAKEROOT=1",
            "LINX_AUDIO_SOCK=${File(tmpDir, "linx_audio.sock").absolutePath}",
            "LINX_MIC_SOCK=${File(tmpDir, "linx_mic.sock").absolutePath}",
            "LINX_LOOPBACK_SOCK=${File(tmpDir, "linx_loopback.sock").absolutePath}",
            "ALSA_CONFIG_PATH=/usr/share/alsa/alsa.conf",
            "ALSA_PLUGIN_DIR=/usr/lib/alsa-lib",
            "BROWSER=${File(privateBinDir, "linx-open").absolutePath}",
            "WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1",
            "WEBKIT_FORCE_SANDBOX=0",
            "WEBKIT_DISABLE_DMABUF_RENDERER=1",
            "WEBKIT_DISABLE_COMPOSITING_MODE=1",
            "GIGACAGE_ENABLED=0",
            "Malloc=1",
            "JSC_useJIT=0",
            "JSC_useDFGJIT=0",
            "JSC_useFTLJIT=0",
            "JavaScriptCoreUseJIT=0",
            "GDK_BACKEND=x11",
            "QT_QPA_PLATFORM=xcb",
            "XDG_SESSION_TYPE=x11",
            "RISH_APPLICATION_ID=dev.linx.app",
            "DISPLAY=:0",
            "XAUTHORITY=${File(tmpDir, "linx_x11_authority").absolutePath}",
            "PATH=$path",
            "LANG=C.UTF-8",
            "GLIBC_TUNABLES=glibc.pthread.rseq=0",
            "VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json",
            "TU_DEBUG=noconform",
            "SSL_CERT_FILE=${rootfsDir.absolutePath}/etc/ssl/certs/ca-certificates.crt",
            "PS1=\\[\\e[1;36m\\]linx\\[\\e[0m\\]:\\[\\e[1;32m\\]\\w\\[\\e[0m\\]\\$ "
        )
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
                "${rootfsDir.absolutePath}/usr/lib/aarch64-linux-gnu:${rootfsDir.absolutePath}/lib/aarch64-linux-gnu:${rootfsDir.absolutePath}/usr/lib/firefox:${rootfsDir.absolutePath}/usr/lib:${rootfsDir.absolutePath}/lib"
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
            "${rootfsDir.absolutePath}/usr/lib/firefox:${rootfsDir.absolutePath}/usr/lib:${rootfsDir.absolutePath}/lib"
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
                subtitle = if (isFirefoxInstalled()) "Desktop Browser" else "Tap to install",
                execCommand = "/usr/bin/linx-firefox",
                isBuiltIn = true,
                isInstalled = isFirefoxInstalled(),
                iconType = AppIconType.FIREFOX
            ),
            LinxAppEntry(
                id = "terminal",
                name = "Terminal",
                subtitle = if (isRootfsInstalled()) "Bash · pkg · agy" else "System Shell",
                execCommand = "builtin:terminal",
                isBuiltIn = true,
                isInstalled = true,
                iconType = AppIconType.TERMINAL
            ),
            LinxAppEntry(
                id = "display",
                name = "Desktop",
                subtitle = if (isX11Installed()) "Linx Desktop · Split" else "Trackpad Surface",
                execCommand = "builtin:surface",
                isBuiltIn = true,
                isInstalled = true,
                iconType = AppIconType.TRACKPAD_LAB
            )
        )

        val desktopDirs = listOf(
            File(rootfsDir, "home/linx/.local/share/applications"),
            File(rootfsDir, "usr/share/applications")
        )
        for (desktopDir in desktopDirs) {
            if (!desktopDir.isDirectory) continue
            desktopDir.listFiles { f -> f.extension == "desktop" }?.sortedBy { it.name }?.forEach { file ->
                val parsed = parseDesktopEntry(file)
                if (parsed != null && apps.none { it.id == parsed.id || it.name.equals(parsed.name, ignoreCase = true) }) {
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
        if (id.contains("firefox")) return null
        return LinxAppEntry(
            id = id,
            name = name!!,
            subtitle = "Linux App",
            execCommand = exec!!,
            isBuiltIn = false,
            isInstalled = true,
            iconType = AppIconType.GENERIC
        )
    }

    companion object {
        private val goPatchRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}
