package com.shahaabapps.filestorm.data.archive

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** One item inside an archive, listed without unpacking anything. */
data class ArchiveEntry(
    val name: String,
    val size: Long,
    val compressedSize: Long,
    val isDirectory: Boolean,
    val modified: Long,
) {
    val displayName: String get() = name.trimEnd('/').substringAfterLast('/')
    val parentPath: String get() = name.trimEnd('/').substringBeforeLast('/', "")
}

enum class ArchiveFormat { ZIP, TAR, TAR_GZ, GZ, UNKNOWN }

/**
 * Reading side of archive support: what is inside one, and unpacking some or
 * all of it.
 *
 * Zip covers jar and apk as well since they are zips underneath. Tar is parsed
 * by hand — it is a simple format of 512-byte headers and the platform has no
 * reader for it — which means .tar.gz, the other common thing people are handed,
 * works without pulling in a compression library.
 */
/** Suffix for a partly-written extracted entry. */
internal const val PART_SUFFIX = ".fspart"

/**
 * A free path for an extracted entry.
 *
 * Extraction opened the destination with FileOutputStream, which truncates, so
 * extracting an old backup into a folder replaced every file whose name matched
 * an entry — irreversibly, with nothing going to the Trash. The rest of the app
 * already uniquifies rather than clobber: VaultEngine.uniqueTarget,
 * TrashManager.restore, ArchiveManager.uniqueArchive.
 */
internal fun uniqueExtractTarget(out: File): File {
    if (!out.exists()) return out
    val name = out.name
    val base = name.substringBeforeLast('.', name)
    val ext = if (name.contains('.') && base != name) {
        "." + name.substringAfterLast('.')
    } else ""
    var n = 1
    var candidate = File(out.parentFile, "$base ($n)$ext")
    while (candidate.exists()) {
        n++
        candidate = File(out.parentFile, "$base ($n)$ext")
    }
    return candidate
}

/**
 * Where an archive entry called [name] may be written under [destination], or
 * null when it names its way out of it.
 *
 * Two checks, because each one alone leaves a hole:
 *
 * A '..' segment is refused before anything is resolved, so an entry never
 * gets to depend on where the destination happens to sit.
 *
 * Then the resolved path has to be the destination itself or sit beneath its
 * separator. Comparing the strings alone is not enough: a destination of
 * .../DCIM/Camera is a prefix of .../DCIM/Camera2, so every sibling folder
 * whose name merely starts the same way would have been fair game.
 *
 * Both separators are split on, so the rule reads the same on the JVM the
 * tests run on as it does on the device.
 */
internal fun safeExtractTarget(destination: File, name: String): File? {
    if (name.split('/', '\\').any { it == ".." }) return null
    val out = File(destination, name)
    val root = destination.canonicalPath
    val path = out.canonicalPath
    return if (path == root || path.startsWith(root + File.separator)) out else null
}

object ArchiveReader {

    private const val TAR_BLOCK = 512

    fun formatOf(file: File): ArchiveFormat {
        val name = file.name.lowercase()
        return when {
            name.endsWith(".tar.gz") || name.endsWith(".tgz") -> ArchiveFormat.TAR_GZ
            name.endsWith(".tar") -> ArchiveFormat.TAR
            name.endsWith(".gz") -> ArchiveFormat.GZ
            name.endsWith(".zip") || name.endsWith(".jar") || name.endsWith(".apk") ||
                name.endsWith(".aab") || name.endsWith(".epub") -> ArchiveFormat.ZIP
            else -> ArchiveFormat.UNKNOWN
        }
    }

    fun isSupported(file: File): Boolean = formatOf(file) != ArchiveFormat.UNKNOWN

    /** Lists the contents. Returns null when the file cannot be read as one. */
    suspend fun list(file: File): List<ArchiveEntry>? = withContext(Dispatchers.IO) {
        runCatching {
            when (formatOf(file)) {
                ArchiveFormat.ZIP -> listZip(file)
                ArchiveFormat.TAR -> FileInputStream(file).use { listTar(it) }
                ArchiveFormat.TAR_GZ -> FileInputStream(file).use {
                    GZIPInputStream(BufferedInputStream(it)).use { gz -> listTar(gz) }
                }
                // A .gz holds exactly one stream, and its size is not recorded
                // anywhere cheap to read, so it is reported as unknown.
                ArchiveFormat.GZ -> listOf(
                    ArchiveEntry(
                        name = file.name.removeSuffix(".gz"),
                        size = -1L,
                        compressedSize = file.length(),
                        isDirectory = false,
                        modified = file.lastModified(),
                    )
                )
                ArchiveFormat.UNKNOWN -> null
            }
        }.getOrNull()
    }

    private fun listZip(file: File): List<ArchiveEntry> = ZipFile(file).use { zf ->
        buildList {
            val entries = zf.entries()
            while (entries.hasMoreElements()) {
                val e = entries.nextElement()
                add(
                    ArchiveEntry(
                        name = e.name,
                        size = e.size.coerceAtLeast(-1L),
                        compressedSize = e.compressedSize.coerceAtLeast(0L),
                        isDirectory = e.isDirectory,
                        modified = e.time,
                    )
                )
            }
        }
    }

    private fun listTar(stream: InputStream): List<ArchiveEntry> = buildList {
        val header = ByteArray(TAR_BLOCK)
        while (true) {
            if (!stream.readFully(header)) break
            if (header.all { it == 0.toByte() }) break
            val name = header.string(0, 100)
            if (name.isEmpty()) break
            val size = header.octal(124, 12)
            val modified = header.octal(136, 12) * 1000
            val type = header[156].toInt().toChar()
            val prefix = header.string(345, 155)
            val full = if (prefix.isNotEmpty()) "$prefix/$name" else name
            if (type == '0' || type == '\u0000' || type == '5') {
                add(
                    ArchiveEntry(
                        name = full,
                        size = if (type == '5') 0 else size,
                        compressedSize = size,
                        isDirectory = type == '5' || full.endsWith("/"),
                        modified = modified,
                    )
                )
            }
            // Payloads are padded out to a whole number of blocks.
            val skip = ((size + TAR_BLOCK - 1) / TAR_BLOCK) * TAR_BLOCK
            var remaining = skip
            while (remaining > 0) {
                val jumped = stream.skip(remaining)
                if (jumped <= 0) break
                remaining -= jumped
            }
        }
    }

    /**
     * Unpacks into [destination]. When [selected] is given only those entries
     * are written, which is what makes pulling one file out of a large archive
     * possible without unpacking the rest.
     */
    suspend fun extract(
        archive: File,
        destination: File,
        selected: Set<String>? = null,
        onProgress: (ArchiveManager.Progress) -> Unit,
    ): ArchiveManager.Outcome = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        ArchiveManager.beginRun()
        val listing = list(archive)
            ?: return@withContext ArchiveManager.Outcome(
                false, 0, 0, destination.absolutePath, "This file is not a readable archive",
            )
        val wanted = listing.filter { !it.isDirectory && (selected == null || it.name in selected) }
        val totalBytes = wanted.sumOf { it.size.coerceAtLeast(0L) }

        if (!destination.exists() && !destination.mkdirs()) {
            return@withContext ArchiveManager.Outcome(
                false, 0, 0, destination.absolutePath, "Could not create the destination",
            )
        }

        var files = 0
        var bytes = 0L
        // Everything this run created, so cancelling can put the
        // destination back the way it was found.
        val created = mutableListOf<File>()

        fun target(name: String): File? = safeExtractTarget(destination, name)

        fun write(input: InputStream, out: File, name: String, declared: Long): File? {
            out.parentFile?.mkdirs()
            val dest = uniqueExtractTarget(out)
            // Write beside the target and rename once the entry is complete, so
            // a failure part way through leaves nothing rather than a half file.
            val part = File(dest.parentFile, dest.name + PART_SUFFIX)
            val buffer = ByteArray(256 * 1024)
            var written = 0L
            try {
                FileOutputStream(part).use { sink ->
                    while (true) {
                        val limit = if (declared >= 0) {
                            minOf(buffer.size.toLong(), declared - written).toInt()
                        } else buffer.size
                        if (ArchiveManager.isCancelled) error("Cancelled")
                        if (limit <= 0) break
                        val read = input.read(buffer, 0, limit)
                        if (read <= 0) break
                        sink.write(buffer, 0, read)
                        written += read
                        bytes += read
                        onProgress(
                            ArchiveManager.Progress(
                                currentName = name,
                                doneFiles = files,
                                totalFiles = wanted.size,
                                bytesDone = bytes,
                                bytesTotal = totalBytes,
                                startedAt = startedAt,
                            )
                        )
                    }
                }
            } catch (t: Throwable) {
                part.delete()
                throw t
            }
            if (!part.renameTo(dest)) {
                part.delete()
                return null
            }
            created.add(dest)
            return dest
        }

        val error = runCatching {
            when (formatOf(archive)) {
                ArchiveFormat.ZIP -> {
                    ZipFile(archive).use { zf ->
                        wanted.forEach { entry ->
                            if (ArchiveManager.isCancelled) error("Cancelled")
                            val out = target(entry.name) ?: return@forEach
                            val zipEntry = zf.getEntry(entry.name) ?: return@forEach
                            val made = zf.getInputStream(zipEntry).use { input ->
                                write(input, out, entry.displayName, -1L)
                            }
                            if (made != null) {
                                if (entry.modified > 0) made.setLastModified(entry.modified)
                                files++
                            }
                        }
                    }
                }

                ArchiveFormat.TAR, ArchiveFormat.TAR_GZ -> {
                    val raw = BufferedInputStream(FileInputStream(archive))
                    val stream = if (formatOf(archive) == ArchiveFormat.TAR_GZ) {
                        GZIPInputStream(raw)
                    } else raw
                    stream.use { input ->
                        val header = ByteArray(TAR_BLOCK)
                        while (true) {
                            if (ArchiveManager.isCancelled) error("Cancelled")
                            if (!input.readFully(header)) break
                            if (header.all { it == 0.toByte() }) break
                            val name = header.string(0, 100)
                            if (name.isEmpty()) break
                            val size = header.octal(124, 12)
                            val modified = header.octal(136, 12) * 1000
                            val type = header[156].toInt().toChar()
                            val prefix = header.string(345, 155)
                            val full = if (prefix.isNotEmpty()) "$prefix/$name" else name
                            val padding = (((size + TAR_BLOCK - 1) / TAR_BLOCK) * TAR_BLOCK) - size

                            val take = type != '5' && !full.endsWith("/") &&
                                (selected == null || full in selected)
                            if (take) {
                                val out = target(full)
                                if (out != null) {
                                    val made =
                                        write(input, out, full.substringAfterLast('/'), size)
                                    if (made != null) {
                                        if (modified > 0) made.setLastModified(modified)
                                        files++
                                    }
                                } else {
                                    input.skipExactly(size)
                                }
                            } else {
                                input.skipExactly(size)
                            }
                            input.skipExactly(padding)
                        }
                    }
                }

                ArchiveFormat.GZ -> {
                    val name = archive.name.removeSuffix(".gz")
                    val out = target(name)
                    if (out != null) {
                        val made = GZIPInputStream(
                            BufferedInputStream(FileInputStream(archive))
                        ).use { input -> write(input, out, name, -1L) }
                        if (made != null) files++
                    }
                }

                ArchiveFormat.UNKNOWN -> return@runCatching "Unsupported archive"
            }
            null
        }.getOrElse { throwable ->
            // An encrypted zip fails here rather than anywhere useful, and the
            // platform's reader cannot decrypt one, so say so plainly.
            if (throwable is ZipException &&
                throwable.message?.contains("encrypt", ignoreCase = true) == true
            ) {
                "This archive is password protected, which File Storm cannot open"
            } else {
                throwable.message ?: "Extraction failed"
            }
        }

        // A cancel puts back what it found. Nothing here overwrites -- a
        // name already taken becomes "name (1)" -- so every file this run
        // made is one that was not there before, and removing them leaves
        // the folder as the user left it rather than half unpacked.
        if (ArchiveManager.isCancelled) {
            created.forEach { it.delete() }
            created.mapNotNull { it.parentFile }.distinct().forEach { pruneEmpty(it, destination) }
            files = 0
            bytes = 0L
        }

        ArchiveManager.Outcome(
            ok = error == null && files > 0,
            files = files,
            bytes = bytes,
            target = destination.absolutePath,
            error = error ?: if (files == 0) "Nothing was extracted" else null,
        )
    }

    /**
     * Removes the folders an abandoned extraction made, up to but never
     * including [stop]. Only empty ones go, so a folder that was already
     * there with something in it is left alone.
     */
    private fun pruneEmpty(from: File, stop: File) {
        var dir: File? = from
        val root = stop.absolutePath
        while (dir != null && dir.absolutePath != root &&
            dir.absolutePath.startsWith(root + File.separator)
        ) {
            if (dir.list()?.isEmpty() != true || !dir.delete()) return
            dir = dir.parentFile
        }
    }

    // ── Small helpers for the tar reader ───────────────────────────────
    private fun InputStream.readFully(buffer: ByteArray): Boolean {
        var total = 0
        while (total < buffer.size) {
            val read = read(buffer, total, buffer.size - total)
            if (read < 0) return false
            total += read
        }
        return true
    }

    private fun InputStream.skipExactly(count: Long) {
        var remaining = count
        val scratch = ByteArray(8 * 1024)
        while (remaining > 0) {
            val jumped = skip(remaining)
            if (jumped > 0) {
                remaining -= jumped
                continue
            }
            // skip() may legitimately return 0, so fall back to reading.
            val read = read(scratch, 0, minOf(scratch.size.toLong(), remaining).toInt())
            if (read <= 0) return
            remaining -= read
        }
    }

    private fun ByteArray.string(offset: Int, length: Int): String {
        var end = offset
        while (end < offset + length && this[end] != 0.toByte()) end++
        return String(this, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun ByteArray.octal(offset: Int, length: Int): Long {
        val text = string(offset, length).trim { it == ' ' || it == '\u0000' }
        if (text.isEmpty()) return 0
        return text.toLongOrNull(8) ?: 0
    }
}
