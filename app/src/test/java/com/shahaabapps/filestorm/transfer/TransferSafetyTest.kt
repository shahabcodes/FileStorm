package com.shahaabapps.filestorm.transfer

import com.shahaabapps.filestorm.data.FsEntry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A MOVE deletes the source once the copy reports success, so "success" has to
 * mean it. listFiles() returning null — an I/O error, a vanished mount, a
 * permission failure — is not an empty folder, and treating the two alike gave
 * an empty folder at the destination, a DONE item, and then a deleteRecursively
 * over a subtree that had never been copied.
 */
class TransferSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        TransferManager.cancel()
        TransferManager.clearFinished()
    }

    private fun await(): TransferJob {
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            val s = TransferManager.state.value
            if (!s.isActive && s.state != JobState.IDLE) return s
            Thread.sleep(10)
        }
        throw AssertionError("transfer did not finish: ${TransferManager.state.value.state}")
    }

    /** A tree with a subfolder the process is not allowed to list. */
    private fun lockedTree(): Pair<File, File> {
        val src = tmp.newFolder("source")
        val tree = File(src, "album")
        val locked = File(tree, "private")
        locked.mkdirs()
        File(locked, "secret.jpg").writeBytes(ByteArray(2048) { 0x11 })
        File(tree, "visible.jpg").writeBytes(ByteArray(1024) { 0x22 })
        locked.setExecutable(false)
        locked.setReadable(false)
        return tree to locked
    }

    @Test
    fun `a folder that cannot be listed fails its item and keeps the source`() {
        val (tree, locked) = lockedTree()

        // Only some filesystems can deny this. Where they cannot there is
        // nothing to test, rather than something that silently passes.
        try {
            assumeTrue(
                "this filesystem still lists an unreadable folder",
                locked.listFiles() == null,
            )

            val dest = tmp.newFolder("dest")
            // COPY, because a same-volume MOVE never reaches copyRecursive --
            // see the next test. This is the path that walks the tree, and the
            // one where mistaking null for "empty" loses a subtree.
            assertTrue(
                TransferManager.start(
                    listOf(FsEntry.from(tree)), dest.absolutePath, TransferOp.COPY,
                )
            )
            val job = await()

            assertEquals(ItemStatus.FAILED, job.items.single().status)
            assertTrue(
                "the source tree was removed after a copy that never happened",
                tree.isDirectory,
            )
            assertFalse(
                "an unreadable folder was reported copied as an empty one",
                File(dest, "album/private/secret.jpg").exists(),
            )
        } finally {
            locked.setReadable(true)
            locked.setExecutable(true)
        }
        assertTrue(File(locked, "secret.jpg").isFile)
    }

    @Test
    fun `a move on one volume carries an unreadable subfolder across whole`() {
        val (tree, locked) = lockedTree()
        val moved = File(tmp.root, "dest/album/private")

        try {
            assumeTrue(
                "this filesystem still lists an unreadable folder",
                locked.listFiles() == null,
            )

            val dest = tmp.newFolder("dest")
            assertTrue(
                TransferManager.start(
                    listOf(FsEntry.from(tree)), dest.absolutePath, TransferOp.MOVE,
                )
            )
            val job = await()

            // A rename moves the whole subtree at once, so a folder this
            // process cannot read is no obstacle and nothing is left behind.
            // Were this ever to report FAILED, the fast path has stopped
            // working and the copy below it is what has to be trusted.
            assertEquals(ItemStatus.DONE, job.items.single().status)
            assertFalse("the source survived a move", tree.exists())
            assertTrue("the folder did not arrive", moved.isDirectory)
        } finally {
            locked.setReadable(true)
            locked.setExecutable(true)
            moved.setReadable(true)
            moved.setExecutable(true)
        }
        assertTrue(
            "the file inside the unreadable folder was lost in the move",
            File(moved, "secret.jpg").isFile,
        )
    }

    /**
     * The engine is process-wide, so the caller has to be told when its request
     * did not start — the UI used to clear the selection and open the transfer
     * screen regardless, showing another transfer's progress.
     */
    @Test
    fun `a second transfer is refused while one is still running`() {
        val src = tmp.newFolder("source")
        val big = File(src, "big.bin")
        big.writeBytes(ByteArray(8 * 1024 * 1024))
        val dest = tmp.newFolder("dest")
        val entry = listOf(FsEntry.from(big))

        // start() publishes PREPARING before it launches anything, so this does
        // not depend on how far the first transfer has got.
        assertTrue(TransferManager.start(entry, dest.absolutePath, TransferOp.COPY))
        assertFalse(TransferManager.start(entry, dest.absolutePath, TransferOp.COPY))

        TransferManager.cancel()
        await()
    }
}
