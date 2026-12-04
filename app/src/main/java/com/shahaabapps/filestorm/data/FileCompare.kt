package com.shahaabapps.filestorm.data

import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile

/** How much of each end [endsEqual] reads. Covers a file of 128 KiB in full. */
private const val ENDS_WINDOW = 64 * 1024

/**
 * True when two files hold exactly the same bytes.
 *
 * A shared name, size and modification time is a heuristic, not proof: two
 * photos from one camera routinely agree on all three, and a copy preserves the
 * timestamp exactly. Anywhere such a match decides that the user's only copy of
 * something can be deleted, the bytes have to be read.
 */
internal fun contentsEqual(a: File, b: File, onDelta: (Long) -> Unit = {}): Boolean {
    if (!a.isFile || !b.isFile || a.length() != b.length()) return false
    FileInputStream(a).use { ia ->
        FileInputStream(b).use { ib ->
            val bufA = ByteArray(512 * 1024)
            val bufB = ByteArray(512 * 1024)
            while (true) {
                val readA = ia.readFully(bufA)
                val readB = ib.readFully(bufB)
                if (readA != readB) return false
                if (readA <= 0) return true
                for (i in 0 until readA) {
                    if (bufA[i] != bufB[i]) return false
                }
                onDelta(readA.toLong())
            }
        }
    }
}

/**
 * True when two files agree on their length and on their first and last 64 KiB.
 *
 * Far weaker than [contentsEqual] and much cheaper. For deciding that work can
 * be skipped — as opposed to deciding that a file can be deleted — it rules out
 * nearly every look-alike for at most 256 KiB of reading.
 */
internal fun endsEqual(a: File, b: File): Boolean = runCatching {
    if (!a.isFile || !b.isFile) return false
    val size = a.length()
    if (size != b.length()) return false
    RandomAccessFile(a, "r").use { ra ->
        RandomAccessFile(b, "r").use { rb ->
            if (!windowEqual(ra, rb, 0L)) return false
            // Past two windows the ends do not overlap, so the tail adds something.
            if (size > ENDS_WINDOW * 2L && !windowEqual(ra, rb, size - ENDS_WINDOW)) {
                return false
            }
        }
    }
    true
}.getOrDefault(false)

private fun windowEqual(a: RandomAccessFile, b: RandomAccessFile, offset: Long): Boolean {
    val bufA = ByteArray(ENDS_WINDOW)
    val bufB = ByteArray(ENDS_WINDOW)
    a.seek(offset)
    b.seek(offset)
    val readA = a.readUpTo(bufA)
    val readB = b.readUpTo(bufB)
    if (readA != readB) return false
    for (i in 0 until readA) {
        if (bufA[i] != bufB[i]) return false
    }
    return true
}

private fun RandomAccessFile.readUpTo(buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) {
        val read = read(buffer, total, buffer.size - total)
        if (read < 0) break
        total += read
    }
    return total
}

private fun FileInputStream.readFully(buffer: ByteArray): Int {
    var total = 0
    while (total < buffer.size) {
        val read = read(buffer, total, buffer.size - total)
        if (read < 0) return if (total == 0) -1 else total
        total += read
    }
    return total
}
