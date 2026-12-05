package com.shahaabapps.filestorm.data.archive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.GZIPOutputStream

/**
 * The tar reader is written by hand -- the platform has none -- and had no
 * test of any kind. These build tars byte by byte so the 512-byte header
 * layout the reader depends on is pinned by something other than the reader
 * itself.
 */
class ArchiveTarTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class Tar {
        private val out = ByteArrayOutputStream()

        fun add(name: String, body: ByteArray, modified: Long = 0L) {
            val header = ByteArray(512)
            fun put(text: String, at: Int) {
                text.toByteArray().copyInto(header, at)
            }
            put(name, 0)
            put("0000644", 100)                                  // mode
            put(body.size.toString(8).padStart(11, '0'), 124)    // size, octal
            put(modified.toString(8).padStart(11, '0'), 136)     // mtime, octal
            header[156] = '0'.code.toByte()                      // a plain file
            put("ustar", 257)
            // The reader does not verify the checksum, and a real tar writes
            // spaces there while computing it, so spaces are what it gets.
            put("        ", 148)
            out.write(header)
            out.write(body)
            val padding = (512 - body.size % 512) % 512
            if (padding > 0) out.write(ByteArray(padding))
        }

        /** Writes the leading directories in the prefix field, as tar does. */
        fun addSplit(prefix: String, name: String, body: ByteArray) {
            val header = ByteArray(512)
            fun put(text: String, at: Int) {
                text.toByteArray().copyInto(header, at)
            }
            put(name, 0)
            put("0000644", 100)
            put(body.size.toString(8).padStart(11, '0'), 124)
            put("00000000000", 136)
            header[156] = '0'.code.toByte()
            put("ustar", 257)
            put("        ", 148)
            put(prefix, 345)
            out.write(header)
            out.write(body)
            val padding = (512 - body.size % 512) % 512
            if (padding > 0) out.write(ByteArray(padding))
        }

        fun finish(): ByteArray {
            out.write(ByteArray(1024))   // two empty blocks end a tar
            return out.toByteArray()
        }
    }

    private fun tarGz(build: Tar.() -> Unit): File {
        val tar = Tar().apply(build).finish()
        val file = File(tmp.root, "bundle.tar.gz")
        GZIPOutputStream(FileOutputStream(file)).use { it.write(tar) }
        return file
    }

    @Test
    fun `a tar gz round trips through the reader`() {
        val small = "notes".toByteArray()
        val large = ByteArray(300_000) { (it % 251).toByte() }
        val archive = tarGz {
            add("notes.txt", small)
            add("album/photo.bin", large)
        }

        val listing = runBlocking { ArchiveReader.list(archive) }
        assertEquals(
            listOf("album/photo.bin", "notes.txt"),
            listing!!.map { it.name }.sorted(),
        )

        val dest = tmp.newFolder("dest")
        val outcome = runBlocking { ArchiveReader.extract(archive, dest) {} }

        assertTrue(outcome.error ?: "", outcome.ok)
        assertEquals(2, outcome.files)
        assertArrayEqualsBytes(small, File(dest, "notes.txt").readBytes())
        assertArrayEqualsBytes(large, File(dest, "album/photo.bin").readBytes())
    }

    @Test
    fun `only the selected entry is unpacked`() {
        val archive = tarGz {
            add("notes.txt", "notes".toByteArray())
            add("album/photo.bin", ByteArray(200_000) { 0x44 })
        }

        val dest = tmp.newFolder("dest")
        val outcome = runBlocking {
            ArchiveReader.extract(archive, dest, selected = setOf("notes.txt")) {}
        }

        assertEquals(1, outcome.files)
        assertTrue(File(dest, "notes.txt").isFile)
        assertFalse(File(dest, "album/photo.bin").exists())
    }

    @Test
    fun `a tar entry cannot climb out of the destination either`() {
        val root = tmp.newFolder("DCIM")
        val camera = File(root, "Camera").apply { mkdirs() }
        val sibling = File(root, "Camera2").apply { mkdirs() }
        File(sibling, "IMG_0001.jpg").writeBytes(ByteArray(64) { 0x7F })

        val archive = tarGz {
            add("../Camera2/IMG_0001.jpg", ByteArray(4096) { 0x11 })
            add("harmless.txt", "kept".toByteArray())
        }

        val outcome = runBlocking { ArchiveReader.extract(archive, camera) {} }

        assertEquals(1, outcome.files)
        assertTrue(File(camera, "harmless.txt").isFile)
        assertEquals(
            "a file outside the chosen folder was overwritten",
            64,
            File(sibling, "IMG_0001.jpg").length().toInt(),
        )
        assertEquals("something new appeared beside it", 1, sibling.listFiles()!!.size)
    }

    @Test
    fun `a path split across the prefix field is put back together`() {
        // Over 100 characters, a tar puts the leading directories in a second
        // field at offset 345 and the reader has to rejoin them. Get that
        // wrong and the file lands at the top of the destination instead.
        val dirs = "photos/2024/summer/holiday/beach/morning/raw/originals"
        val archive = tarGz { addSplit(dirs, "IMG_0001.txt", "x".toByteArray()) }

        val listing = runBlocking { ArchiveReader.list(archive) }
        assertEquals(listOf("$dirs/IMG_0001.txt"), listing!!.map { it.name })

        val dest = tmp.newFolder("dest")
        runBlocking { ArchiveReader.extract(archive, dest) {} }
        assertTrue(File(dest, "$dirs/IMG_0001.txt").isFile)
    }

    private fun assertArrayEqualsBytes(expected: ByteArray, actual: ByteArray) {
        assertEquals("length", expected.size, actual.size)
        assertTrue("contents differ", expected.contentEquals(actual))
    }
}
