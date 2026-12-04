package com.shahaabapps.filestorm.data.vault

import android.content.Context
import com.shahaabapps.filestorm.data.FileRepository
import com.shahaabapps.filestorm.data.FsEntry
import com.shahaabapps.filestorm.data.TrashManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class VaultRun(
    val root: String = "",
    val locking: Boolean = true,
    val active: Boolean = false,
    val progress: VaultProgress = VaultProgress(VaultPhase.DONE),
    val summary: VaultSummary? = null,
)

/**
 * Holds whichever vaults are currently open, and runs the engine.
 *
 * Master keys live only in memory here — never written anywhere, never in
 * Keystore unless the user asks for biometric convenience, and dropped when the
 * vault locks. Locking is therefore just forgetting the key.
 */
object VaultSession {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Concurrent, because these are touched from three places at once: the UI
    // thread (VaultScreen reads keyFor/isUnlocked straight from a composable),
    // Dispatchers.Default while a passphrase is being derived, and the engine's
    // worker pool when a run starts. A plain HashMap resizing under a
    // concurrent read can return null for a key that is present, which showed
    // up as being asked for a passphrase just entered.
    private val unlocked = ConcurrentHashMap<String, ByteArray>()
    private val unlockedAt = ConcurrentHashMap<String, Long>()

    private val _run = MutableStateFlow(VaultRun())
    val run: StateFlow<VaultRun> = _run

    private val revisionCounter = AtomicInteger(0)
    private val _revision = MutableStateFlow(0)

    /**
     * Bumped whenever a vault opens or closes, so the UI recomposes.
     *
     * A flow rather than Compose state: these bumps come from the UI thread,
     * from Dispatchers.Default and from the engine's worker pool, and Compose
     * state is only safe to write from one of them. collectAsState does the
     * hand-off properly.
     */
    val revision: StateFlow<Int> = _revision

    private fun bumpRevision() {
        _revision.value = revisionCounter.incrementAndGet()
    }

    @Volatile
    private var cancelRequested = false

    /**
     * Both of these are called from composable bodies, so neither may write.
     * A key past its auto-lock window is reported as absent and swept on the
     * next call to [expire], which runs off the composition path.
     */
    fun isUnlocked(root: File): Boolean = keyFor(root) != null

    fun keyFor(root: File): ByteArray? {
        val path = root.absolutePath
        val key = unlocked[path] ?: return null
        return if (isStale(path)) null else key
    }

    private fun isStale(path: String): Boolean {
        val window = VaultPrefs.autoLock.millis
        if (window <= 0L || window == Long.MAX_VALUE) return false
        val at = unlockedAt[path] ?: return false
        return System.currentTimeMillis() - at > window
    }

    suspend fun unlock(root: File, passphrase: CharArray): Boolean = withContext(Dispatchers.Default) {
        val folder = VaultFolder(root)
        val key = folder.unlock(passphrase)
        if (key == null) {
            VaultLog.error("unlock refused for ${VaultEngine.shortId(root.absolutePath)}")
            return@withContext false
        }
        remember(root, key)
        VaultLog.info("unlocked ${VaultEngine.shortId(root.absolutePath)}")
        true
    }

    suspend fun unlockWithRecoveryCode(root: File, code: String): Boolean =
        withContext(Dispatchers.Default) {
            val key = VaultFolder(root).unlockWithRecoveryCode(code) ?: return@withContext false
            remember(root, key)
            VaultLog.info("unlocked with recovery code")
            true
        }

    /** Test seam: [remember] without deriving a key first. */
    internal fun rememberForTest(root: File, key: ByteArray) = remember(root, key)

    private fun remember(root: File, key: ByteArray) {
        unlocked[root.absolutePath] = key
        unlockedAt[root.absolutePath] = System.currentTimeMillis()
        bumpRevision()
    }

    fun lock(root: File) {
        // Anything opened for viewing was decrypted into cache; locking has to
        // take those with it or the lock is theatre.
        VaultMedia.clearCache()
        VaultCrypto.wipe(unlocked.remove(root.absolutePath))
        unlockedAt.remove(root.absolutePath)
        bumpRevision()
        VaultLog.info("locked ${VaultEngine.shortId(root.absolutePath)}")
    }

    /** Called when the app leaves the foreground. */
    fun lockAllIfLeaving() {
        if (VaultPrefs.autoLock == AutoLock.ON_LEAVE) lockAll()
    }

    fun lockAll() {
        VaultMedia.clearCache()
        unlocked.keys.toList().forEach { VaultCrypto.wipe(unlocked.remove(it)) }
        unlockedAt.clear()
        bumpRevision()
    }

    /**
     * Drops keys past the auto-lock window. Call it from somewhere that is
     * allowed to have side effects — never from a composable.
     */
    fun expireNow() = expire()

    private fun expire() {
        val stale = unlockedAt.keys.filter { isStale(it) }
        if (stale.isEmpty()) return
        stale.forEach {
            VaultCrypto.wipe(unlocked.remove(it))
            unlockedAt.remove(it)
        }
        VaultMedia.clearCache()
        bumpRevision()
    }

    // ── Running the engine ─────────────────────────────────────────────

    fun cancel() {
        cancelRequested = true
    }

    fun startLock(context: Context, root: File) = start(context, root, locking = true)

    fun startUnlock(context: Context, root: File) = start(context, root, locking = false)

    private fun start(context: Context, root: File, locking: Boolean) {
        if (_run.value.active) return
        val key = keyFor(root) ?: return
        cancelRequested = false
        _run.value = VaultRun(root.absolutePath, locking, active = true)
        VaultService.start(context)

        scope.launch {
            val folder = VaultFolder(root)
            VaultLog.info(
                (if (locking) "locking " else "unlocking ") +
                    VaultEngine.shortId(root.absolutePath)
            )
            val options = VaultPrefs.options { original -> disposeOriginal(original) }
                .copy(thumbnailFor = { file -> VaultMedia.thumbnailFor(file) })
            val listener = VaultEngine.Listener { progress ->
                _run.value = _run.value.copy(progress = progress)
            }
            val summary = if (locking) {
                VaultEngine.lockFolder(folder, key, options, listener, { cancelRequested }) {
                    VaultLog.detail(it)
                }
            } else {
                VaultEngine.unlockFolder(folder, key, options, listener, { cancelRequested }) {
                    VaultLog.detail(it)
                }
            }
            VaultLog.info(
                "finished: ${summary.succeeded} ok, ${summary.failed} failed" +
                    if (summary.cancelled) ", cancelled" else ""
            )
            summary.failures.take(20).forEach { VaultLog.error("${it.path}: ${it.reason}") }
            FileRepository.invalidate(root.absolutePath)
            if (!locking && summary.failed == 0 && !summary.cancelled) lock(root)
            _run.value = _run.value.copy(active = false, summary = summary)
            bumpRevision()
            VaultService.stop(context)
        }
    }

    /**
     * Trash keeps a way back but holds the space until it is emptied, which
     * matters when a folder is larger than the free space left. Deleting is the
     * default, and only ever happens after the encrypted copy has been verified.
     */
    private fun disposeOriginal(original: File): Boolean = runCatching {
        if (!VaultPrefs.originalsToTrash) return@runCatching original.delete()
        val entry = FsEntry.from(original)
        // Quietly: the vault run has its own progress, and routing each photo
        // through moveToTrash flashed the app-wide trash dialog once per file.
        runBlocking { TrashManager.moveOneQuietly(entry) }
    }.getOrDefault(false)

    fun clearSummary() {
        _run.value = _run.value.copy(summary = null)
    }
}
