package dev.linx.app.runtime

import android.os.Build
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * Zero-import HTTPS bootstrap installer for Linx APK Terminal.
 * Enables `linx install ubuntu`, `linx install arch`, and `linx update` directly
 * from a brand-new APK terminal without manually importing any .tar.gz file.
 */
object LinxBootstrapInstaller {

    private const val UBUNTU_BASE_URL = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release"
    private val ARCH_URLS = listOf(
        "https://mirrors.dotsrc.org/archlinuxarm/os/ArchLinuxARM-aarch64-latest.tar.gz",
        "https://de3.mirror.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz"
    )
    private const val CORE_PATCH_URL =
        "https://github.com/arisynn/linx/releases/latest/download/linx-core-patch.tar.gz"

    fun installDistro(
        env: LinxEnvironment,
        distro: String,
        onLog: (String) -> Unit
    ): Boolean {
        val id = distro.trim().lowercase()
        return when (id) {
            "ubuntu" -> installUbuntu(env, onLog)
            "arch", "archlinux" -> installArch(env, onLog)
            else -> {
                onLog("Distro '$distro' belum didukung langsung di bootstrap awal.\r\n")
                onLog("Gunakan: linx install ubuntu (~30 MB) atau linx install arch (~178 MB)\r\n")
                onLog("(Setelah terpasang, kamu juga bisa pakai: linx distro install debian)\r\n")
                false
            }
        }
    }

    fun updateCorePatch(env: LinxEnvironment, onLog: (String) -> Unit): Boolean {
        if (!env.isRootfsInstalled()) {
            onLog("[linx] Belum ada distro terpasang. Jalankan dulu: linx install ubuntu atau linx install arch\r\n")
            return false
        }
        val tmpFile = File(env.stagingDir, "linx-core-patch.tar.gz")
        env.stagingDir.mkdirs()
        onLog("[linx] Mengunduh update terbaru dari GitHub (arisynn/linx)...\r\n")
        if (!downloadFile(CORE_PATCH_URL, tmpFile, onLog)) {
            onLog("[linx] Gagal mengunduh core patch dari GitHub. Cek koneksi internet.\r\n")
            return false
        }
        onLog("[linx] Menerapkan core patch ke rootfs...\r\n")
        val res = FileInputStream(tmpFile).use { stream ->
            RuntimeInstaller.extractTarGz(stream, env.rootfsDir)
        }
        tmpFile.delete()
        if (!res.success) {
            onLog("[linx] Ekstraksi patch gagal: ${res.message}\r\n")
            return false
        }
        env.syncBundledAssets()
        onLog("[linx] Update selesai (${res.entriesExtracted} file diperbarui)!\r\n")
        return true
    }

    private fun installUbuntu(env: LinxEnvironment, onLog: (String) -> Unit): Boolean {
        onLog("[linx] Mencari rilis terbaru Ubuntu 24.04 LTS ARM64 Base...\r\n")
        val listing = fetchText("$UBUNTU_BASE_URL/")
        val regex = Regex("""ubuntu-base-24\.04\.\d+-base-arm64\.tar\.gz""")
        val filename = regex.findAll(listing ?: "").map { it.value }.distinct().sorted().lastOrNull()
        if (filename == null) {
            onLog("[linx] Gagal menemukan tarball Ubuntu 24.04 ARM64. Cek koneksi internet.\r\n")
            return false
        }
        val shaListing = fetchText("$UBUNTU_BASE_URL/SHA256SUMS") ?: ""
        val expectedSha = shaListing.lineSequence()
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull { it.size >= 2 && it[1].removePrefix("*") == filename }
            ?.get(0)

        env.stagingDir.mkdirs()
        val archive = File(env.stagingDir, filename)
        onLog("[linx] Mengunduh $filename (~30 MB)...\r\n")
        if (!downloadFile("$UBUNTU_BASE_URL/$filename", archive, onLog)) {
            onLog("[linx] Download gagal.\r\n")
            return false
        }
        if (!expectedSha.isNullOrBlank()) {
            onLog("[linx] Memverifikasi SHA-256...\r\n")
            val actual = sha256File(archive)
            if (!actual.equals(expectedSha, ignoreCase = true)) {
                archive.delete()
                onLog("[linx] SHA-256 tidak cocok! Expected=$expectedSha Actual=$actual\r\n")
                return false
            }
            onLog("[linx] Checksum SHA-256 valid.\r\n")
        }

        if (!extractAndBootstrap(env, archive, "ubuntu", onLog)) {
            archive.delete()
            return false
        }
        archive.delete()
        return true
    }

    private fun installArch(env: LinxEnvironment, onLog: (String) -> Unit): Boolean {
        env.stagingDir.mkdirs()
        val archive = File(env.stagingDir, "ArchLinuxARM-aarch64-latest.tar.gz")
        var ok = false
        for (url in ARCH_URLS) {
            onLog("[linx] Mengunduh Arch Linux ARM64 dari $url ...\r\n")
            if (downloadFile(url, archive, onLog)) {
                ok = true
                break
            }
        }
        if (!ok) {
            onLog("[linx] Gagal mengunduh Arch Linux ARM64 dari semua mirror.\r\n")
            return false
        }
        val done = extractAndBootstrap(env, archive, "arch", onLog)
        archive.delete()
        return done
    }

    private fun extractAndBootstrap(
        env: LinxEnvironment,
        archive: File,
        distro: String,
        onLog: (String) -> Unit
    ): Boolean {
        onLog("[linx] Mengekstrak rootfs $distro (aman non-root & hardlink Android)...\r\n")
        var lastReport = 0
        val res = FileInputStream(archive).use { stream ->
            RuntimeInstaller.extractTarGz(stream, env.rootfsDir) { prog ->
                if (prog.entriesExtracted - lastReport >= 350) {
                    lastReport = prog.entriesExtracted
                    onLog("  ... ${prog.entriesExtracted} file\r\n")
                }
            }
        }
        if (!res.success) {
            onLog("[linx] Ekstraksi gagal: ${res.message}\r\n")
            return false
        }
        onLog("[linx] Ekstraksi selesai (${res.entriesExtracted} file).\r\n")

        onLog("[linx] Memasang patch seccomp glibc Android ${Build.VERSION.RELEASE}...\r\n")
        val patchedSites = patchGlibcSeccomp(env.rootfsDir)
        onLog("[linx] Patch seccomp glibc selesai ($patchedSites titik).\r\n")

        bootstrapDistroConfigs(env.rootfsDir, distro)

        onLog("[linx] Menerapkan runtime Linx (liblinx_vfs, ALSA/AAudio, startx, linx-wm)...\r\n")
        File(env.filesDir, ".core_patch_version").delete()
        env.syncBundledAssets()

        onLog("\u001B[1;32m[linx] $distro siap digunakan! Memasuki bash PRoot-free...\u001B[0m\r\n")
        return true
    }

    private fun bootstrapDistroConfigs(rootfs: File, distro: String) {
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(rootfs, "tmp").apply { mkdirs() }
        File(rootfs, "run").apply { mkdirs() }
        File(rootfs, "home/linx").apply { mkdirs() }

        File(etc, "resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
        File(etc, "hosts").writeText("127.0.0.1 localhost $distro\n::1 localhost\n")
        File(etc, "hostname").writeText("$distro\n")
        val mid = File(etc, "machine-id")
        if (!mid.exists() || mid.length() == 0L) {
            mid.writeText("0123456789abcdef0123456789abcdef\n")
        }

        if (distro == "ubuntu" || distro == "debian") {
            val aptConfDir = File(etc, "apt/apt.conf.d").apply { mkdirs() }
            File(aptConfDir, "99linx.conf").writeText(
                """
                APT::Sandbox::User "root";
                Acquire::Check-Valid-Until "false";
                DPkg::Options {
                   "--force-unsafe-io";
                   "--force-overwrite";
                };
                """.trimIndent() + "\n"
            )
            File(etc, "dpkg/dpkg.cfg.d").apply { mkdirs() }.let {
                File(it, "99linx").writeText("force-unsafe-io\n")
            }
            val policy = File(rootfs, "usr/sbin/policy-rc.d")
            policy.parentFile?.mkdirs()
            policy.writeText("#!/bin/sh\nexit 101\n")
            policy.setExecutable(true, false)

            // Wrap static ldconfig so dpkg triggers run natively without PRoot
            for (rel in listOf("usr/sbin/ldconfig", "sbin/ldconfig")) {
                val ldcfg = File(rootfs, rel)
                if (ldcfg.isFile) {
                    val head = ByteArray(4)
                    val n = runCatching { FileInputStream(ldcfg).use { it.read(head) } }.getOrDefault(0)
                    if (n == 4 && head[0] == 0x7f.toByte() && head[1] == 'E'.code.toByte() &&
                        head[2] == 'L'.code.toByte() && head[3] == 'F'.code.toByte()) {
                        val real = File(ldcfg.parentFile, "ldconfig.real")
                        ldcfg.renameTo(real)
                        ldcfg.writeText(
                            "#!/bin/sh\n" +
                                "ROOT=\"\${LINX_ROOTFS:-/}\"\n" +
                                "if [ -x /usr/sbin/ldconfig.real ]; then exec /usr/sbin/ldconfig.real -r \"\$ROOT\" \"\$@\" 2>/dev/null || exit 0; fi\n" +
                                "if [ -x /sbin/ldconfig.real ]; then exec /sbin/ldconfig.real -r \"\$ROOT\" \"\$@\" 2>/dev/null || exit 0; fi\n" +
                                "exit 0\n"
                        )
                        ldcfg.setExecutable(true, false)
                    }
                }
            }
        } else if (distro == "arch") {
            val pacmanConf = File(etc, "pacman.conf")
            if (pacmanConf.isFile) {
                var txt = pacmanConf.readText()
                txt = txt.replace(Regex("(?m)^CheckSpace"), "#CheckSpace")
                if (!txt.contains("DisableSandbox")) {
                    txt = txt.replace("[options]", "[options]\nDisableSandbox")
                }
                pacmanConf.writeText(txt)
            }
            val pacmanD = File(etc, "pacman.d").apply { mkdirs() }
            File(pacmanD, "mirrorlist").writeText(
                "Server = https://mirrors.dotsrc.org/archlinuxarm/\$arch/\$repo\n" +
                    "Server = https://de3.mirror.archlinuxarm.org/\$arch/\$repo\n" +
                    "Server = http://mirror.archlinuxarm.org/\$arch/\$repo\n"
            )
        }
    }

    /**
     * Patches Android 14-16 seccomp-blocked AArch64 syscalls (#99 set_robust_list, #293 rseq,
     * #434..#439, #452 fchmodat2) inside glibc/ld.so to `movn x0, #37` (-38 = -ENOSYS).
     */
    fun patchGlibcSeccomp(rootfs: File): Int {
        val blocked = setOf(99, 282, 289, 293, 434, 435, 436, 437, 439, 452)
        val svc0 = 0xd4000001.toInt()
        val movX0Enosys = 0x928004a0.toInt()
        val candidates = listOf(
            "usr/lib/aarch64-linux-gnu/libc.so.6",
            "usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
            "lib/aarch64-linux-gnu/libc.so.6",
            "lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
            "usr/lib/libc.so.6",
            "usr/lib/ld-linux-aarch64.so.1"
        )
        val seen = HashSet<String>()
        var total = 0
        for (rel in candidates) {
            val f = File(rootfs, rel)
            if (!f.exists()) continue
            val canon = runCatching { f.canonicalPath }.getOrNull() ?: continue
            if (!seen.add(canon)) continue
            val realFile = File(canon)
            if (!realFile.isFile) continue
            val bytes = runCatching { realFile.readBytes() }.getOrNull() ?: continue
            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var changed = false
            var i = 0
            while (i + 4 <= bytes.size) {
                if (bb.getInt(i) == svc0) {
                    for (back in 1..11) {
                        val pos = i - back * 4
                        if (pos < 0) break
                        val prev = bb.getInt(pos)
                        if ((prev and 0x7fe0001f) == 0x52800008) {
                            val nr = (prev ushr 5) and 0xffff
                            if (nr in blocked) {
                                bb.putInt(i, movX0Enosys)
                                changed = true
                                total++
                            }
                            break
                        }
                    }
                }
                i += 4
            }
            if (changed) {
                val tmp = File(realFile.parentFile, realFile.name + ".linx_tmp")
                tmp.writeBytes(bytes)
                tmp.setExecutable(true, false)
                tmp.renameTo(realFile)
            }
        }
        return total
    }

    private fun fetchText(urlStr: String): String? = runCatching {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Linx/2.1")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun downloadFile(urlStr: String, dest: File, onLog: (String) -> Unit): Boolean {
        return runCatching {
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Linx/2.1")
            }
            try {
                if (conn.responseCode !in 200..299) return false
                val total = conn.contentLengthLong
                val part = File(dest.parentFile, dest.name + ".part")
                BufferedInputStream(conn.inputStream, 65536).use { input ->
                    FileOutputStream(part).use { out ->
                        val buf = ByteArray(65536)
                        var done = 0L
                        var lastPct = -10
                        var lastMb = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val pct = ((done * 100L) / total).toInt()
                                if (pct >= lastPct + 10) {
                                    lastPct = pct
                                    onLog("  $pct%% (${"%.1f".format(done / 1048576.0)} / ${"%.1f".format(total / 1048576.0)} MB)\r\n")
                                }
                            } else {
                                val mb = done / (5L * 1048576L)
                                if (mb > lastMb) {
                                    lastMb = mb
                                    onLog("  ${"%.1f".format(done / 1048576.0)} MB...\r\n")
                                }
                            }
                        }
                    }
                }
                if (dest.exists()) dest.delete()
                part.renameTo(dest)
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(65536)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
