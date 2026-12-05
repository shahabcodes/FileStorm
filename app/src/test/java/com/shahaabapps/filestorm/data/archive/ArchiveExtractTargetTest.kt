package com.shahaabapps.filestorm.data.archive

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Where an archive entry is allowed to land.
 *
 * The guard used to be a bare string prefix, which meant the destination's
 * own name was the only thing standing between an entry and every sibling
 * folder whose name began the same way.
 */
class ArchiveExtractTargetTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val back = 92.toChar()

    private fun dcim(): File {
        val root = tmp.newFolder("DCIM")
        File(root, "Camera").mkdirs()
        File(root, "Camera2").mkdirs()
        return root
    }

    @Test
    fun `a sibling folder whose name starts with the destination is not inside it`() {
        val camera = File(dcim(), "Camera")

        // The whole bug in one line: Camera2 begins with Camera.
        assertNull(safeExtractTarget(camera, "../Camera2/IMG_0001.jpg"))
    }

    @Test
    fun `an entry cannot climb out of the destination`() {
        val camera = File(dcim(), "Camera")

        assertNull(safeExtractTarget(camera, "../../escaped.txt"))
        assertNull(safeExtractTarget(camera, "nested/../../escaped.txt"))
        assertNull(safeExtractTarget(camera, ".."))
    }

    @Test
    fun `a windows separator does not smuggle a parent segment past the check`() {
        val camera = File(dcim(), "Camera")

        assertNull(safeExtractTarget(camera, "..${back}Camera2${back}IMG_0001.jpg"))
        assertNull(safeExtractTarget(camera, "nested${back}..${back}..${back}escaped.txt"))
    }

    @Test
    fun `a parent segment is refused by name even where it would land inside`() {
        val camera = File(dcim(), "Camera")

        // album/../IMG_0001.jpg resolves to Camera/IMG_0001.jpg, which is
        // perfectly safe. It is still refused, so the rule does not depend on
        // canonicalPath resolving the way it is expected to -- that call
        // touches the filesystem and can fail or follow a link.
        assertNull(safeExtractTarget(camera, "album/../IMG_0001.jpg"))
        assertNull(safeExtractTarget(camera, "album${back}..${back}IMG_0001.jpg"))
    }

    @Test
    fun `an ordinary entry is allowed where the archive puts it`() {
        val camera = File(dcim(), "Camera")

        val flat = safeExtractTarget(camera, "IMG_0001.jpg")
        assertNotNull(flat)
        assertEquals(File(camera, "IMG_0001.jpg").canonicalPath, flat!!.canonicalPath)

        val nested = safeExtractTarget(camera, "album/holiday/IMG_0002.jpg")
        assertNotNull(nested)
        assertEquals(
            File(camera, "album/holiday/IMG_0002.jpg").canonicalPath,
            nested!!.canonicalPath,
        )
    }

    @Test
    fun `an entry naming an absolute path stays under the destination`() {
        val camera = File(dcim(), "Camera")

        val out = safeExtractTarget(camera, "/etc/passwd")
        // Either refused outright or kept inside -- never the real /etc/passwd.
        if (out != null) {
            assertTrue(
                out.canonicalPath.startsWith(camera.canonicalPath + File.separator),
            )
        }
    }

    @Test
    fun `a link inside the destination cannot carry an entry out of it`() {
        val root = dcim()
        val camera = File(root, "Camera")
        val sibling = File(root, "Camera2")

        // The only way out that carries no '..' at all, and so the only case
        // that reaches the containment check. Creating one needs a privilege
        // Windows withholds, so this runs on the Linux build rather than here.
        val link = File(camera, "elsewhere")
        val made = runCatching {
            Files.createSymbolicLink(link.toPath(), sibling.toPath())
        }.isSuccess
        assumeTrue("this platform will not create a symbolic link", made)

        // Camera2 starts with Camera, so comparing the resolved path against
        // the destination as a bare string lets this straight through.
        assertNull(safeExtractTarget(camera, "elsewhere/IMG_0001.jpg"))
    }

    @Test
    fun `an archive that climbs out writes nothing outside the folder chosen`() {
        val root = dcim()
        val camera = File(root, "Camera")
        val sibling = File(root, "Camera2")
        File(sibling, "IMG_0001.jpg").writeBytes(ByteArray(64) { 0x7F })

        val archive = File(tmp.root, "crafted.zip")
        ZipOutputStream(FileOutputStream(archive)).use { zos ->
            zos.putNextEntry(ZipEntry("../Camera2/IMG_0001.jpg"))
            zos.write(ByteArray(2048) { 0x11 })
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("harmless.txt"))
            zos.write("kept".toByteArray())
            zos.closeEntry()
        }

        val outcome = runBlocking {
            ArchiveReader.extract(archive, camera) {}
        }

        assertTrue("the harmless entry was extracted", File(camera, "harmless.txt").isFile)
        assertEquals("only the harmless entry was written", 1, outcome.files)
        assertEquals(
            "a file outside the chosen folder was overwritten",
            64,
            File(sibling, "IMG_0001.jpg").length().toInt(),
        )
        assertFalse(
            "the escaping entry was written to the sibling folder anyway",
            File(sibling, "IMG_0001.jpg (1)").exists(),
        )
        assertEquals(
            "the escaping entry landed somewhere under the sibling folder",
            1,
            sibling.listFiles()!!.size,
        )
    }
}
