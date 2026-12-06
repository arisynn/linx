package dev.linx.app.runtime

import android.system.Os
import android.system.OsConstants
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

data class InstallProgress(
    val entriesExtracted: Int,
    val currentEntry: String
)

data class InstallResult(
    val success: Boolean,
    val entriesExtracted: Int,
    val sha256Hex: String,
    val message: String
)

/**
 * Pure-Kotlin streaming POSIX/USTAR/PAX .tar.gz extractor for Android.
 * Preserves symlinks (via Os.symlink), hardlinks, and POSIX executable bits (via Os.chmod)
 * with zero external native zstd/tar library dependencies.
 */
object RuntimeInstaller {

    fun extractTarGz(
        rawStream: InputStream,
        targetDir: File,
        onProgress: (InstallProgress) -> Unit = {}
    ): InstallResult {
        if (!targetDir.exists()) targetDir.mkdirs()

        val digest = MessageDigest.getInstance("SHA-256")
        val hashingStream = object : InputStream() {
            override fun read(): Int {
                val b = rawStream.read()
                if (b >= 0) digest.update(b.toByte())
                return b
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = rawStream.read(b, off, len)
                if (n > 0) digest.update(b, off, n)
                return n
            }
        }

        var count = 0
        return try {
            val canonicalRoot = targetDir.canonicalFile
            GZIPInputStream(BufferedInputStream(hashingStream, 65536)).use { gzis ->
                val header = ByteArray(512)
                val copyBuf = ByteArray(65536)
                var pendingLongName: String? = null
                var pendingLongLink: String? = null
                var paxPath: String? = null
                var paxLinkPath: String? = null

                while (true) {
                    val readHeader = readFully(gzis, header, 512)
                    if (readHeader == 0) break
                    check(readHeader == 512) { "Incomplete tar header" }
                    if (isAllZero(header)) break

                    val typeFlag = header[156].toInt().toChar()
                    val size = parseOctal(header, 124, 12)
                    val mode = parseOctal(header, 100, 8).toInt()
                    val rawName = parseString(header, 0, 100)
                    val prefix = parseString(header, 345, 155)
                    val rawLink = parseString(header, 157, 100)

                    val defaultName = if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName
                    val entryName = (paxPath ?: pendingLongName ?: defaultName)
                        .removePrefix("./")
                        .removePrefix("/")
                    val linkName = paxLinkPath ?: pendingLongLink ?: rawLink

                    when (typeFlag) {
                        'L' -> {
                            pendingLongName = readTextPayload(gzis, size).trimEnd('\u0000')
                            skipPadding(gzis, size)
                            continue
                        }
                        'K' -> {
                            pendingLongLink = readTextPayload(gzis, size).trimEnd('\u0000')
                            skipPadding(gzis, size)
                            continue
                        }
                        'x', 'g' -> {
                            val pax = readTextPayload(gzis, size)
                            skipPadding(gzis, size)
                            if (typeFlag == 'x') {
                                parsePaxHeaders(pax).let { map ->
                                    if (map.containsKey("path")) paxPath = map["path"]
                                    if (map.containsKey("linkpath")) paxLinkPath = map["linkpath"]
                                }
                            }
                            continue
                        }
                    }

                    // Consume pending overrides for this actual entry
                    pendingLongName = null
                    pendingLongLink = null
                    paxPath = null
                    paxLinkPath = null

                    if (entryName.isEmpty() || entryName == ".") {
                        skipExact(gzis, size)
                        skipPadding(gzis, size)
                        continue
                    }
                    check(entryName.split('/').none { it == ".." }) { "Invalid archive path: $entryName" }
                    val outFile = File(canonicalRoot, entryName)
                    val parent = outFile.parentFile?.canonicalFile
                    check(parent != null && containsPath(canonicalRoot, parent)) {
                        "Archive path is outside its destination: $entryName"
                    }
                    if (typeFlag == '5') {
                        check(containsPath(canonicalRoot, outFile.canonicalFile)) {
                            "Archive directory is outside its destination: $entryName"
                        }
                    }

                    when (typeFlag) {
                        '5' -> {
                            outFile.mkdirs()
                            runCatching { Os.chmod(outFile.absolutePath, (mode and 0x1FF).takeIf { it != 0 } ?: 0b111_101_101) }
                        }
                        '2' -> {
                            outFile.parentFile?.mkdirs()
                            if (outFile.exists() || isSymlink(outFile)) check(outFile.delete()) { "Cannot replace $entryName" }
                            val safeTarget = relativizeFhsSymlink(entryName, linkName)
                            Os.symlink(safeTarget, outFile.absolutePath)
                        }
                        '1' -> {
                            outFile.parentFile?.mkdirs()
                            val linkTarget = File(canonicalRoot, linkName.removePrefix("./").removePrefix("/")).canonicalFile
                            check(containsPath(canonicalRoot, linkTarget)) { "Invalid hard link: $linkName" }
                            if (outFile.exists() || isSymlink(outFile)) check(outFile.delete()) { "Cannot replace $entryName" }
                            if (linkTarget.isFile) {
                                runCatching { Os.link(linkTarget.absolutePath, outFile.absolutePath) }
                                    .onFailure { linkTarget.copyTo(outFile, overwrite = true) }
                            }
                        }
                        '0', '\u0000' -> {
                            outFile.parentFile?.mkdirs()
                            if (outFile.exists() || isSymlink(outFile)) check(outFile.delete()) { "Cannot replace $entryName" }
                            FileOutputStream(outFile).use { fos ->
                                var remaining = size
                                while (remaining > 0) {
                                    val toRead = minOf(remaining, copyBuf.size.toLong()).toInt()
                                    val n = gzis.read(copyBuf, 0, toRead)
                                    check(n > 0) { "Incomplete archive entry: $entryName" }
                                    fos.write(copyBuf, 0, n)
                                    remaining -= n
                                }
                            }
                            val perm = (mode and 0x1FF).takeIf { it != 0 } ?: 0b110_100_100
                            runCatching { Os.chmod(outFile.absolutePath, perm) }
                        }
                        else -> {
                            skipExact(gzis, size)
                        }
                    }

                    if (typeFlag != '0' && typeFlag != '\u0000' && size > 0) {
                        skipExact(gzis, size)
                    }
                    skipPadding(gzis, size)

                    count++
                    if (count % 40 == 0 || count <= 5) {
                        onProgress(InstallProgress(count, entryName))
                    }
                }
            }

            val shaHex = digest.digest().joinToString("") { "%02x".format(it) }
            InstallResult(
                success = true,
                entriesExtracted = count,
                sha256Hex = shaHex,
                message = "Extracted $count entries cleanly."
            )
        } catch (e: Exception) {
            InstallResult(
                success = false,
                entriesExtracted = count,
                sha256Hex = "",
                message = "Extraction failed: ${e.message}"
            )
        }
    }

    private val fhsRoots = setOf("usr", "etc", "lib", "lib64", "bin", "sbin", "var", "opt", "tmp", "run", "home", "root")

    internal fun relativizeFhsSymlink(entryName: String, linkName: String): String {
        if (!linkName.startsWith("/")) return linkName
        val targetParts = linkName.trimStart('/').split('/').filter { it.isNotEmpty() }
        if (targetParts.isEmpty() || targetParts.first() !in fhsRoots) return linkName
        val parentParts = entryName.trimStart('/').split('/').filter { it.isNotEmpty() }.dropLast(1)
        var common = 0
        while (common < parentParts.size && common < targetParts.size && parentParts[common] == targetParts[common]) {
            common++
        }
        val up = List(parentParts.size - common) { ".." }
        val down = targetParts.drop(common)
        return (up + down).joinToString("/").ifEmpty { "." }
    }

    private fun isSymlink(file: File): Boolean = runCatching {
        OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
    }.getOrDefault(false)

    internal fun containsPath(root: File, target: File): Boolean =
        target.toPath().startsWith(root.toPath())

    private fun readFully(input: InputStream, buf: ByteArray, len: Int): Int {
        var total = 0
        while (total < len) {
            val n = input.read(buf, total, len - total)
            if (n < 0) break
            total += n
        }
        return total
    }

    private fun skipExact(input: InputStream, bytes: Long) {
        var rem = bytes
        val buf = ByteArray(8192)
        while (rem > 0) {
            val n = input.read(buf, 0, minOf(rem, buf.size.toLong()).toInt())
            check(n > 0) { "Incomplete tar payload" }
            rem -= n
        }
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val mod = size % 512L
        if (mod != 0L) {
            skipExact(input, 512L - mod)
        }
    }

    private fun readTextPayload(input: InputStream, size: Long): String {
        val len = size.coerceAtMost(65536L).toInt()
        val buf = ByteArray(len)
        val n = readFully(input, buf, len)
        if (size > len) skipExact(input, size - len)
        return String(buf, 0, n, Charsets.UTF_8)
    }

    private fun parsePaxHeaders(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (line in text.lineSequence()) {
            val sp = line.indexOf(' ')
            if (sp <= 0) continue
            val kv = line.substring(sp + 1)
            val eq = kv.indexOf('=')
            if (eq > 0) {
                result[kv.substring(0, eq)] = kv.substring(eq + 1)
            }
        }
        return result
    }

    private fun isAllZero(buf: ByteArray): Boolean {
        for (b in buf) {
            if (b.toInt() != 0) return false
        }
        return true
    }

    private fun parseString(buf: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val max = offset + length
        while (end < max && buf[end].toInt() != 0) end++
        return String(buf, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun parseOctal(buf: ByteArray, offset: Int, length: Int): Long {
        val s = parseString(buf, offset, length)
        if (s.isEmpty()) return 0L
        return s.toLongOrNull(8) ?: 0L
    }
}
