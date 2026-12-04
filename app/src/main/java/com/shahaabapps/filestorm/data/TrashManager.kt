package com.shahaabapps.filestorm.data

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

data class TrashItem(
    val trashName: String,
    val originalPath: String,
    val name: String,
    val deletedAt: Long,
    val size: Long,
    val isDirectory: Boolean,
    /** Where it is now. Empty for items trashed before trash went per-volume. */
    val trashPath: String = "",
) {
    fun trashFile(): File =
        if (trashPath.isNotEmpty()) File(trashPath) else File(TrashManager.trashDir, trashName)
}

/**
 * Live progress for whichever trash operation is running. Every one of them can
 * take a while on a folder full of media, so they all report through here and a
 * single dialog renders it wherever the user happens to be.
 */
data class TrashProgress(
    val active: Boolean = false,
    val title: String = "",
    val done: Int = 0,
    val total: Int = 0,
    val bytesDone: Long = 0L,
    val bytesTotal: Long = 0L,
    val currentName: String = "",
    val failed: Int = 0,
) {
    val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * The two filesystem calls a move is made of, as an overridable seam.
 *
 * Production uses the real ones. The JVM tests subclass this to drive the
 * failure paths that matter — a rename that cannot work, a source that will not
 * fully delete — the same way VaultCrashTest injects a failure at each step
 * boundary. Those paths are where files used to be lost, so they are the ones
 * worth proving.
 */
internal open class TrashFs {
    open fun rename(src: File, target: File): Boolean = src.renameTo(target)
    open fun deleteTree(file: File): Boolean = file.deleteRecursively()
}

/**
 * Recoverable trash: deleted items move into a hidden app folder.
 *
 * **What is the record of truth.** Each trashed item gets a small `.fsmeta`
 * sidecar written next to it, naming where it came from, *before* the item
 * moves. `trash-index.json` is only a cache of those sidecars, so it can be
 * rebuilt from the trash folders at any time. It used to be the sole record,
 * written once after a whole batch had moved — so a process death partway
 * through left every file already moved with nothing saying where it came
 * from: invisible in Trash, impossible to restore, still holding the space.
 */
object TrashManager {

    /**
     * Trash work outlives the screen that started it.
     *
     * Every call site launched this from `rememberCoroutineScope()` or
     * `viewModelScope`, both of which die the moment the user navigates away —
     * mid-batch, with files already moved. The public functions still suspend,
     * but the work itself is a child of this scope, so leaving the screen
     * cancels only the caller's wait for it. Same pattern as
     * `FileRepository.deleteAsync`, `DuplicateFinder.deleteSide` and
     * `VerifyRunner.cleanUp`.
     */
    private val trashScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * One operation at a time. Two overlapping operations each did
     * read-index → mutate → write-whole-index, so the second one's write
     * dropped everything the first had added: files in the trash folder that
     * no index row pointed at.
     */
    private val lock = Mutex()

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private val _state = MutableStateFlow(TrashProgress())

    /** For the foreground service, which cannot read Compose state. */
    val state: StateFlow<TrashProgress> = _state.asStateFlow()

    var progress by mutableStateOf(TrashProgress())
        private set

    private fun post(p: TrashProgress) {
        progress = p
        _state.value = p
    }

    private fun begin(title: String, total: Int, bytesTotal: Long) {
        post(TrashProgress(active = true, title = title, total = total, bytesTotal = bytesTotal))
        // A big sweep deserves the same protection as a transfer: without a
        // foreground service Android is free to kill the process partway. Not
        // worth the notification churn for a handful of files, and starting one
        // is only permitted while the app is foregrounded, which it is when the
        // user has just confirmed a delete.
        if (total > SERVICE_THRESHOLD) {
            appContext?.let { ctx ->
                runCatching { com.shahaabapps.filestorm.transfer.TrashService.start(ctx) }
            }
        }
    }

    private fun step(name: String, bytes: Long, ok: Boolean) {
        val p = progress
        post(
            p.copy(
                done = p.done + 1,
                bytesDone = p.bytesDone + bytes,
                currentName = name,
                failed = p.failed + if (ok) 0 else 1,
            )
        )
    }

    private fun finish() {
        post(TrashProgress())
    }

    /**
     * Test seam: the primary volume root.
     *
     * Production reads it from [FileRepository], which needs Android. The JVM
     * tests point this at a temp directory so the crash-safety invariants can
     * be proven off-device, the way the vault's core is.
     */
    internal var rootOverride: String? = null
        set(value) {
            field = value
            // A different root is a different trash, so it has not been
            // scanned yet. Keeps each test independent of the ones before it.
            reconciled = false
        }

    internal var fs: TrashFs = TrashFs()

    private val primaryRoot: String get() = rootOverride ?: FileRepository.rootPath

    /** The primary volume's trash. Still where the index lives. */
    val trashDir: File get() = File(primaryRoot, ".FileStorm/Trash")
    private val indexFile: File get() = File(primaryRoot, ".FileStorm/trash-index.json")

    /** Suffix of the per-item sidecar written beside each trashed file. */
    private const val SIDECAR = ".fsmeta"

    /** Items above this in one batch get a foreground service. */
    private const val SERVICE_THRESHOLD = 20

    /**
     * The volume [file] sits on.
     *
     * Anything unrecognised resolves to primary storage, which is exactly what
     * happened before trash went per-volume — so an odd mount is no worse off.
     */
    private fun volumeRootOf(file: File): File {
        val primary = primaryRoot
        val path = file.absolutePath
        if (path == primary || path.startsWith("$primary/")) return File(primary)
        val parts = path.split(File.separatorChar).filter { it.isNotEmpty() }
        // Removable volumes mount at /storage/<id>; /storage/emulated is us.
        if (parts.size >= 2 && parts[0] == "storage" && parts[1] != "emulated") {
            return File("${File.separatorChar}${parts[0]}${File.separatorChar}${parts[1]}")
        }
        return File(primary)
    }

    /**
     * Trash on the same volume as the file, so deleting is a rename.
     *
     * A rename costs nothing and cannot half-finish, whatever the file's size.
     * Sending an SD card's files to a trash on internal storage meant a real
     * copy: minutes for a large video, internal space spent to free none, and
     * a chance of running out partway.
     *
     * A volume that will not take a trash folder — read-only, or gone — falls
     * back to primary, where the copy path still applies.
     */
    private fun trashDirFor(file: File): File {
        val dir = File(volumeRootOf(file), ".FileStorm/Trash")
        if (dir.isDirectory || dir.mkdirs()) return dir
        return trashDir.also { it.mkdirs() }
    }

    /**
     * A free path in [dir] for something called [name].
     *
     * The name used to be `<millis>_<name>` with nothing checking it was free,
     * so two files of the same name trashed in the same millisecond — the same
     * name in two folders, picked in one selection — landed on one path, where
     * `renameTo` overwrites without complaint. The first file was gone and the
     * index held two rows pointing at the one survivor.
     */
    private fun uniqueTrashTarget(dir: File, name: String): File {
        val stamp = System.currentTimeMillis()
        var candidate = File(dir, "${stamp}_$name")
        var n = 1
        while (candidate.exists() || sidecarOf(candidate).exists()) {
            candidate = File(dir, "${stamp}_${n}_$name")
            n++
        }
        return candidate
    }

    /**
     * Moves [src] to [target], copying only when a rename cannot work.
     */
    private fun relocate(src: File, target: File): Boolean {
        if (fs.rename(src, target)) return true
        // A target that was already there is not ours to clean up.
        // copyRecursively(overwrite = false) throws on one, and the recovery
        // branch below then deleted it — an unrelated file destroyed by a move
        // that never even started.
        val targetExisted = target.exists()
        val copied = runCatching {
            src.copyRecursively(target, overwrite = false)
        }.getOrDefault(false)
        if (!copied) {
            if (!targetExisted) runCatching { target.deleteRecursively() }
            return false
        }
        // The copy is complete, so from here the destination is the good one and
        // the source delete can never undo it. These two were &&-ed together:
        // deleteRecursively carries on past a failure and only reports false at
        // the end, so one undeletable file in a 500-photo folder made the whole
        // move "fail" and wiped the finished copy — after an arbitrary subset of
        // the source had already gone. A file left in both places is a nuisance;
        // a file in neither is not recoverable.
        runCatching { fs.deleteTree(src) }
        return true
    }

    var items by mutableStateOf<List<TrashItem>>(emptyList())
        private set

    /** Runs trash work on the process-scoped scope, one operation at a time. */
    private suspend fun <T> onTrashScope(block: () -> T): T =
        trashScope.async { lock.withLock { block() } }.await()

    suspend fun refresh() = onTrashScope {
        // Always a full scan: this is the pull-to-refresh of the trash.
        reconciled = true
        items = reconcile().filter { it.trashFile().exists() }
    }

    suspend fun moveToTrash(entries: List<FsEntry>): Int = onTrashScope {
        val index = indexNow().toMutableList()
        var failed = 0
        begin("Moving to Trash", entries.size, entries.sumOf { it.size })
        try {
            for (entry in entries) {
                val src = entry.toFile()
                if (!src.exists()) {
                    step(entry.name, entry.size, true)
                    continue
                }
                val target = uniqueTrashTarget(trashDirFor(src), entry.name)
                val item = TrashItem(
                    trashName = target.name,
                    originalPath = entry.path,
                    name = entry.name,
                    deletedAt = System.currentTimeMillis(),
                    size = entry.size,
                    isDirectory = entry.isDirectory,
                    trashPath = target.absolutePath,
                )
                // Write-ahead: the note saying where this file came from is on
                // disk before the file moves, so there is no instant at which a
                // moved file has no record. A sidecar that ends up with nothing
                // beside it is ignored by reconcile() and swept away.
                writeSidecar(item)
                val ok = relocate(src, target)
                if (ok) {
                    index.add(item)
                } else {
                    failed++
                    runCatching { sidecarOf(target).delete() }
                }
                step(entry.name, entry.size, ok)
            }
            writeIndex(index)
            items = index.filter { it.trashFile().exists() }
        } finally {
            finish()
        }
        failed
    }

    /**
     * Moves one file to the Trash without touching the app-wide progress
     * dialog, for callers that already show their own.
     *
     * The vault disposes of originals one at a time from several encryption
     * workers. Routed through [moveToTrash] that was a begin/finish cycle per
     * photo, so locking a folder of 500 flashed the trash dialog 500 times over
     * whatever the user was looking at. The index work is identical and runs
     * under the same lock.
     */
    suspend fun moveOneQuietly(entry: FsEntry): Boolean = onTrashScope {
        val src = entry.toFile()
        if (!src.exists()) return@onTrashScope true
        val index = indexNow().toMutableList()
        val target = uniqueTrashTarget(trashDirFor(src), entry.name)
        val item = TrashItem(
            trashName = target.name,
            originalPath = entry.path,
            name = entry.name,
            deletedAt = System.currentTimeMillis(),
            size = entry.size,
            isDirectory = entry.isDirectory,
            trashPath = target.absolutePath,
        )
        writeSidecar(item)
        if (!relocate(src, target)) {
            runCatching { sidecarOf(target).delete() }
            return@onTrashScope false
        }
        index.add(item)
        writeIndex(index)
        items = index.filter { it.trashFile().exists() }
        true
    }

    suspend fun restore(selection: List<TrashItem>): Int = onTrashScope {
        val index = indexNow().toMutableList()
        var failed = 0
        begin("Restoring", selection.size, selection.sumOf { it.size })
        try {
            for (item in selection) {
                val src = item.trashFile()
                if (!src.exists()) {
                    index.removeAll { it.isSameEntryAs(item) }
                    runCatching { sidecarOf(src).delete() }
                    step(item.name, item.size, true)
                    continue
                }
                var target = File(item.originalPath)
                target.parentFile?.mkdirs()
                if (target.exists()) {
                    val base = item.name.substringBeforeLast('.', item.name)
                    val ext = if (item.name.contains('.') && base != item.name)
                        "." + item.name.substringAfterLast('.') else ""
                    var n = 1
                    while (target.exists()) {
                        target = File(target.parentFile, "$base ($n)$ext")
                        n++
                    }
                }
                val ok = relocate(src, target)
                if (ok) {
                    // Only forget the item once the trash copy is really gone.
                    // relocate reports success as soon as the copy is safely at
                    // the destination, which is right — but dropping the row and
                    // the sidecar while the trash copy is still there would
                    // leave bytes nobody can see or empty.
                    if (!src.exists()) {
                        index.removeAll { it.isSameEntryAs(item) }
                        runCatching { sidecarOf(src).delete() }
                    }
                } else failed++
                step(item.name, item.size, ok)
            }
            writeIndex(index)
            items = index.filter { it.trashFile().exists() }
        } finally {
            finish()
        }
        failed
    }

    suspend fun deleteForever(selection: List<TrashItem>) = onTrashScope {
        val index = indexNow().toMutableList()
        begin("Deleting permanently", selection.size, selection.sumOf { it.size })
        try {
            for (item in selection) {
                val file = item.trashFile()
                val ok = runCatching { file.deleteRecursively() }.getOrDefault(false)
                runCatching { sidecarOf(file).delete() }
                index.removeAll { it.isSameEntryAs(item) }
                step(item.name, item.size, ok)
            }
            writeIndex(index)
            items = index.filter { it.trashFile().exists() }
        } finally {
            finish()
        }
    }

    /**
     * Deletes item by item rather than wiping the folder in one call, so the
     * user can see it working — emptying a full trash is not instant.
     */
    suspend fun emptyTrash() = onTrashScope {
        val index = indexNow()
        begin("Emptying Trash", index.size, index.sumOf { it.size })
        try {
            for (item in index) {
                val ok = runCatching { item.trashFile().deleteRecursively() }.getOrDefault(false)
                step(item.name, item.size, ok)
            }
            // Anything the index did not know about goes too — including
            // partials from older versions, which had no cleanup and could
            // leave them. isTrashDir is the guard: this takes the *parent* of
            // each item, so one malformed row whose trashPath sat at a volume
            // root would have had the entire volume deleted recursively.
            trashDirs(index).forEach { runCatching { it.deleteRecursively() } }
            writeIndex(emptyList())
            items = emptyList()
        } finally {
            finish()
        }
    }

    // ---- index and sidecars -------------------------------------------------

    /**
     * Index rows are the same entry when they point at the same file.
     *
     * Keying on trashName alone was only as unique as the millisecond clock
     * that produced it, so a collision made restoring or deleting one item drop
     * the other's row as well.
     */
    private fun TrashItem.isSameEntryAs(other: TrashItem): Boolean =
        if (trashPath.isNotEmpty() && other.trashPath.isNotEmpty()) trashPath == other.trashPath
        else trashName == other.trashName

    private fun sidecarOf(trashFile: File): File =
        File(trashFile.parentFile, trashFile.name + SIDECAR)

    private fun writeSidecar(item: TrashItem) {
        runCatching {
            val f = sidecarOf(item.trashFile())
            f.parentFile?.mkdirs()
            f.writeText(toJson(item).toString())
        }
    }

    /** True only for a real `…/.FileStorm/Trash` directory. */
    private fun isTrashDir(dir: File): Boolean =
        dir.absolutePath.replace(File.separatorChar, '/').endsWith("/.FileStorm/Trash")

    /** Every trash folder something might be sitting in. */
    private fun trashDirs(index: List<TrashItem>): List<File> {
        val dirs = mutableListOf(trashDir)
        index.mapNotNullTo(dirs) { it.trashFile().parentFile }
        // Removable volumes mount at /storage/<id> and each keeps its own
        // trash, which the index may have no row for after a rebuild.
        runCatching {
            File("${File.separatorChar}storage").listFiles()
                ?.filter { it.isDirectory && it.name != "emulated" && it.name != "self" }
                ?.forEach { dirs.add(File(it, ".FileStorm/Trash")) }
        }
        return dirs.filter { isTrashDir(it) }.distinctBy { it.absolutePath }
    }

    /** Whether the trash folders have been scanned since the process started. */
    private var reconciled = false

    /**
     * The index to work from.
     *
     * Scanning the trash folders is what recovers anything a killed process
     * left behind, but it only needs doing once per process: after that these
     * operations keep the index right themselves. VaultSession calls
     * moveToTrash once per file as it imports, so a scan on every call would
     * cost a full listing of the trash per photo. An index that will not parse
     * forces a rebuild whenever it happens.
     */
    private fun indexNow(): List<TrashItem> {
        if (reconciled) parseIndex()?.let { return it }
        reconciled = true
        return reconcile()
    }

    /**
     * Reconciles the index with what is really in the trash folders.
     *
     * Adopts anything with a sidecar that the index has no row for — left by a
     * process death mid-batch, or by an index that went unreadable — and sweeps
     * sidecars whose file is gone. This is what makes the index a cache rather
     * than the only record.
     */
    private fun reconcile(): List<TrashItem> {
        val index = readIndex().toMutableList()
        val known = HashSet<String>()
        index.forEach { known.add(it.trashFile().absolutePath) }
        var changed = false
        for (dir in trashDirs(index)) {
            val listed = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (f in listed) {
                if (!f.isFile || !f.name.endsWith(SIDECAR)) continue
                val payload = File(f.parentFile, f.name.removeSuffix(SIDECAR))
                if (!payload.exists()) {
                    // The move never happened, or the item has since been
                    // restored or deleted. Nothing left to point at.
                    runCatching { f.delete() }
                    continue
                }
                if (!known.add(payload.absolutePath)) continue
                val adopted = readSidecar(f) ?: continue
                index.add(adopted)
                changed = true
            }
        }
        // Two rows can never point at one file. Nothing here writes such a
        // pair any more, but an index from an older version can hold one, and
        // downstream that was a permanent crash on the Trash screen (b24).
        val unique = index.distinctBy { it.trashFile().absolutePath }
        if (changed || unique.size != index.size) writeIndex(unique)
        return unique
    }

    private fun readSidecar(f: File): TrashItem? =
        runCatching { fromJson(JSONObject(f.readText())) }.getOrNull()

    private fun toJson(item: TrashItem): JSONObject = JSONObject()
        .put("trashName", item.trashName)
        .put("originalPath", item.originalPath)
        .put("name", item.name)
        .put("deletedAt", item.deletedAt)
        .put("size", item.size)
        .put("isDirectory", item.isDirectory)
        .put("trashPath", item.trashPath)

    private fun fromJson(o: JSONObject) = TrashItem(
        trashName = o.getString("trashName"),
        originalPath = o.getString("originalPath"),
        name = o.getString("name"),
        deletedAt = o.getLong("deletedAt"),
        size = o.optLong("size", 0L),
        isDirectory = o.optBoolean("isDirectory", false),
        trashPath = o.optString("trashPath", ""),
    )

    /** null when the index exists but will not parse. */
    private fun parseIndex(): List<TrashItem>? {
        if (!indexFile.exists()) return emptyList()
        return runCatching {
            val array = JSONArray(indexFile.readText())
            buildList {
                for (i in 0 until array.length()) add(fromJson(array.getJSONObject(i)))
            }
        }.getOrNull()
    }

    private fun readIndex(): List<TrashItem> {
        parseIndex()?.let { return it }
        // An unparseable index used to be indistinguishable from an empty one,
        // so a truncated write made a full trash look empty and the next delete
        // wrote a one-row index over the only record of everything in it. Move
        // the broken file aside instead and let reconcile() rebuild from the
        // sidecars; keep the original in case it is ever worth reading by hand.
        runCatching {
            indexFile.renameTo(
                File(indexFile.parentFile, "trash-index-broken-${System.currentTimeMillis()}.json")
            )
        }
        return emptyList()
    }

    private fun writeIndex(index: List<TrashItem>) {
        runCatching {
            indexFile.parentFile?.mkdirs()
            val array = JSONArray()
            index.forEach { array.put(toJson(it)) }
            // Write to a temp file, flush it to the disk, then rename over the
            // live one. A plain writeText left the index truncated mid-JSON if
            // the process died or the volume filled during the write.
            val tmp = File(indexFile.parentFile, indexFile.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(array.toString().toByteArray())
                out.flush()
                runCatching { out.fd.sync() }
            }
            if (!tmp.renameTo(indexFile)) {
                indexFile.delete()
                if (!tmp.renameTo(indexFile)) tmp.delete()
            }
        }
    }
}
