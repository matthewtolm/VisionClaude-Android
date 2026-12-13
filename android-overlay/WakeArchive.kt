package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.zip.ZipFile

/*
 * Pure Kotlin model-archive handling (no android.* imports; JVM-checked against the official archives).
 * Downloading lives in WakeModelStore.kt.
 */

/** A downloadable Vosk wake model. URLs are the official alphacephei.com downloads; SHA-256 pinned 2026-12-13. */
data class WakeModelSpec(
    val language: WakeLanguage,
    val url: String,
    val sha256: String,
    val archiveBytes: Long,
    /** Upper bound on extracted bytes (actual size plus a small margin). */
    val maxExtractedBytes: Long,
    val maxEntries: Int,
    /** Single top-level directory every entry must live in. */
    val topDir: String,
    /** Files (relative to [topDir]) that must exist after extraction. */
    val requiredFiles: List<String>
) {
    val sizeLabel: String get() = "${archiveBytes / 1_000_000} MB download, ${maxExtractedBytes / 1_000_000} MB installed"
}

object WakeModels {
    val RUSSIAN = WakeModelSpec(
        language = WakeLanguage.RUSSIAN,
        url = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip",
        sha256 = "961d5ff98a17f4aa6de69864d0aa71fa5bac682301d2b5d17a3f24c5c99a46d4",
        archiveBytes = 46_236_750L,
        maxExtractedBytes = 96_000_000L, // 91,289,240 bytes in 20 entries
        maxEntries = 64,
        topDir = "vosk-model-small-ru-0.22",
        requiredFiles = listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst", "graph/Gr.fst")
    )
    val UKRAINIAN = WakeModelSpec(
        language = WakeLanguage.UKRAINIAN,
        url = "https://alphacephei.com/vosk/models/vosk-model-small-uk-v3-nano.zip",
        sha256 = "d6b50be0a2d20f891720f3a83c98290bb2d396fd666142dbf716e8ad302f8233",
        archiveBytes = 77_622_640L,
        maxExtractedBytes = 140_000_000L, // 133,492,337 bytes in 22 entries
        maxEntries = 64,
        topDir = "vosk-model-small-uk-v3-nano",
        requiredFiles = listOf("am/final.mdl", "conf/model.conf", "graph/HCLr.fst", "graph/Gr.fst", "graph/words.txt")
    )

    /** English is bundled in the APK (assets/wake/en, written by scripts/assemble_android.py), not downloaded. */
    fun spec(language: WakeLanguage): WakeModelSpec? = when (language) {
        WakeLanguage.ENGLISH -> null
        WakeLanguage.RUSSIAN -> RUSSIAN
        WakeLanguage.UKRAINIAN -> UKRAINIAN
    }
}

class WakeArchiveException(message: String) : IOException(message)

object WakeArchive {
    private const val MAX_NAME = 512

    fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Returns the path relative to [topDir] ("" for the top directory itself, trailing "/" kept for
     * directories), or null if the entry name is unsafe or outside [topDir].
     */
    fun relativeEntryPath(name: String, topDir: String): String? {
        if (name.isEmpty() || name.length > MAX_NAME) return null
        if (name.any { it == '\u0000' || it == '\\' || it < ' ' }) return null
        if (name.startsWith("/") || (name.length >= 2 && name[1] == ':')) return null
        val isDir = name.endsWith("/")
        val segments = name.removeSuffix("/").split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (segments.first() != topDir) return null
        val rest = segments.drop(1).joinToString("/")
        return if (isDir && rest.isNotEmpty()) "$rest/" else rest
    }

    data class CentralEntry(val name: String, val symlink: Boolean, val encrypted: Boolean, val uncompressedSize: Long)

    /**
     * Minimal central-directory reader (java.util.zip does not expose Unix file modes). Rejects ZIP64,
     * multi-disk archives and malformed records.
     */
    fun readCentralDirectory(file: File): List<CentralEntry> = RandomAccessFile(file, "r").use { raf ->
        val length = raf.length()
        if (length < 22) throw WakeArchiveException("Not a zip archive")
        val tailSize = minOf(length, 22L + 65_535L).toInt()
        val tail = ByteArray(tailSize)
        raf.seek(length - tailSize)
        raf.readFully(tail)
        var eocd = -1
        for (i in tailSize - 22 downTo 0) {
            if (u32(tail, i) == 0x06054b50L) { eocd = i; break }
        }
        if (eocd < 0) throw WakeArchiveException("Zip end record not found")
        val disk = u16(tail, eocd + 4)
        val cdDisk = u16(tail, eocd + 6)
        val entries = u16(tail, eocd + 10)
        val cdSize = u32(tail, eocd + 12)
        val cdOffset = u32(tail, eocd + 16)
        if (disk != 0 || cdDisk != 0) throw WakeArchiveException("Multi-disk zip not supported")
        if (entries == 0xFFFF || cdSize == 0xFFFFFFFFL || cdOffset == 0xFFFFFFFFL) throw WakeArchiveException("ZIP64 not supported")
        if (cdOffset + cdSize > length - tailSize + eocd) throw WakeArchiveException("Corrupt central directory")
        if (cdSize > 4_000_000L) throw WakeArchiveException("Central directory too large")
        val cd = ByteArray(cdSize.toInt())
        raf.seek(cdOffset)
        raf.readFully(cd)
        val result = ArrayList<CentralEntry>(entries)
        var p = 0
        repeat(entries) {
            if (p + 46 > cd.size || u32(cd, p) != 0x02014b50L) throw WakeArchiveException("Corrupt central directory entry")
            val madeBy = u16(cd, p + 4)
            val flags = u16(cd, p + 8)
            val uncompressed = u32(cd, p + 24)
            val nameLen = u16(cd, p + 28)
            val extraLen = u16(cd, p + 30)
            val commentLen = u16(cd, p + 32)
            val external = u32(cd, p + 38)
            if (p + 46 + nameLen > cd.size) throw WakeArchiveException("Corrupt entry name")
            val name = String(cd, p + 46, nameLen, if (flags and 0x800 != 0) Charsets.UTF_8 else Charsets.ISO_8859_1)
            val unixMode = if ((madeBy ushr 8) == 3) (external ushr 16).toInt() and 0xF000 else 0
            result.add(CentralEntry(name, unixMode == 0xA000, flags and 1 != 0, uncompressed))
            p += 46 + nameLen + extraLen + commentLen
        }
        result
    }

    /**
     * Safely extract a verified archive into [stagingDir] (must not exist). Entries must all be under
     * [WakeModelSpec.topDir]; absolute paths, "..", backslashes, symlinks, encrypted or duplicate entries,
     * too many entries and more than [WakeModelSpec.maxExtractedBytes] actually written are rejected.
     * On success returns the extracted model directory ([stagingDir]/topDir). On failure [stagingDir] is deleted.
     */
    fun extract(zip: File, stagingDir: File, spec: WakeModelSpec): File {
        if (stagingDir.exists()) throw WakeArchiveException("Staging directory already exists")
        try {
            val central = readCentralDirectory(zip)
            if (central.size > spec.maxEntries) throw WakeArchiveException("Too many entries (${central.size})")
            val names = HashSet<String>()
            var declared = 0L
            for (entry in central) {
                if (entry.symlink) throw WakeArchiveException("Symbolic link in archive: ${entry.name}")
                if (entry.encrypted) throw WakeArchiveException("Encrypted entry: ${entry.name}")
                relativeEntryPath(entry.name, spec.topDir) ?: throw WakeArchiveException("Unsafe entry path: ${entry.name}")
                if (!names.add(entry.name.removeSuffix("/"))) throw WakeArchiveException("Duplicate entry: ${entry.name}")
                declared += entry.uncompressedSize
            }
            if (declared > spec.maxExtractedBytes) throw WakeArchiveException("Archive too large when extracted")
            if (!stagingDir.mkdirs()) throw WakeArchiveException("Cannot create staging directory")
            val root = File(stagingDir, spec.topDir)
            val rootPath = root.canonicalPath + File.separator
            var written = 0L
            ZipFile(zip).use { zf ->
                val listed = zf.entries().toList()
                if (listed.size != central.size || listed.map { it.name }.toSet() != central.map { it.name }.toSet()) {
                    throw WakeArchiveException("Zip directory mismatch")
                }
                for (entry in listed) {
                    val rel = relativeEntryPath(entry.name, spec.topDir) ?: throw WakeArchiveException("Unsafe entry path")
                    val target = if (rel.isEmpty()) root else File(root, rel.removeSuffix("/"))
                    val canonical = target.canonicalPath
                    if (canonical != root.canonicalPath && !canonical.startsWith(rootPath)) {
                        throw WakeArchiveException("Entry escapes model directory: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        if (!target.isDirectory && !target.mkdirs()) throw WakeArchiveException("Cannot create directory")
                        continue
                    }
                    target.parentFile?.let { if (!it.isDirectory && !it.mkdirs()) throw WakeArchiveException("Cannot create directory") }
                    zf.getInputStream(entry).use { input ->
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                written += n
                                if (written > spec.maxExtractedBytes) throw WakeArchiveException("Extracted data exceeds limit")
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                }
            }
            for (required in spec.requiredFiles) {
                if (!File(root, required).isFile) throw WakeArchiveException("Model file missing: $required")
            }
            return root
        } catch (e: Exception) {
            stagingDir.deleteRecursively()
            throw e as? IOException ?: WakeArchiveException("Extraction failed: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun u16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, i: Int): Long =
        (u16(b, i).toLong()) or (u16(b, i + 2).toLong() shl 16)
}
