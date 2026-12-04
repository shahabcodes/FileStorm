package com.shahaabapps.filestorm.data.jobs

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * An organize job in MOVE mode used to delete a source outright whenever the
 * destination held a file of the same name, size and modification time — three
 * stat fields, not one byte read. These tests hold the new line: a source only
 * goes when the copy at the destination is proven identical to it.
 */
class OrganizeSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val monthFormat = SimpleDateFormat("MMMMyyyy", Locale.ENGLISH)

    /** 2026-04-10 12:00 UTC — a fixed, in-the-past timestamp. */
    private val stamp = 1_776_168_000_000L

    @After
    fun tearDown() {
        JobRunner.cancel()
        JobRunner.clearFinished()
    }

    private fun write(dir: File, name: String, bytes: ByteArray, modified: Long): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        assertTrue(f.setLastModified(modified))
        return f
    }

    private fun filled(size: Int, value: Int) = ByteArray(size) { value.toByte() }

    private fun runJob(source: File, dest: File, move: Boolean): JobRunState {
        val job = OrganizeJob(
            name = "test",
            sources = listOf(source.absolutePath),
            destination = dest.absolutePath,
            move = move,
            includeSubfolders = true,
            createdAt = System.currentTimeMillis(),
        )
        assertTrue(JobRunner.start(job))
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val s = JobRunner.state.value
            if (s.phase == JobPhase.DONE || s.phase == JobPhase.FAILED ||
                s.phase == JobPhase.CANCELLED
            ) return s
            Thread.sleep(10)
        }
        throw AssertionError("job did not finish")
    }

    private fun monthDir(dest: File) = File(dest, monthFormat.format(Date(stamp)))

    @Test
    fun `a move never deletes a source that only looks like the file already there`() {
        val source = tmp.newFolder("camera")
        val dest = tmp.newFolder("organized")
        val mine = filled(120_000, 0x11)
        val theirs = filled(120_000, 0x22)
        write(source, "IMG_0001.jpg", mine, stamp)
        // Same name, same byte count, same mtime — and a different photo.
        val already = write(monthDir(dest), "IMG_0001.jpg", theirs, stamp)

        val s = runJob(source, dest, move = true)
        assertEquals(JobPhase.DONE, s.phase)
        assertEquals("nothing should have been treated as already in place", 0, s.skippedFiles)

        // The file that was already there is untouched.
        assertTrue(already.isFile)
        assertArrayEquals(theirs, already.readBytes())
        // And the moved photo arrived under a free name, with its bytes intact.
        val saved = File(monthDir(dest), "IMG_0001 (1).jpg")
        assertTrue("the source photo was lost", saved.isFile)
        assertArrayEquals(mine, saved.readBytes())
        assertFalse(File(source, "IMG_0001.jpg").exists())
    }

    @Test
    fun `a move does remove a source that is genuinely already there`() {
        val source = tmp.newFolder("camera")
        val dest = tmp.newFolder("organized")
        val bytes = filled(120_000, 0x33)
        val src = write(source, "IMG_0002.jpg", bytes, stamp)
        val already = write(monthDir(dest), "IMG_0002.jpg", bytes, stamp)

        val s = runJob(source, dest, move = true)
        assertEquals(1, s.skippedFiles)
        assertFalse("a proven duplicate source should be removed", src.exists())
        assertTrue(already.isFile)
        assertArrayEquals(bytes, already.readBytes())
        assertFalse(File(monthDir(dest), "IMG_0002 (1).jpg").exists())
    }

    @Test
    fun `a copy job leaves the source alone either way`() {
        val source = tmp.newFolder("camera")
        val dest = tmp.newFolder("organized")
        val mine = filled(120_000, 0x44)
        val src = write(source, "IMG_0003.jpg", mine, stamp)
        write(monthDir(dest), "IMG_0003.jpg", filled(120_000, 0x55), stamp)

        runJob(source, dest, move = false)
        assertTrue(src.isFile)
        assertArrayEquals(mine, src.readBytes())
        assertTrue(File(monthDir(dest), "IMG_0003 (1).jpg").isFile)
    }

    @Test
    fun `a finished copy never leaves a part file behind`() {
        val source = tmp.newFolder("camera")
        val dest = tmp.newFolder("organized")
        write(source, "IMG_0004.jpg", filled(2_000_000, 0x66), stamp)

        runJob(source, dest, move = false)
        val strays = monthDir(dest).listFiles().orEmpty().filter { it.name.endsWith(".fspart") }
        assertEquals(emptyList<File>(), strays)
        assertTrue(File(monthDir(dest), "IMG_0004.jpg").isFile)
    }

    /**
     * The ends check is enough to decline work, but not to delete. Two renders of
     * the same source differ only somewhere in the middle, so a MOVE has to read
     * all of it — this is the case that separates the two checks.
     */
    @Test
    fun `a move reads the whole file, not just its ends`() {
        val source = tmp.newFolder("camera")
        val dest = tmp.newFolder("organized")
        val mine = filled(400_000, 0x77)
        val theirs = mine.copyOf()
        theirs[200_000] = 0x78
        write(source, "IMG_0005.jpg", mine, stamp)
        val already = write(monthDir(dest), "IMG_0005.jpg", theirs, stamp)

        val s = runJob(source, dest, move = true)
        assertEquals("a middle-only difference must not count as already in place", 0, s.skippedFiles)
        assertArrayEquals(theirs, already.readBytes())
        val saved = File(monthDir(dest), "IMG_0005 (1).jpg")
        assertTrue("the source was deleted on an unproven match", saved.isFile)
        assertArrayEquals(mine, saved.readBytes())
    }

    private fun assertArrayEquals(expected: ByteArray, actual: ByteArray) {
        org.junit.Assert.assertArrayEquals(expected, actual)
    }
}
