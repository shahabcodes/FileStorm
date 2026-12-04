package com.shahaabapps.filestorm.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The two checks that now stand between a stat-field match and a delete. */
class FileCompareTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(name: String, bytes: ByteArray): File {
        val f = File(tmp.root, name)
        f.writeBytes(bytes)
        return f
    }

    private fun filled(size: Int, value: Int) = ByteArray(size) { value.toByte() }

    @Test
    fun `same length and different bytes is not equal`() {
        val a = file("a.bin", filled(300_000, 0x01))
        val b = file("b.bin", filled(300_000, 0x02))
        assertFalse(contentsEqual(a, b))
        assertFalse(endsEqual(a, b))
    }

    @Test
    fun `identical files are equal both ways`() {
        val bytes = filled(300_000, 0x03)
        val a = file("a.bin", bytes)
        val b = file("b.bin", bytes)
        assertTrue(contentsEqual(a, b))
        assertTrue(endsEqual(a, b))
    }

    @Test
    fun `a different length is never equal`() {
        val a = file("a.bin", filled(1000, 0x04))
        val b = file("b.bin", filled(1001, 0x04))
        assertFalse(contentsEqual(a, b))
        assertFalse(endsEqual(a, b))
    }

    @Test
    fun `a difference in the middle is caught only by the full compare`() {
        val left = filled(400_000, 0x05)
        val right = left.copyOf()
        right[200_000] = 0x06
        val a = file("a.bin", left)
        val b = file("b.bin", right)
        assertFalse(contentsEqual(a, b))
        assertTrue("the ends really are the same, and the docs say so", endsEqual(a, b))
    }

    @Test
    fun `a difference at the very end is caught by both`() {
        val left = filled(400_000, 0x07)
        val right = left.copyOf()
        right[right.size - 1] = 0x08
        val a = file("a.bin", left)
        val b = file("b.bin", right)
        assertFalse(contentsEqual(a, b))
        assertFalse(endsEqual(a, b))
    }

    @Test
    fun `a small file is covered end to end by both`() {
        val a = file("a.txt", "the quick brown fox".toByteArray())
        val b = file("b.txt", "the quick brown cat".toByteArray())
        assertFalse(contentsEqual(a, b))
        assertFalse(endsEqual(a, b))
    }

    @Test
    fun `an empty file is equal only to another empty file`() {
        val a = file("a.bin", ByteArray(0))
        val b = file("b.bin", ByteArray(0))
        val c = file("c.bin", filled(10, 0x09))
        assertTrue(contentsEqual(a, b))
        assertTrue(endsEqual(a, b))
        assertFalse(contentsEqual(a, c))
        assertFalse(endsEqual(a, c))
    }

    @Test
    fun `a missing file or a folder is never equal to anything`() {
        val a = file("a.bin", filled(10, 0x0A))
        val gone = File(tmp.root, "nope.bin")
        val dir = tmp.newFolder("sub")
        assertFalse(contentsEqual(a, gone))
        assertFalse(endsEqual(a, gone))
        assertFalse(contentsEqual(a, dir))
        assertFalse(endsEqual(a, dir))
    }
}
