package com.shahaabapps.filestorm.data

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Crash safety for the trash, proven off-device.
 *
 * The invariant: a file the user deleted is afterwards either back where it
 * was, or in the trash *with* a record of where it came from. Never in neither
 * place, and never in the trash with nothing pointing at it — an unrecorded
 * file cannot be restored, cannot be seen, and still holds the space.
 */
class TrashCrashTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File

    private val trashDir get() = File(root, ".FileStorm/Trash")
    private val indexFile get() = File(root, ".FileStorm/trash-index.json")

    @Before
    fun setUp() {
        root = tmp.newFolder("storage")
        TrashManager.rootOverride = root.absolutePath
        TrashManager.fs = TrashFs()
    }

    @After
    fun tearDown() {
        TrashManager.rootOverride = null
        TrashManager.fs = TrashFs()
    }

    private fun file(relative: String, body: String = relative): File {
        val f = File(root, relative)
        f.parentFile?.mkdirs()
        f.writeText(body)
        return f
    }

    private fun entry(f: File) = FsEntry.from(f)

    private fun trashContents() =
        trashDir.listFiles()?.filterNot { it.name.endsWith(".fsmeta") }.orEmpty()

    @Test
    fun `files are recoverable when the batch index was never written`() = runBlocking {
        val photos = (1..5).map { file("DCIM/p$it.jpg", "photo $it") }

        assertEquals(0, TrashManager.moveToTrash(photos.map { entry(it) }))
        photos.forEach { assertFalse("${it.name} left the folder", it.exists()) }

        // The process dies after the files have moved but before the one index
        // write at the end of the batch landed. That used to be the only record
        // of where any of them came from.
        assertTrue(indexFile.delete())

        TrashManager.refresh()
        val recovered = TrashManager.items
        assertEquals(5, recovered.size)
        assertEquals(
            photos.map { it.absolutePath }.sorted(),
            recovered.map { it.originalPath }.sorted(),
        )

        assertEquals(0, TrashManager.restore(recovered))
        photos.forEachIndexed { i, f ->
            assertTrue("${f.name} is back", f.exists())
            assertEquals("photo ${i + 1}", f.readText())
        }
    }

    @Test
    fun `an unreadable index is rebuilt rather than overwritten`() = runBlocking {
        val docs = (1..3).map { file("Docs/d$it.txt", "doc $it") }
        TrashManager.moveToTrash(docs.map { entry(it) })
        assertEquals(3, TrashManager.items.size)

        // Truncated mid-write: a parse failure used to read as "trash is empty".
        indexFile.writeText("""[{"trashName":"1700000000000_d1.txt","orig""")

        TrashManager.moveToTrash(listOf(entry(file("Docs/new.txt", "new"))))

        // The next delete used to write its single row over the only record of
        // the three files already in there.
        assertEquals(4, TrashManager.items.size)
        assertEquals(
            listOf("d1.txt", "d2.txt", "d3.txt", "new.txt"),
            TrashManager.items.map { it.name }.sorted(),
        )
        assertTrue(
            "the broken index is kept aside",
            File(root, ".FileStorm").listFiles()!!
                .any { it.name.startsWith("trash-index-broken-") },
        )
    }

    @Test
    fun `a source that will not fully delete never costs the trash copy`() = runBlocking {
        val album = File(root, "Album").apply { mkdirs() }
        (1..4).forEach { File(album, "p$it.jpg").writeText("photo $it") }

        TrashManager.fs = object : TrashFs() {
            // Trash on another volume, so the move is a real copy.
            override fun rename(src: File, target: File) = false

            // deleteRecursively carries on past a failure and only reports
            // false at the end, so by the time the caller hears about it some
            // of the source is already gone.
            override fun deleteTree(file: File): Boolean {
                File(file, "p1.jpg").delete()
                File(file, "p2.jpg").delete()
                return false
            }
        }

        assertEquals(0, TrashManager.moveToTrash(listOf(entry(album))))

        val copy = TrashManager.items.single().trashFile()
        assertTrue(copy.isDirectory)
        assertEquals(
            listOf("p1.jpg", "p2.jpg", "p3.jpg", "p4.jpg"),
            copy.listFiles()!!.map { it.name }.sorted(),
        )
        assertEquals("photo 1", File(copy, "p1.jpg").readText())
    }

    @Test
    fun `a failed copy never deletes what was already at the target`() = runBlocking {
        val report = file("Docs/report.pdf", "mine")

        TrashManager.fs = object : TrashFs() {
            override fun rename(src: File, target: File): Boolean {
                // Something unrelated is already sitting on the target path.
                target.parentFile?.mkdirs()
                target.writeText("someone else's")
                return false
            }
        }

        assertEquals(1, TrashManager.moveToTrash(listOf(entry(report))))

        val stranger = trashContents().single()
        assertEquals("someone else's", stranger.readText())
        assertTrue("the move failed, so the source stays", report.exists())
        assertEquals("mine", report.readText())
        assertTrue("no sidecar is left behind", TrashManager.items.isEmpty())
    }

    @Test
    fun `a restore that cannot clear the trash copy keeps the item listed`() = runBlocking {
        val notes = file("Docs/notes.txt", "notes")
        TrashManager.moveToTrash(listOf(entry(notes)))
        val item = TrashManager.items.single()

        TrashManager.fs = object : TrashFs() {
            override fun rename(src: File, target: File) = false
            override fun deleteTree(file: File) = false
        }

        assertEquals(0, TrashManager.restore(listOf(item)))
        assertTrue("restored to where it came from", notes.exists())
        assertEquals("notes", notes.readText())

        // The trash copy would not delete, so the row has to stay: a file in
        // there with no row and no sidecar can never be seen or emptied.
        assertTrue(item.trashFile().exists())
        assertEquals(1, TrashManager.items.size)
    }

    @Test
    fun `many files of the same name all survive the same trash folder`() = runBlocking {
        // Several of these land in the same millisecond, which is all the old
        // <millis>_<name> scheme had to tell them apart: they collided on one
        // path, where renameTo overwrites in silence.
        val copies = (1..200).map { file("F$it/photo.jpg", "from $it") }

        assertEquals(0, TrashManager.moveToTrash(copies.map { entry(it) }))
        assertEquals(200, TrashManager.items.size)
        assertEquals(200, TrashManager.items.map { it.trashPath }.toSet().size)
        assertEquals(200, trashContents().size)

        assertEquals(0, TrashManager.restore(TrashManager.items))
        copies.forEachIndexed { i, f ->
            assertTrue("copy ${i + 1} is back", f.exists())
            assertEquals("from ${i + 1}", f.readText())
        }
    }

    @Test
    fun `overlapping batches both end up in the index`() = runBlocking {
        val left = (1..20).map { file("L/l$it.txt", "l$it") }
        val right = (1..20).map { file("R/r$it.txt", "r$it") }

        coroutineScope {
            // Two read-modify-write batches at once: the second one's write
            // used to drop every row the first had added.
            val a = async { TrashManager.moveToTrash(left.map { entry(it) }) }
            val b = async { TrashManager.moveToTrash(right.map { entry(it) }) }
            assertEquals(0, a.await())
            assertEquals(0, b.await())
        }

        // Assert on the index file itself, before anything reconciles it: the
        // sidecars would quietly repair a clobbered index, which is the point
        // of them, but it would also hide the clobber from this test.
        assertEquals(40, JSONArray(indexFile.readText()).length())

        TrashManager.refresh()
        assertEquals(40, TrashManager.items.size)
    }

    @Test
    fun `emptying the trash never deletes outside a trash folder`() = runBlocking {
        val pictures = File(root, "Pictures").apply { mkdirs() }
        val stray = File(pictures, "stray.jpg").apply { writeText("stray") }
        val keep = File(pictures, "keep.jpg").apply { writeText("keep me") }

        // A row pointing at something that is not in a trash folder — a hand
        // edited index, or one written by a future version. emptyTrash deletes
        // each item's *parent* directory to catch untracked leftovers, so this
        // row used to take the whole of Pictures with it.
        indexFile.parentFile.mkdirs()
        indexFile.writeText(
            JSONArray().put(
                JSONObject()
                    .put("trashName", "stray.jpg")
                    .put("originalPath", File(root, "DCIM/stray.jpg").absolutePath)
                    .put("name", "stray.jpg")
                    .put("deletedAt", 1L)
                    .put("size", 5L)
                    .put("isDirectory", false)
                    .put("trashPath", stray.absolutePath)
            ).toString()
        )

        TrashManager.emptyTrash()

        assertTrue("Pictures survives", pictures.isDirectory)
        assertTrue("its other files survive", keep.exists())
        assertEquals("keep me", keep.readText())
        assertTrue(TrashManager.items.isEmpty())
    }
}
