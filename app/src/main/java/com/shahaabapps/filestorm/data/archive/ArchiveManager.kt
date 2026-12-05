package com.shahaabapps.filestorm.data.archive

import com.shahaabapps.filestorm.data.FileRepository
import com.shahaabapps.filestorm.data.FsEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** Creates and unpacks zip archives with live progress. */
object ArchiveManager {

    data class Progress(
        val currentName: String,
        val doneFiles: Int,
        val totalFiles: Int,
        val bytesDone: Long,
        val bytesTotal: Long,
        val startedAt: Long,
        val paused: Boolean = false,
        /** Time spent paused, so speed and ETA describe the work, not the wait. */
        val pausedMillis: Long = 0L,
        /** Bytes written so far, which is the interesting half of a zip. */
        val archiveBytes: Long = 0L,
    ) {
        val fraction: Float
            get() = if (bytesTotal > 0) (bytesDone.toFloat() / bytesTotal).coerceIn(0f, 1f) else 0f

        private val workingMillis: Long
            get() = (System.currentTimeMillis() - startedAt - pausedMillis).coerceAtLeast(1L)

        val speedBps: Double
            get() = if (bytesDone <= 0) 0.0 else bytesDone * 1000.0 / workingMillis

        val etaSeconds: Long
            get() {
                if (bytesDone <= 0 || paused) return -1
                val perByte = workingMillis.toDouble() / bytesDone
                return ((bytesTotal - bytesDone) * perByte / 1000).toLong()
            }

        /** How much smaller it is so far; null until it means anything. */
        val savedFraction: Float?
            get() = if (bytesDone < 1_000_000 || archiveBytes <= 0) null
            else (1f - archiveBytes.toFloat() / bytesDone).coerceIn(0f, 1f)
    }

    data class Outcome(
        val ok: Boolean,
        val files: Int,
        val bytes: Long,
        val target: String,
        val error: String? = null,
    )

    val supportedArchives = setOf("zip", "jar", "apk", "aab", "epub", "tar", "gz", "tgz")

    /** Marks an archive still being written. Never a finished file. */
    const val PART_SUFFIX = ".fspart"

    fun isArchive(file: File): Boolean = ArchiveReader.isSupported(file)

    @Volatile
    private var cancelled = false

    @Volatile
    private var paused = false

    /** Observed by the progress dialog so its button can read Pause or Resume. */
    val isPaused: Boolean get() = paused

    fun cancel() {
        cancelled = true
        paused = false
    }

    /**
     * Shared with ArchiveReader, which runs the extraction half of this and
     * has no flags of its own. The screen's Cancel button calls cancel() on
     * this object whichever of the two is working.
     */
    internal val isCancelled: Boolean get() = cancelled

    /**
     * Clears what a previous run left behind. A cancel that arrives after the
     * work has stopped used to sit on the singleton until the next zip() or
     * unzip() reset it, and the operation after that gave up at once.
     */
    internal fun beginRun() {
        cancelled = false
        paused = false
    }

    fun pause() {
        paused = true
    }

    fun resume() {
        paused = false
    }

    /**
     * Blocks while paused and returns the time spent waiting, so speed and ETA
     * can ignore it — otherwise a minute's pause makes the job look slow for
     * the rest of its run.
     */
    private fun awaitResume(): Long {
        if (!paused) return 0L
        val from = System.currentTimeMillis()
        while (paused && !cancelled) Thread.sleep(60)
        return System.currentTimeMillis() - from
    }

    /**
     * Compressing something already compressed spends CPU to save nothing. A
     * folder of photos or video is the common case for zipping, and storing it
     * rather than deflating it is several times faster for the same size.
     */
    private val alreadyCompressed = setOf(
        "jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif",
        "mp4", "mkv", "mov", "avi", "webm", "m4v", "3gp",
        "mp3", "aac", "m4a", "ogg", "opus", "flac", "wma",
        "zip", "jar", "apk", "aab", "gz", "tgz", "xz", "7z", "rar", "bz2",
        "pdf", "docx", "xlsx", "pptx", "epub",
    )

    /**
     * Progress used to be pushed on every buffer read — thousands of state
     * writes for one large file, each one recomposing the dialog. The work
     * itself was waiting on the UI.
     */
    private class Ticker(private val onProgress: (Progress) -> Unit) {
        private var last = 0L
        fun emit(progress: Progress, force: Boolean = false) {
            val now = System.currentTimeMillis()
            if (force || now - last >= 80) {
                last = now
                onProgress(progress)
            }
        }
    }

    /** Packs [entries] (files and whole folders) into [target]. */
    suspend fun zip(
        entries: List<FsEntry>,
        target: File,
        onProgress: (Progress) -> Unit,
    ): Outcome = withContext(Dispatchers.IO) {
        cancelled = false
        paused = false
        val ticker = Ticker(onProgress)
        var pausedMillis = 0L
        val startedAt = System.currentTimeMillis()

        // Written under a working name and renamed only once it is complete.
        //
        // Killing the app — swiped from recents, force stopped, out of memory —
        // stops this mid-write with no chance to tidy up. Writing straight to
        // the real name would leave a .zip that opens to an error, looks
        // finished in the folder, and is counted as a backup nobody made.
        // A leftover working file is unambiguous instead, and swept below.
        val part = File(target.parentFile, target.name + PART_SUFFIX)
        runCatching {
            target.parentFile?.listFiles()
                ?.filter { it.isFile && it.name.endsWith(PART_SUFFIX) }
                ?.forEach { it.delete() }
        }

        // Flatten the selection into (file, entry name) pairs first so totals and
        // progress are accurate before a single byte is written.
        val planned = mutableListOf<Pair<File, String>>()
        entries.forEach { entry ->
            val file = entry.toFile()
            if (!file.exists()) return@forEach
            if (file.isDirectory) {
                val base = file.parentFile?.absolutePath ?: ""
                val queue = ArrayDeque<File>()
                queue.add(file)
                while (queue.isNotEmpty()) {
                    val dir = queue.removeFirst()
                    val children = dir.listFiles() ?: continue
                    if (children.isEmpty()) {
                        planned.add(dir to dir.absolutePath.removePrefix("$base/") + "/")
                    }
                    children.forEach { child ->
                        if (child.isDirectory) queue.add(child)
                        else planned.add(child to child.absolutePath.removePrefix("$base/"))
                    }
                }
            } else {
                planned.add(file to file.name)
            }
        }

        if (planned.isEmpty()) {
            return@withContext Outcome(false, 0, 0, target.absolutePath, "Nothing to compress")
        }

        val totalBytes = planned.sumOf { if (it.first.isDirectory) 0L else it.first.length() }
        var bytesDone = 0L
        var doneFiles = 0

        val result = runCatching {
            ZipOutputStream(FileOutputStream(part).buffered()).use { zos ->
                val buffer = ByteArray(256 * 1024)
                planned.forEach { (file, entryName) ->
                    if (cancelled) error("Cancelled")
                    pausedMillis += awaitResume()
                    if (cancelled) error("Cancelled")
                    ticker.emit(
                        Progress(
                            file.name, doneFiles, planned.size, bytesDone, totalBytes,
                            startedAt, paused, pausedMillis, part.length(),
                        ),
                        force = true,
                    )
                    if (file.isDirectory) {
                        zos.putNextEntry(ZipEntry(entryName))
                        zos.closeEntry()
                    } else {
                        zos.setLevel(
                            if (file.extension.lowercase() in alreadyCompressed) {
                                java.util.zip.Deflater.NO_COMPRESSION
                            } else {
                                java.util.zip.Deflater.DEFAULT_COMPRESSION
                            }
                        )
                        val zipEntry = ZipEntry(entryName).apply { time = file.lastModified() }
                        zos.putNextEntry(zipEntry)
                        FileInputStream(file).use { input ->
                            while (true) {
                                if (cancelled) error("Cancelled")
                                if (paused) {
                                    ticker.emit(
                                        Progress(
                                            file.name, doneFiles, planned.size, bytesDone,
                                            totalBytes, startedAt, true, pausedMillis,
                                            part.length(),
                                        ),
                                        force = true,
                                    )
                                    pausedMillis += awaitResume()
                                    if (cancelled) error("Cancelled")
                                }
                                val read = input.read(buffer)
                                if (read < 0) break
                                zos.write(buffer, 0, read)
                                bytesDone += read
                                ticker.emit(
                                    Progress(
                                        file.name, doneFiles, planned.size,
                                        bytesDone, totalBytes, startedAt, false,
                                        pausedMillis, part.length(),
                                    )
                                )
                            }
                        }
                        zos.closeEntry()
                    }
                    doneFiles++
                }
            }
        }

        if (result.isFailure) {
            part.delete()
            FileRepository.invalidate(target.parent)
            return@withContext Outcome(
                false, doneFiles, bytesDone, target.absolutePath,
                result.exceptionOrNull()?.message ?: "Could not create the archive",
            )
        }
        // Same folder, so this is a rename: the archive appears whole or not
        // at all, never half of one.
        if (!part.renameTo(target)) {
            part.delete()
            FileRepository.invalidate(target.parent)
            return@withContext Outcome(
                false, doneFiles, bytesDone, target.absolutePath,
                "Could not finish writing the archive",
            )
        }
        FileRepository.invalidate(target.parent)
        Outcome(true, doneFiles, target.length(), target.absolutePath)
    }

    /** Unpacks [archive] into [destination], refusing entries that escape it. */
    suspend fun unzip(
        archive: File,
        destination: File,
        onProgress: (Progress) -> Unit,
    ): Outcome = withContext(Dispatchers.IO) {
        // This path only speaks ZIP, but the Extract menu is gated on
        // ArchiveReader.isSupported, which also accepts tar, tgz and gz. Read
        // as a zip, a tar yields no first entry, so the loop below used to end
        // immediately and report success with nothing unpacked. Hand anything
        // that is not a zip to the reader that can actually read it.
        if (ArchiveFormat.ZIP != ArchiveReader.formatOf(archive)) {
            return@withContext ArchiveReader.extract(archive, destination, null, onProgress)
        }
        cancelled = false
        val startedAt = System.currentTimeMillis()

        val totals = runCatching {
            ZipFile(archive).use { zf ->
                var count = 0
                var bytes = 0L
                val e = zf.entries()
                while (e.hasMoreElements()) {
                    val entry = e.nextElement()
                    if (!entry.isDirectory) {
                        count++
                        bytes += if (entry.size > 0) entry.size else 0L
                    }
                }
                count to bytes
            }
        }.getOrElse { 0 to 0L }

        if (!destination.exists() && !destination.mkdirs()) {
            return@withContext Outcome(false, 0, 0, destination.absolutePath, "Could not create the destination")
        }

        var doneFiles = 0
        var doneDirs = 0
        var bytesDone = 0L

        val result = runCatching {
            ZipInputStream(FileInputStream(archive).buffered()).use { zis ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    if (cancelled) error("Cancelled")
                    val entry = zis.nextEntry ?: break
                    // Zip-slip guard: an entry must never resolve outside the
                    // target. Shared with ArchiveReader so the two extraction
                    // paths cannot drift apart again.
                    val outFile = safeExtractTarget(destination, entry.name)
                    if (outFile == null) {
                        zis.closeEntry()
                        continue
                    }
                    if (entry.isDirectory) {
                        if (outFile.mkdirs()) doneDirs++
                    } else {
                        outFile.parentFile?.mkdirs()
                        onProgress(
                            Progress(
                                outFile.name, doneFiles, totals.first,
                                bytesDone, totals.second, startedAt,
                            )
                        )
                        // Same rule as ArchiveReader: never truncate a file
                        // that is already there, and never leave a partial one.
                        val dest = uniqueExtractTarget(outFile)
                        val part = File(dest.parentFile, dest.name + PART_SUFFIX)
                        FileOutputStream(part).use { output ->
                            while (true) {
                                if (cancelled) error("Cancelled")
                                val read = zis.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                bytesDone += read
                                onProgress(
                                    Progress(
                                        outFile.name, doneFiles, totals.first,
                                        bytesDone, totals.second, startedAt,
                                    )
                                )
                            }
                        }
                        if (!part.renameTo(dest)) {
                            part.delete()
                            error("Could not finish writing ${dest.name}")
                        }
                        if (entry.time > 0) dest.setLastModified(entry.time)
                        doneFiles++
                    }
                    zis.closeEntry()
                }
            }
        }

        FileRepository.invalidate(destination.absolutePath)
        FileRepository.invalidate(destination.parent)
        if (result.isFailure) {
            return@withContext Outcome(
                false, doneFiles, bytesDone, destination.absolutePath,
                result.exceptionOrNull()?.message ?: "Could not extract the archive",
            )
        }
        // An extraction that produced nothing at all is a failure, whatever the
        // stream did or did not throw. Saying "Extracted - 0 file(s)" under a
        // success tick invites the user to delete an archive that is still packed.
        if (doneFiles == 0 && doneDirs == 0) {
            return@withContext Outcome(
                false, 0, bytesDone, destination.absolutePath,
                "Nothing was extracted from this archive",
            )
        }
        Outcome(true, doneFiles, bytesDone, destination.absolutePath)
    }

    /** "photos" -> "photos.zip", avoiding an existing name. */
    fun uniqueArchive(folder: File, baseName: String): File {
        var candidate = File(folder, "$baseName.zip")
        var n = 1
        while (candidate.exists()) {
            candidate = File(folder, "$baseName ($n).zip")
            n++
        }
        return candidate
    }
}
