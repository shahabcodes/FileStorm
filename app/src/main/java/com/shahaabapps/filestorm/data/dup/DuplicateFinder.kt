package com.shahaabapps.filestorm.data.dup

import com.shahaabapps.filestorm.data.FileRepository
import com.shahaabapps.filestorm.data.FsEntry
import com.shahaabapps.filestorm.data.TrashManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

enum class DupPhase { IDLE, SCANNING, COMPARING, DONE, CANCELLED, FAILED }

/** Two hand-picked folders, or a sweep of everything on internal storage. */
enum class DupScope { TWO_FOLDERS, WHOLE_STORAGE }

data class DupPair(
    val id: Int,
    val pathA: String,
    val pathB: String,
    val name: String,
    val size: Long,
    val modified: Long = 0L,
) {
    /** The folder holding the copy that would be deleted. */
    val folder: String get() = pathB.substringBeforeLast(java.io.File.separatorChar, "")
    val folderName: String get() = folder.substringAfterLast(java.io.File.separatorChar)
}

data class DupState(
    val searchScope: DupScope = DupScope.TWO_FOLDERS,
    val folder1: String = "",
    val folder2: String = "",
    val deepCompare: Boolean = false,
    val includeHidden: Boolean = true,
    val phase: DupPhase = DupPhase.IDLE,
    val error: String? = null,
    val scannedFiles: Int = 0,
    /** 1 while indexing every file, 2 while collecting the repeats. */
    val pass: Int = 0,
    /** Files counted by pass 1, which gives pass 2 a real percentage. */
    val passTotal: Int = 0,
    val scannedBytes: Long = 0L,
    val currentFolder: String = "",
    val groupsFound: Int = 0,
    val pairs: List<DupPair> = emptyList(),
    val candidateCount: Int = 0,
    val comparedCount: Int = 0,
    val totalBytes: Long = 0L,
    val doneBytes: Long = 0L,
    val speedBps: Double = 0.0,
    val currentFileName: String = "",
    val startedAt: Long = 0L,
    val finishedAt: Long = 0L,
    val cleaning: Boolean = false,
    val cleanedCount: Int = -1,
    val cleanedBytes: Long = 0L,
    val truncatedBy: Int = 0,
    /** Same-name, same-size files the quick end check proved were different. */
    val quickSeparated: Int = 0,
    /** Pairs left untouched because the copy that would be kept was gone. */
    val cleanSkipped: Int = 0,
) {
    val isActive: Boolean get() = phase == DupPhase.SCANNING || phase == DupPhase.COMPARING
    val wholeStorage: Boolean get() = searchScope == DupScope.WHOLE_STORAGE
    /** Distinct files that would be freed, since one group can span many pairs. */
    val extraCopies: Int get() = pairs.map { it.pathB }.distinct().size
    val wastedBytes: Long get() = pairs.sumOf { it.size }
    val progress: Float
        get() = when {
            phase == DupPhase.COMPARING && totalBytes > 0 ->
                (doneBytes.toFloat() / totalBytes).coerceIn(0f, 1f)
            phase == DupPhase.COMPARING && candidateCount > 0 ->
                (comparedCount.toFloat() / candidateCount).coerceIn(0f, 1f)
            else -> 0f
        }
    val etaSeconds: Long
        get() = if (phase == DupPhase.COMPARING && speedBps > 1.0)
            ((totalBytes - doneBytes).coerceAtLeast(0) / speedBps).toLong() else -1

    /** Pass 2 knows its target, so it can show a real bar; pass 1 cannot. */
    val scanProgress: Float
        get() = if (pass == 2 && passTotal > 0)
            (scannedFiles.toFloat() / passTotal).coerceIn(0f, 1f) else 0f
    val scanElapsedSeconds: Long
        get() = if (startedAt > 0) (System.currentTimeMillis() - startedAt) / 1000 else 0
}

/**
 * Finds files that exist in BOTH folders (recursively) with the same name, size
 * and type.
 *
 * Name and size are only how candidates are grouped. Before a pair is reported
 * its two files must also agree on their first and last 64 KiB ([endsDigest]),
 * which costs little and keeps unrelated same-name-same-size files apart.
 * Optional deep compare goes further and proves every byte matches. Cleanup
 * moves one chosen side to the recoverable Trash.
 */
object DuplicateFinder {

    /** Beyond this the list stops being reviewable and starts being a memory bill. */
    private const val MAX_RESULTS = 20_000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(DupState())
    val state: StateFlow<DupState> = _state

    @Volatile
    private var cancelled = false

    /**
     * Sweeps all of internal storage and groups identical files wherever they
     * live. Each group keeps its first copy and reports the rest as extras.
     */
    fun startWholeStorage(deepCompare: Boolean, includeHidden: Boolean = true): Boolean {
        if (_state.value.isActive || _state.value.cleaning) return false
        cancelled = false
        _state.value = DupState(
            searchScope = DupScope.WHOLE_STORAGE,
            folder1 = FileRepository.rootPath,
            folder2 = "",
            deepCompare = deepCompare,
            includeHidden = includeHidden,
            phase = DupPhase.SCANNING,
            startedAt = System.currentTimeMillis(),
        )
        scope.launch { runWholeStorage(deepCompare, includeHidden) }
        return true
    }

    fun start(
        folder1: String,
        folder2: String,
        deepCompare: Boolean,
        includeHidden: Boolean = true,
    ): Boolean {
        if (_state.value.isActive || _state.value.cleaning) return false
        val f1 = File(folder1)
        val f2 = File(folder2)
        cancelled = false
        _state.value = DupState(
            searchScope = DupScope.TWO_FOLDERS,
            folder1 = folder1,
            folder2 = folder2,
            deepCompare = deepCompare,
            includeHidden = includeHidden,
            phase = DupPhase.SCANNING,
            startedAt = System.currentTimeMillis(),
        )
        if (!f1.isDirectory || !f2.isDirectory) {
            _state.value = _state.value.copy(phase = DupPhase.FAILED, error = "Pick two existing folders")
            return true
        }
        if (f1.absolutePath == f2.absolutePath) {
            _state.value = _state.value.copy(phase = DupPhase.FAILED, error = "The two folders must be different")
            return true
        }
        val p1 = f1.absolutePath + File.separator
        val p2 = f2.absolutePath + File.separator
        if (p1.startsWith(p2) || p2.startsWith(p1)) {
            _state.value = _state.value.copy(
                phase = DupPhase.FAILED,
                error = "One folder is inside the other — pick two separate folders",
            )
            return true
        }
        scope.launch { run(f1, f2, deepCompare, includeHidden) }
        return true
    }

    fun cancel() {
        cancelled = true
    }

    fun clearFinished() {
        if (!_state.value.isActive && !_state.value.cleaning) _state.value = DupState()
    }

    /**
     * Moves one side of the selected pairs to Trash. side 1 = folder1's copies.
     *
     * The results may be minutes old, and the copy being kept can have been
     * deleted or replaced in the meantime — from the compare sheet, the file
     * browser, or by unmounting the card it lived on. Deleting the other side
     * then leaves no copy at all, after a dialog that promised one would be
     * kept. So every pair is re-checked against the disk here, and a pair whose
     * survivor is gone or no longer the same size is left strictly alone.
     */
    fun deleteSide(side: Int, selectedIds: Set<Int>) {
        val s = _state.value
        if (s.phase != DupPhase.DONE || s.cleaning) return
        val chosen = s.pairs.filter { it.id in selectedIds }
        if (chosen.isEmpty()) return
        _state.value = s.copy(cleaning = true, cleanSkipped = 0)
        scope.launch {
            val victims = LinkedHashSet<String>()
            val unsafe = LinkedHashSet<Int>()
            for (pair in chosen) {
                val victim = File(if (side == 1) pair.pathA else pair.pathB)
                val survivor = File(if (side == 1) pair.pathB else pair.pathA)
                val keeps = runCatching {
                    survivor.isFile &&
                        survivor.length() == pair.size &&
                        survivor.canonicalPath != victim.canonicalPath
                }.getOrDefault(false)
                if (keeps) victims.add(victim.absolutePath) else unsafe.add(pair.id)
            }
            // A file that is some other selected pair's only survivor must stay.
            val survivors = chosen
                .filterNot { it.id in unsafe }
                .map { if (side == 1) it.pathB else it.pathA }
                .toSet()
            victims.removeAll(survivors)

            val entries = victims.mapNotNull { path ->
                val f = File(path)
                if (f.exists()) FsEntry.from(f) else null
            }
            val bytes = entries.sumOf { it.size }
            val failed = if (entries.isEmpty()) 0 else TrashManager.moveToTrash(entries)
            // Only the pairs actually acted on leave the list; a skipped pair
            // stays visible so the user can see it was not touched.
            val remaining = _state.value.pairs.filterNot { it.id in selectedIds && it.id !in unsafe }
            _state.value = _state.value.copy(
                cleaning = false,
                cleanedCount = entries.size - failed,
                cleanedBytes = bytes,
                cleanSkipped = unsafe.size,
                pairs = remaining,
            )
        }
    }

    /**
     * Whole-storage sweep. Android/data and Android/obb are app-private sandboxes
     * that are unreadable on modern Android, but Android/media is not — that is
     * where WhatsApp and friends keep real user files, so it stays in scope.
     */
    private suspend fun runWholeStorage(deepCompare: Boolean, includeHidden: Boolean) {
        val root = File(FileRepository.rootPath)

        // Holding every File on a 50 GB phone is hundreds of thousands of objects
        // and runs the heap out. Instead walk twice: the first pass remembers only
        // a 64-bit fingerprint per file and which fingerprints repeat, the second
        // keeps just the files whose fingerprint is known to repeat. Peak memory
        // is then a couple of long sets plus the actual duplicates.
        val seen = LongSet()
        val repeated = LongSet()
        var total = 0
        var bytes = 0L
        var repeats = 0
        _state.value = _state.value.copy(pass = 1)
        val counted = walk(root, includeHidden, onFolder = { folder ->
            _state.value = _state.value.copy(currentFolder = folder)
        }) { file, size ->
            total++
            bytes += size
            val fingerprint = fingerprint(file.name, size)
            if (!seen.add(fingerprint)) {
                repeated.add(fingerprint)
                repeats++
            }
            if (total % 400 == 0) {
                _state.value = _state.value.copy(
                    scannedFiles = total,
                    scannedBytes = bytes,
                    groupsFound = repeats,
                )
            }
        }
        if (cancelled || !counted) {
            _state.value = _state.value.copy(
                phase = DupPhase.CANCELLED,
                finishedAt = System.currentTimeMillis(),
            )
            return
        }
        _state.value = _state.value.copy(
            scannedFiles = total,
            scannedBytes = bytes,
            passTotal = total,
            groupsFound = repeats,
        )
        seen.clear()

        // Second pass. Grouping by the real key resolves any fingerprint collision.
        val groups = HashMap<String, MutableList<File>>()
        var seenInPass2 = 0
        var collected = 0
        _state.value = _state.value.copy(pass = 2, scannedFiles = 0, currentFolder = "")
        val kept = walk(root, includeHidden, onFolder = { folder ->
            _state.value = _state.value.copy(currentFolder = folder)
        }) { file, size ->
            seenInPass2++
            if (repeated.contains(fingerprint(file.name, size))) {
                groups.getOrPut(file.name.lowercase() + "|" + size) { mutableListOf() }.add(file)
                collected++
            }
            if (seenInPass2 % 400 == 0) {
                _state.value = _state.value.copy(
                    scannedFiles = seenInPass2,
                    groupsFound = collected,
                )
            }
        }
        if (cancelled || !kept) {
            _state.value = _state.value.copy(
                phase = DupPhase.CANCELLED,
                finishedAt = System.currentTimeMillis(),
            )
            return
        }

        var id = 0
        var skipped = 0
        var naive = 0
        var paired = 0
        var examined = 0
        val digests = HashMap<String, Long>()
        val candidates = mutableListOf<DupPair>()
        for (group in groups.values) {
            if (cancelled) break
            if (group.size < 2) continue
            naive += group.size - 1
            // A shared name and byte count is not proof. Unless the deep compare
            // below is going to read every byte anyway, split the group by what
            // its files actually start and end with, so two different photos
            // that happen to agree on both stay apart.
            val buckets: List<List<File>> = if (deepCompare) listOf(group) else {
                val byDigest = LinkedHashMap<Long, MutableList<File>>()
                for (file in group) {
                    if (cancelled) break
                    examined++
                    if (examined % 200 == 0) {
                        _state.value = _state.value.copy(currentFolder = file.parent ?: "")
                    }
                    val digest = digestOf(digests, file) ?: continue
                    byDigest.getOrPut(digest) { mutableListOf() }.add(file)
                }
                byDigest.values.toList()
            }
            for (bucket in buckets) {
                if (bucket.size < 2) continue
                paired += bucket.size - 1
                // Keep the oldest copy — it is the likeliest original — and report
                // every other copy as an extra that can be reclaimed.
                val sorted = bucket.sortedWith(compareBy({ it.lastModified() }, { it.absolutePath }))
                val keeper = sorted.first()
                for (extra in sorted.drop(1)) {
                    if (candidates.size >= MAX_RESULTS) {
                        skipped++
                        continue
                    }
                    candidates.add(
                        DupPair(
                            id = id++,
                            pathA = keeper.absolutePath,
                            pathB = extra.absolutePath,
                            name = extra.name,
                            size = extra.length(),
                            modified = extra.lastModified(),
                        )
                    )
                }
            }
        }
        _state.value = _state.value.copy(
            truncatedBy = skipped,
            quickSeparated = (naive - paired).coerceAtLeast(0),
            currentFolder = "",
        )
        finish(candidates, deepCompare)
    }

    /**
     * Streams every eligible file to [onFile] without building a list. Returns
     * false if the walk was cancelled.
     */
    private inline fun walk(
        root: File,
        includeHidden: Boolean,
        onFolder: (String) -> Unit = {},
        onFile: (File, Long) -> Unit,
    ): Boolean {
        val queue = ArrayDeque<File>()
        queue.add(root)
        val rootPath = root.absolutePath.trimEnd(File.separatorChar)
        while (queue.isNotEmpty()) {
            if (cancelled) return false
            val dir = queue.removeFirst()
            onFolder(dir.absolutePath)
            val children = dir.listFiles() ?: continue
            for (child in children) {
                if (child.name == ".FileStorm") continue
                if (!includeHidden && child.name.startsWith(".")) continue
                if (dir.absolutePath == rootPath && child.name == "Android") {
                    // Descend into Android/media only; the rest is app-private.
                    val media = File(child, "media")
                    if (media.isDirectory) queue.add(media)
                    continue
                }
                if (child.isDirectory) {
                    queue.add(child)
                } else {
                    val size = child.length()
                    // Empty files match every other empty file; never useful.
                    if (size > 0L) onFile(child, size)
                }
            }
        }
        return true
    }

    /**
     * How much of each end is read to tell same-name, same-size files apart.
     * At 64 KiB a file of 128 KiB or less is covered in full.
     */
    private const val QUICK_WINDOW = 64 * 1024

    /**
     * A 64-bit digest of a file's first and last [QUICK_WINDOW] bytes, mixed
     * with its length.
     *
     * Name and size on their own are not evidence: two different photos from
     * one camera very often share both, and so do recordings padded to the same
     * buffer size. Reading both ends costs at most 128 KiB per file and
     * separates nearly all of them — a real duplicate agrees on every byte, so
     * it always agrees on these. Returns null when the file cannot be read, and
     * the caller then treats it as unmatched rather than guessing.
     */
    private fun endsDigest(file: File): Long? = runCatching {
        val size = file.length()
        var h = -0x61c8864680b583ebL
        val buf = ByteArray(QUICK_WINDOW)
        fun mix(len: Int) {
            for (i in 0 until len) {
                h = (h xor buf[i].toLong()) * 0x100000001b3L
            }
        }
        RandomAccessFile(file, "r").use { raf ->
            mix(readAt(raf, 0L, buf))
            // Past two windows the ends do not overlap, so the tail adds something.
            if (size > QUICK_WINDOW * 2L) mix(readAt(raf, size - QUICK_WINDOW, buf))
        }
        (h xor size)
    }.getOrNull()

    private fun readAt(raf: RandomAccessFile, offset: Long, buf: ByteArray): Int {
        raf.seek(offset)
        var total = 0
        while (total < buf.size) {
            val read = raf.read(buf, total, buf.size - total)
            if (read < 0) break
            total += read
        }
        return total
    }

    /** [endsDigest] memoised per path, since one candidate is weighed many times. */
    private fun digestOf(cache: HashMap<String, Long>, file: File): Long? {
        val path = file.absolutePath
        cache[path]?.let { return it }
        val digest = endsDigest(file) ?: return null
        cache[path] = digest
        return digest
    }

    private fun fingerprint(name: String, size: Long): Long {
        var h = name.lowercase().hashCode().toLong() and 0xFFFFFFFFL
        h = h * 1_000_003L + size
        // Mix so that near-identical inputs land far apart in the table.
        h = h xor (h ushr 33)
        h *= -0xae502812aa7333L
        h = h xor (h ushr 29)
        return if (h == 0L) 1L else h
    }

    /**
     * Open-addressed set of non-zero longs. A HashSet<Long> would box every
     * entry — roughly 40 bytes each — which is exactly what has to be avoided
     * when there are hundreds of thousands of files.
     */
    private class LongSet(initialCapacity: Int = 1 shl 16) {
        private var keys = LongArray(initialCapacity)
        private var size = 0
        private var mask = initialCapacity - 1

        fun clear() {
            keys = LongArray(1 shl 12)
            mask = keys.size - 1
            size = 0
        }

        fun contains(key: Long): Boolean {
            var i = (key.hashCode() and mask)
            while (true) {
                val k = keys[i]
                if (k == 0L) return false
                if (k == key) return true
                i = (i + 1) and mask
            }
        }

        /** Returns true when the key was new. */
        fun add(key: Long): Boolean {
            var i = (key.hashCode() and mask)
            while (true) {
                val k = keys[i]
                if (k == 0L) {
                    keys[i] = key
                    size++
                    if (size * 10 >= keys.size * 7) grow()
                    return true
                }
                if (k == key) return false
                i = (i + 1) and mask
            }
        }

        private fun grow() {
            val old = keys
            keys = LongArray(old.size * 2)
            mask = keys.size - 1
            for (k in old) {
                if (k == 0L) continue
                var i = (k.hashCode() and mask)
                while (keys[i] != 0L) i = (i + 1) and mask
                keys[i] = k
            }
        }
    }

    private fun scanFiles(root: File, includeHidden: Boolean): List<File>? {
        val out = mutableListOf<File>()
        val queue = ArrayDeque<File>()
        queue.add(root)
        while (queue.isNotEmpty()) {
            if (cancelled) return null
            val dir = queue.removeFirst()
            val children = dir.listFiles() ?: continue
            for (child in children) {
                // The app's own trash is never a duplicate candidate.
                if (child.name == ".FileStorm") continue
                if (!includeHidden && child.name.startsWith(".")) continue
                if (child.isDirectory) queue.add(child)
                else {
                    // Matches the whole-storage walk: an empty file matches every
                    // other empty file, which is noise rather than a duplicate.
                    if (child.length() == 0L) continue
                    out.add(child)
                    if (out.size % 250 == 0) {
                        _state.value = _state.value.copy(scannedFiles = _state.value.scannedFiles + 250)
                    }
                }
            }
        }
        return out
    }

    private suspend fun run(f1: File, f2: File, deepCompare: Boolean, includeHidden: Boolean) {
        val files1 = scanFiles(f1, includeHidden)
        val files2 = if (files1 != null) scanFiles(f2, includeHidden) else null
        if (cancelled || files1 == null || files2 == null) {
            _state.value = _state.value.copy(phase = DupPhase.CANCELLED, finishedAt = System.currentTimeMillis())
            return
        }
        _state.value = _state.value.copy(scannedFiles = files1.size + files2.size)

        // Match on name (case-insensitive, which also matches the type/extension) + exact size.
        val index1 = HashMap<String, MutableList<File>>()
        for (f in files1) {
            val key = f.name.lowercase() + "|" + f.length()
            index1.getOrPut(key) { mutableListOf() }.add(f)
        }
        var id = 0
        var separated = 0
        var examined = 0
        val digests = HashMap<String, Long>()
        val candidates = mutableListOf<DupPair>()
        for (f in files2) {
            if (cancelled) break
            val key = f.name.lowercase() + "|" + f.length()
            val matches = index1[key] ?: continue
            if (matches.isEmpty()) continue
            // Pair with the first unclaimed copy on side 1 so one original
            // never "covers" for two different side-2 files. Unless the deep
            // compare is coming, that copy also has to start and end the same
            // way — a shared name and size alone pairs unrelated files.
            val partner = if (deepCompare) matches.removeAt(0) else {
                examined++
                if (examined % 200 == 0) {
                    _state.value = _state.value.copy(currentFolder = f.parent ?: "")
                }
                val digest = digestOf(digests, f)
                val at = if (digest == null) -1
                else matches.indexOfFirst { digestOf(digests, it) == digest }
                if (at < 0) {
                    separated++
                    continue
                }
                matches.removeAt(at)
            }
            candidates.add(
                DupPair(
                    id = id++,
                    pathA = partner.absolutePath,
                    pathB = f.absolutePath,
                    name = f.name,
                    size = f.length(),
                    modified = f.lastModified(),
                )
            )
        }
        if (cancelled) {
            _state.value = _state.value.copy(phase = DupPhase.CANCELLED, finishedAt = System.currentTimeMillis())
            return
        }
        _state.value = _state.value.copy(quickSeparated = separated, currentFolder = "")

        finish(candidates, deepCompare)
    }

    /** Shared tail: optionally prove the contents match, then publish the result. */
    private suspend fun finish(candidates: List<DupPair>, deepCompare: Boolean) {
        if (cancelled) {
            _state.value = _state.value.copy(
                phase = DupPhase.CANCELLED,
                finishedAt = System.currentTimeMillis(),
            )
            return
        }
        if (!deepCompare) {
            _state.value = _state.value.copy(
                phase = DupPhase.DONE,
                pairs = candidates,
                candidateCount = candidates.size,
                currentFolder = "",
                finishedAt = System.currentTimeMillis(),
            )
            return
        }

        // Deep compare pass: only byte-identical pairs survive.
        _state.value = _state.value.copy(
            phase = DupPhase.COMPARING,
            candidateCount = candidates.size,
            totalBytes = candidates.sumOf { it.size },
        )
        var emaBps = 0.0
        var lastSampleTime = System.currentTimeMillis()
        var lastSampleBytes = 0L
        fun sampleSpeed() {
            val now = System.currentTimeMillis()
            val dt = now - lastSampleTime
            if (dt >= 400) {
                val inst = (_state.value.doneBytes - lastSampleBytes) * 1000.0 / dt
                emaBps = if (emaBps == 0.0) inst else 0.75 * emaBps + 0.25 * inst
                lastSampleTime = now
                lastSampleBytes = _state.value.doneBytes
                _state.value = _state.value.copy(speedBps = emaBps)
            }
        }

        val confirmed = mutableListOf<DupPair>()
        for (pair in candidates) {
            if (cancelled) break
            _state.value = _state.value.copy(currentFileName = pair.name)
            val baseline = _state.value.doneBytes
            val equal = runCatching {
                contentsEqual(File(pair.pathA), File(pair.pathB)) { delta ->
                    _state.value = _state.value.copy(doneBytes = _state.value.doneBytes + delta)
                    sampleSpeed()
                }
            }.getOrDefault(false)
            if (equal) confirmed.add(pair)
            // Copying the whole confirmed list on every file is quadratic and
            // was the reason a large deep compare crawled; publish periodically.
            val shouldPublish = confirmed.size % 50 == 0
            _state.value = _state.value.copy(
                comparedCount = _state.value.comparedCount + 1,
                doneBytes = baseline + pair.size,
                pairs = if (shouldPublish) confirmed.toList() else _state.value.pairs,
            )
            sampleSpeed()
        }

        _state.value = _state.value.copy(
            phase = if (cancelled) DupPhase.CANCELLED else DupPhase.DONE,
            pairs = confirmed,
            finishedAt = System.currentTimeMillis(),
            speedBps = 0.0,
            currentFileName = "",
        )
    }

    private fun contentsEqual(a: File, b: File, onDelta: (Long) -> Unit): Boolean {
        if (!a.isFile || !b.isFile || a.length() != b.length()) return false
        FileInputStream(a).use { ia ->
            FileInputStream(b).use { ib ->
                val bufA = ByteArray(512 * 1024)
                val bufB = ByteArray(512 * 1024)
                while (true) {
                    if (cancelled) return false
                    val readA = ia.readFully(bufA)
                    val readB = ib.readFully(bufB)
                    if (readA != readB) return false
                    if (readA <= 0) return true
                    for (i in 0 until readA) {
                        if (bufA[i] != bufB[i]) return false
                    }
                    onDelta(readA.toLong())
                }
            }
        }
    }

    private fun FileInputStream.readFully(buffer: ByteArray): Int {
        var total = 0
        while (total < buffer.size) {
            val read = read(buffer, total, buffer.size - total)
            if (read < 0) return if (total == 0) -1 else total
            total += read
        }
        return total
    }
}
