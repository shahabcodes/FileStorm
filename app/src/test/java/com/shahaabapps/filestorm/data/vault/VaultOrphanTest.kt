package com.shahaabapps.filestorm.data.vault

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/**
 * What an interrupted lock leaves behind, and what DONE is allowed to mean.
 *
 * allocate() claims a slot by creating the real file, so a run stopped before
 * a single byte is written leaves a zero-length .fsv. Listed as an encrypted
 * file it fails every later unlock, which keeps the keyfile and leaves the
 * folder marked as a vault with no way back to plain.
 *
 * Separately, DONE is documented as "the original is gone, nothing left to do"
 * and recovery skips a DONE record on that basis — so writing it while the
 * plaintext is still on disk means recovery walks past a readable copy of a
 * photo the user believes is encrypted.
 */
class VaultOrphanTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val passphrase = "correct horse battery staple".toCharArray()
    private val master = VaultCrypto.newMasterKey()

    private fun preamble(): VaultPreamble {
        val salt = VaultCrypto.newSalt()
        val aad = "FSV1".toByteArray(Charsets.US_ASCII)
        val kek = VaultCrypto.deriveKek(passphrase.copyOf(), salt, 1_000)
        return VaultPreamble(
            1, VaultCrypto.KDF_PBKDF2_SHA256, 1_000, salt,
            VaultCrypto.wrapKey(master, kek, aad), VaultCrypto.wrapKey(master, kek, aad),
        )
    }

    private fun vault(name: String): VaultFolder {
        val root = temp.newFolder(name)
        val folder = VaultFolder(root)
        folder.writeKeyFile(preamble())
        return folder
    }

    // ── b08: the empty claim ──────────────────────────────────────────

    @Test
    fun `a slot claimed but never written is not an encrypted file`() {
        val folder = vault("v1")
        val claim = folder.allocate()

        assertTrue("allocate should claim the name on disk", claim.isFile)
        assertEquals(0L, claim.length())
        assertEquals(emptyList<File>(), folder.sealedFiles())
    }

    @Test
    fun `sweeping clears empty claims and leaves real files alone`() {
        val folder = vault("v2")
        val orphan = folder.allocate()
        val real = folder.allocate()
        val source = File(folder.root, "photo.jpg")
        val payload = Random(7).nextBytes(50_000)
        source.writeBytes(payload)
        VaultContainer.encrypt(
            source = source, target = real, masterKey = master,
            preamble = folder.preamble()!!, relativePath = "photo.jpg",
        )

        assertEquals(1, folder.sweepEmptyClaims())
        assertFalse(orphan.exists())
        assertTrue(real.isFile)
        assertEquals(listOf(real.absolutePath), folder.sealedFiles().map { it.absolutePath })
        assertEquals(0, folder.sweepEmptyClaims())
    }

    @Test
    fun `an unlock is not blocked forever by an interrupted lock`() {
        val folder = vault("v3")
        val source = File(folder.root, "holiday.jpg")
        val payload = Random(8).nextBytes(80_000)
        source.writeBytes(payload)

        // One file encrypts cleanly; then the run dies right after claiming
        // the next slot, before anything is written to it.
        VaultEngine.lockFolder(folder, master, VaultOptions(workers = 1))
        val stranded = folder.allocate()
        assertTrue(stranded.isFile)

        val summary = VaultEngine.unlockFolder(folder, master, VaultOptions(workers = 1))
        assertEquals("the empty slot was treated as a file that failed", 0, summary.failed)
        assertEquals(1, summary.succeeded)
        assertArrayEquals(payload, File(folder.root, "holiday.jpg").readBytes())
        assertFalse("the folder should be plain again", folder.isVault())
    }

    @Test
    fun `recovery throws away the slot claimed for an interrupted file`() {
        val folder = vault("v4")
        val source = File(folder.root, "clip.mp4")
        source.writeBytes(Random(9).nextBytes(20_000))
        val target = folder.allocate()
        val tmp = File(target.parentFile, target.name + ".tmp")
        tmp.writeBytes(ByteArray(128))

        val journal = folder.journal
        journal.append(
            VaultRecord(
                "id-1", VaultState.WRITTEN, source.absolutePath,
                tmp.absolutePath, target.absolutePath,
            )
        )

        assertEquals(1, VaultOperations.recover(journal, master))
        assertFalse("the half-written temp should go", tmp.exists())
        assertFalse("the empty claim should go with it", target.exists())
        assertTrue("the original is what matters and it stays", source.isFile)
    }

    // ── b09: DONE has to mean the original is gone ────────────────────

    @Test
    fun `DONE is not recorded while the caller still has to dispose of the original`() {
        val folder = vault("v5")
        val source = File(folder.root, "passport.pdf")
        val payload = Random(10).nextBytes(30_000)
        source.writeBytes(payload)
        val target = folder.allocate()
        val journal = folder.journal

        val outcome = VaultOperations.encryptFile(
            source = source, target = target,
            temp = File(target.parentFile, target.name + ".tmp"),
            scratch = File(target.parentFile, target.name + ".check"),
            masterKey = master, preamble = folder.preamble()!!,
            relativePath = "passport.pdf", journal = journal,
            removeOriginal = false,
        )

        assertTrue(outcome.ok)
        assertTrue("the plaintext is still there", source.isFile)
        val states = journal.unfinished().map { it.state }
        assertEquals(
            "a record saying DONE would make recovery skip a readable original",
            listOf(VaultState.PLACED), states,
        )
    }

    @Test
    fun `recovery finishes the disposal the caller did not get to`() {
        val folder = vault("v6")
        val source = File(folder.root, "passport.pdf")
        source.writeBytes(Random(11).nextBytes(30_000))
        val target = folder.allocate()
        val journal = folder.journal

        VaultOperations.encryptFile(
            source = source, target = target,
            temp = File(target.parentFile, target.name + ".tmp"),
            scratch = File(target.parentFile, target.name + ".check"),
            masterKey = master, preamble = folder.preamble()!!,
            relativePath = "passport.pdf", journal = journal,
            removeOriginal = false,
        )
        // The process dies here, between placing the file and disposing of the
        // original. The next run picks the record up.
        assertEquals(1, VaultOperations.recover(journal, master))
        assertFalse("the plaintext should be gone now", source.exists())
        assertEquals(emptyList<VaultRecord>(), journal.unfinished())
    }

    @Test
    fun `recovery honours the caller's way of disposing of an original`() {
        val folder = vault("v7")
        val source = File(folder.root, "note.txt")
        source.writeBytes(Random(12).nextBytes(4_000))
        val target = folder.allocate()
        val journal = folder.journal

        VaultOperations.encryptFile(
            source = source, target = target,
            temp = File(target.parentFile, target.name + ".tmp"),
            scratch = File(target.parentFile, target.name + ".check"),
            masterKey = master, preamble = folder.preamble()!!,
            relativePath = "note.txt", journal = journal,
            removeOriginal = false,
        )

        val sentTo = ArrayList<String>()
        VaultOperations.recover(
            journal, master,
            dispose = { file ->
                // Stands in for "move to Trash": the file leaves, but not by
                // the plain delete the default would have used.
                sentTo.add(file.name)
                file.renameTo(File(temp.newFolder("trash-${file.name}"), file.name))
            },
        )
        assertEquals(listOf("note.txt"), sentTo)
        assertFalse(source.exists())
    }

    @Test
    fun `a file whose original could not be disposed of keeps its journal record`() {
        val folder = vault("v8")
        val source = File(folder.root, "stubborn.bin")
        val payload = Random(13).nextBytes(25_000)
        source.writeBytes(payload)

        // Disposal refuses, as it would with a full Trash or a read-only mount.
        val summary = VaultEngine.lockFolder(
            folder, master,
            VaultOptions(workers = 1, removeOriginal = { false }),
        )

        assertEquals(1, summary.succeeded)
        assertEquals(1, folder.sealedFiles().size)
        assertTrue("the original is still here, so there is work left", source.isFile)
        assertEquals(
            "clearing the journal would strand the plaintext",
            listOf(VaultState.PLACED), folder.journal.unfinished().map { it.state },
        )

        // A second run must not encrypt the same file all over again, which is
        // what produced "photo.jpg" and "photo (1).jpg" on the next unlock.
        VaultEngine.lockFolder(folder, master, VaultOptions(workers = 1))
        assertEquals(1, folder.sealedFiles().size)
        assertFalse(source.exists())

        VaultEngine.unlockFolder(folder, master, VaultOptions(workers = 1))
        assertArrayEquals(payload, File(folder.root, "stubborn.bin").readBytes())
        assertEquals(
            emptyList<String>(),
            folder.root.listFiles().orEmpty().filter { it.name.startsWith("stubborn (") }.map { it.name },
        )
    }
}
