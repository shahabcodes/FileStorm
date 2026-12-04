package com.shahaabapps.filestorm.data.vault

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The unlocked-key maps are written from Dispatchers.Default while a
 * passphrase is derived, from the UI thread when a vault is locked, and read
 * from the engine's workers when a run starts. On a plain HashMap a put that
 * resizes the table concurrently with a read can return null for a key that is
 * present — which the user sees as being asked again for the passphrase they
 * just typed — or leave the table in a state a later read never escapes.
 */
class VaultSessionThreadingTest {

    @get:Rule
    val temp = TemporaryFolder()

    @After
    fun tearDown() {
        VaultSession.lockAll()
    }

    @Test
    fun `keys stay readable while many threads open and close vaults`() {
        val roots = (0 until 64).map { File(temp.root, "vault$it") }
        val pool = Executors.newFixedThreadPool(8)
        val problems = ConcurrentLinkedQueue<String>()
        val start = CountDownLatch(1)

        // Every vault is opened once; half are closed again. Readers run flat
        // out against the same maps throughout.
        val writers = roots.mapIndexed { i, root ->
            Runnable {
                start.await()
                repeat(40) {
                    VaultSession.rememberForTest(root, ByteArray(32) { i.toByte() })
                    if (i % 2 == 0) VaultSession.lock(root)
                }
            }
        }
        val readers = (0 until 8).map {
            Runnable {
                start.await()
                repeat(400) {
                    roots.forEach { root ->
                        runCatching { VaultSession.keyFor(root) }
                            .onFailure { e -> problems.add(e.toString()) }
                    }
                }
            }
        }

        (writers + readers).forEach { pool.execute(it) }
        start.countDown()
        pool.shutdown()
        assertTrue("threads did not settle", pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(emptyList<String>(), problems.toList())

        // Every odd vault was opened and never closed, so its key must be
        // there — losing one is the symptom the user actually hits.
        roots.filterIndexed { i, _ -> i % 2 == 1 }.forEach { root ->
            assertNotNull("a key written by another thread went missing", VaultSession.keyFor(root))
        }
    }

    @Test
    fun `the revision counter does not lose bumps under concurrency`() {
        val before = VaultSession.revision.value
        val pool = Executors.newFixedThreadPool(8)
        val root = File(temp.root, "counted")
        repeat(8) {
            pool.execute {
                repeat(50) {
                    VaultSession.rememberForTest(root, ByteArray(32))
                }
            }
        }
        pool.shutdown()
        assertTrue(pool.awaitTermination(60, TimeUnit.SECONDS))
        assertEquals(before + 400, VaultSession.revision.value)
    }
}
