package com.shahaabapps.filestorm.data.arrange

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Flatten is the worst case for a stat-field match: the file it compares against
 * is very often one this same run moved into the root moments ago out of another
 * subfolder, and renameTo preserves the modification time exactly. Two unrelated
 * clips sharing a name and a buffer-aligned size therefore matched on all three
 * and the second was deleted instead of being saved as "clip (1).mp4".
 */
class FlattenSafetyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val stamp = 1_776_168_000_000L

    @After
    fun tearDown() {
        ArrangeRunner.cancel()
        ArrangeRunner.reset()
    }

    private fun write(dir: File, name: String, bytes: ByteArray): File {
        val f = File(dir, name)
        f.parentFile?.mkdirs()
        f.writeBytes(bytes)
        assertTrue(f.setLastModified(stamp))
        return f
    }

    private fun filled(size: Int, value: Int) = ByteArray(size) { value.toByte() }

    private fun await(vararg want: ArrangePhase): ArrangeState {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val s = ArrangeRunner.state.value
            if (s.phase in want) return s
            Thread.sleep(10)
        }
        throw AssertionError("stuck in ${ArrangeRunner.state.value.phase}")
    }

    @Test
    fun `flatten keeps both of two different files that share a name and size`() {
        val root = tmp.newFolder("DCIM")
        val mine = filled(200_000, 0x11)
        val other = filled(200_000, 0x22)
        write(File(root, "sub-a"), "clip.mp4", mine)
        write(File(root, "sub-b"), "clip.mp4", other)

        ArrangeRunner.reset()
        ArrangeRunner.scan(root.absolutePath, ArrangeMode.FLATTEN)
        await(ArrangePhase.REVIEW_PLAN, ArrangePhase.FAILED)
        ArrangeRunner.startMoving()
        val s = await(ArrangePhase.REVIEW_CLEANUP, ArrangePhase.DONE, ArrangePhase.FAILED)

        assertEquals("neither file should have been treated as already in place", 0, s.skippedFiles)
        val landed = root.listFiles().orEmpty().filter { it.isFile }
        assertEquals(
            listOf("clip (1).mp4", "clip.mp4"),
            landed.map { it.name }.sorted(),
        )
        // Both originals survived, whichever order the walk visited them in.
        val contents = landed.map { it.readBytes().toList() }.toSet()
        assertEquals(setOf(mine.toList(), other.toList()), contents)
    }

    @Test
    fun `flatten still collapses a file that really is already in the root`() {
        val root = tmp.newFolder("DCIM")
        val bytes = filled(200_000, 0x33)
        val kept = write(root, "clip.mp4", bytes)
        val copy = write(File(root, "sub-a"), "clip.mp4", bytes)

        ArrangeRunner.reset()
        ArrangeRunner.scan(root.absolutePath, ArrangeMode.FLATTEN)
        await(ArrangePhase.REVIEW_PLAN, ArrangePhase.FAILED)
        ArrangeRunner.startMoving()
        await(ArrangePhase.REVIEW_CLEANUP, ArrangePhase.DONE, ArrangePhase.FAILED)

        assertTrue(kept.isFile)
        assertTrue("the proven duplicate should be gone", !copy.exists())
        assertEquals(
            listOf("clip.mp4"),
            root.listFiles().orEmpty().filter { it.isFile }.map { it.name },
        )
    }

    @Test
    fun `a finished flatten leaves no part files behind`() {
        val root = tmp.newFolder("DCIM")
        write(File(root, "sub-a"), "big.bin", filled(2_000_000, 0x44))

        ArrangeRunner.reset()
        ArrangeRunner.scan(root.absolutePath, ArrangeMode.FLATTEN)
        await(ArrangePhase.REVIEW_PLAN, ArrangePhase.FAILED)
        ArrangeRunner.startMoving()
        await(ArrangePhase.REVIEW_CLEANUP, ArrangePhase.DONE, ArrangePhase.FAILED)

        val strays = root.listFiles().orEmpty().filter { it.name.endsWith(".fspart") }
        assertEquals(emptyList<File>(), strays)
    }
}
