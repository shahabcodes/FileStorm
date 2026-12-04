package com.shahaabapps.filestorm.data.dup

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import com.shahaabapps.filestorm.data.TrashManager
import org.junit.Before
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * A shared name and byte count is how candidates are grouped, never why they are
 * reported. These tests hold that line: a pair only survives the quick pass when
 * both files really do start and end the same way.
 */
class DuplicateMatchTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Before
    fun setUp() {
        TrashManager.rootOverride = tmp.newFolder("volume").absolutePath
    }

    @After
    fun tearDown() {
        DuplicateFinder.cancel()
        DuplicateFinder.clearFinished()
        TrashManager.rootOverride = null
    }

    private fun awaitClean(): DupState {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val s = DuplicateFinder.state.value
            if (!s.cleaning && s.cleanedCount >= 0) return s
            Thread.sleep(10)
        }
        throw AssertionError("cleanup did not finish")
    }

    private fun write(dir: File, name: String, bytes: ByteArray): File {
        val file = File(dir, name)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        return file
    }

    /** Same length, filled with one repeated byte, so only the content differs. */
    private fun filled(size: Int, value: Int): ByteArray =
        ByteArray(size) { value.toByte() }

    private fun scan(a: File, b: File, deep: Boolean = false): DupState {
        DuplicateFinder.clearFinished()
        assertTrue(DuplicateFinder.start(a.absolutePath, b.absolutePath, deep))
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val s = DuplicateFinder.state.value
            if (s.phase == DupPhase.DONE || s.phase == DupPhase.FAILED ||
                s.phase == DupPhase.CANCELLED
            ) return s
            Thread.sleep(10)
        }
        throw AssertionError("scan did not finish")
    }

    @Test
    fun `two different files of the same name and size are not reported as copies`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        write(a, "IMG_0001.jpg", filled(300_000, 0x11))
        write(b, "IMG_0001.jpg", filled(300_000, 0x22))

        val s = scan(a, b)
        assertEquals(DupPhase.DONE, s.phase)
        assertEquals(emptyList<DupPair>(), s.pairs)
        assertEquals(1, s.quickSeparated)
    }

    @Test
    fun `genuine copies are still reported`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        val bytes = filled(300_000, 0x33)
        write(a, "IMG_0002.jpg", bytes)
        write(b, "IMG_0002.jpg", bytes)

        val s = scan(a, b)
        assertEquals(1, s.pairs.size)
        assertEquals(0, s.quickSeparated)
        assertEquals("IMG_0002.jpg", s.pairs[0].name)
    }

    @Test
    fun `a file is paired with the copy it actually matches, not the first namesake`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        // Both side-1 files share the name and size; only the second is the copy.
        write(File(a, "alpha"), "clip.mp4", filled(200_000, 0x44))
        val real = write(File(a, "beta"), "clip.mp4", filled(200_000, 0x55))
        write(b, "clip.mp4", filled(200_000, 0x55))

        val s = scan(a, b)
        assertEquals(1, s.pairs.size)
        assertEquals(real.absolutePath, s.pairs[0].pathA)
    }

    @Test
    fun `a difference only in the last bytes of a large file is caught`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        val left = filled(400_000, 0x66)
        val right = left.copyOf()
        right[right.size - 1] = 0x67
        write(a, "movie.mp4", left)
        write(b, "movie.mp4", right)

        val s = scan(a, b)
        assertEquals(emptyList<DupPair>(), s.pairs)
        assertEquals(1, s.quickSeparated)
    }

    @Test
    fun `a small file is covered end to end`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        write(a, "notes.txt", "the quick brown fox".toByteArray())
        write(b, "notes.txt", "the quick brown cat".toByteArray())

        val s = scan(a, b)
        assertEquals(emptyList<DupPair>(), s.pairs)
        assertEquals(1, s.quickSeparated)
    }

    /**
     * Honest about the limit: the quick pass reads the ends, so a file that
     * differs only in its middle still pairs. That is what deep compare is for,
     * and the UI says as much.
     */
    @Test
    fun `only a deep compare catches a difference in the middle`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        val left = filled(400_000, 0x77)
        val right = left.copyOf()
        right[200_000] = 0x78
        val fileA = write(a, "scan.pdf", left)
        val fileB = write(b, "scan.pdf", right)

        assertEquals(1, scan(a, b, deep = false).pairs.size)
        assertEquals(emptyList<DupPair>(), scan(a, b, deep = true).pairs)
        assertTrue(fileA.isFile && fileB.isFile)
    }

    @Test
    fun `nothing is deleted when the copy that would be kept is already gone`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        val bytes = filled(200_000, 0x21)
        val keeper = write(a, "receipt.pdf", bytes)
        val extra = write(b, "receipt.pdf", bytes)

        val pair = scan(a, b).pairs.single()
        // The user deleted the keeper from the browser after the scan ran.
        assertTrue(keeper.delete())

        DuplicateFinder.deleteSide(2, setOf(pair.id))
        val s = awaitClean()
        assertTrue("the only remaining copy was deleted", extra.isFile)
        assertEquals(0, s.cleanedCount)
        assertEquals(1, s.cleanSkipped)
        // The pair stays on screen, so the user can see it was not touched.
        assertEquals(listOf(pair.id), s.pairs.map { it.id })
    }

    @Test
    fun `nothing is deleted when the kept copy was replaced by a different file`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        val bytes = filled(200_000, 0x31)
        val keeper = write(a, "song.mp3", bytes)
        val extra = write(b, "song.mp3", bytes)

        val pair = scan(a, b).pairs.single()
        keeper.writeBytes(filled(900, 0x32))

        DuplicateFinder.deleteSide(2, setOf(pair.id))
        val s = awaitClean()
        assertTrue(extra.isFile)
        assertEquals(1, s.cleanSkipped)
    }

    @Test
    fun `the extra copy is trashed when the keeper is still intact`() {
        val a = tmp.newFolder("one")
        val b = tmp.newFolder("two")
        val bytes = filled(200_000, 0x41)
        val keeper = write(a, "photo.jpg", bytes)
        val extra = write(b, "photo.jpg", bytes)

        val pair = scan(a, b).pairs.single()
        DuplicateFinder.deleteSide(2, setOf(pair.id))
        val s = awaitClean()
        assertTrue(keeper.isFile)
        assertTrue("the extra copy should have gone to the trash", !extra.exists())
        assertEquals(1, s.cleanedCount)
        assertEquals(0, s.cleanSkipped)
        assertEquals(emptyList<Int>(), s.pairs.map { it.id })
    }
}
