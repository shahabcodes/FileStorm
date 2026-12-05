package com.shahaabapps.filestorm.data.archive

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Cancelling an extraction.
 *
 * The screen's only control during extraction is Cancel, and it calls
 * ArchiveManager.cancel(). ArchiveReader read no flag at all, so the tap did
 * nothing: a 4 GB archive unpacked to the end into a folder the user had
 * already decided was the wrong one, behind a dialog that cannot be dismissed.
 */
class ArchiveCancelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun tearDown() {
        ArchiveManager.beginRun()
    }

    /** Three entries, each big enough to report progress more than once. */
    private fun archiveOf(vararg names: String): File {
        val archive = File(tmp.root, "photos.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            names.forEachIndexed { i, name ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(ByteArray(1024 * 1024) { (i + 1).toByte() })
                zos.closeEntry()
            }
        }
        return archive
    }

    @Test
    fun `cancelling stops the extraction instead of running to the end`() {
        val archive = archiveOf("one.bin", "two.bin", "three.bin")
        val dest = tmp.newFolder("dest")

        val outcome = runBlocking {
            ArchiveReader.extract(archive, dest) { p ->
                // Once a whole entry is down, ask it to stop.
                if (p.doneFiles >= 1) ArchiveManager.cancel()
            }
        }

        assertFalse("a cancelled extraction reported success", outcome.ok)
        assertEquals("Cancelled", outcome.error)
        assertFalse("the last entry was extracted anyway", File(dest, "three.bin").exists())
    }

    @Test
    fun `cancelling leaves the folder as it was found`() {
        val archive = archiveOf("one.bin", "two.bin", "three.bin")
        val dest = tmp.newFolder("dest")
        val mine = File(dest, "holiday.jpg")
        mine.writeBytes(ByteArray(512) { 0x5A })

        runBlocking {
            ArchiveReader.extract(archive, dest) { p ->
                if (p.doneFiles >= 1) ArchiveManager.cancel()
            }
        }

        assertEquals(
            "a cancel left the destination half unpacked",
            listOf("holiday.jpg"),
            dest.list()!!.sorted(),
        )
        assertEquals("a file already there was touched", 512, mine.length().toInt())
    }

    @Test
    fun `an extraction that was cancelled does not stop the next one`() {
        val archive = archiveOf("one.bin", "two.bin", "three.bin")
        val first = tmp.newFolder("first")
        runBlocking {
            ArchiveReader.extract(archive, first) { p ->
                if (p.doneFiles >= 1) ArchiveManager.cancel()
            }
        }

        // The flag used to sit on the singleton until the next zip() or
        // unzip() cleared it, so the following run gave up before it began.
        val second = tmp.newFolder("second")
        val outcome = runBlocking { ArchiveReader.extract(archive, second) {} }

        assertTrue(outcome.error ?: "", outcome.ok)
        assertEquals(3, outcome.files)
        assertEquals(3, second.list()!!.size)
    }

    @Test
    fun `cancelling part way through one large file stops it`() {
        // One entry, so checking between entries would never come round
        // again -- this is the 4 GB archive from the report in miniature,
        // and only a check inside the byte loop can stop it.
        val archive = File(tmp.root, "big.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            zos.putNextEntry(ZipEntry("huge.bin"))
            repeat(16) { zos.write(ByteArray(1024 * 1024) { 0x33 }) }
            zos.closeEntry()
        }
        val dest = tmp.newFolder("dest")

        val outcome = runBlocking {
            ArchiveReader.extract(archive, dest) { p ->
                if (p.bytesDone > 0) ArchiveManager.cancel()
            }
        }

        assertEquals("Cancelled", outcome.error)
        assertTrue("the file was written in full anyway", dest.list()!!.isEmpty())
    }

    @Test
    fun `nothing half written is left behind`() {
        val archive = archiveOf("one.bin", "two.bin", "three.bin")
        val dest = tmp.newFolder("dest")

        runBlocking {
            ArchiveReader.extract(archive, dest) { p ->
                if (p.bytesDone > 0) ArchiveManager.cancel()
            }
        }

        assertTrue(
            "a part file survived the cancel",
            dest.walkTopDown().none { it.name.endsWith(ArchiveManager.PART_SUFFIX) },
        )
    }
}
