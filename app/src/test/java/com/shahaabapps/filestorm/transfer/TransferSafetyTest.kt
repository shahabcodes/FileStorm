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

    @Test
    fun `a folder that cannot be listed fails its item and keeps the source`() {
        val src = tmp.newFolder("source")
        val tree = File(src, "album")
        val locked = File(tree, "private")
        locked.mkdirs()
        File(locked, "secret.jpg").writeBytes(ByteArray(2048) { 0x11 })
        File(tree, "visible.jpg").writeBytes(ByteArray(1024) { 0x22 })

        // Only some filesystems can do this. Where they cannot there is nothing
        // to test, rather than something that silently passes.
        locked.setExecutable(false)
        locked.setReadable(false)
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

            assertEquals(ItemStatus.FAILED, job.items.single().status)
            assertTrue(
                "the source tree was removed after a copy that never happened",
                tree.isDirectory,
            )
        } finally {
            locked.setReadable(true)
            locked.setExecutable(true)
        }
        assertTrue(File(locked, "secret.jpg").isFile)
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
