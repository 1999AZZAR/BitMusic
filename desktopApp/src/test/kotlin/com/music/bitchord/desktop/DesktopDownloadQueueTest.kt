package com.music.bitchord.desktop

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The download queue's bookkeeping.
 *
 * The transfer itself is stood in for — the real one reaches the network and writes to the
 * listener's own Music folder — so these pin the part that decides what is queued, in what order,
 * and what a cancel does to it.
 */
class DesktopDownloadQueueTest {

    private fun song(id: String) = Song(videoId = id, title = "Track $id", artist = "Artist", thumbnailUrl = "")

    /** Every transfer stays open until the test finishes it. */
    private val gates = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    private fun gate(id: String) = gates.getOrPut(id) { CompletableDeferred() }

    @BeforeTest
    fun setUp() {
        DesktopDownloadQueue.transfer = { song, _ ->
            gate(song.videoId).await()
            Result.success(song)
        }
    }

    @AfterTest
    fun tearDown() {
        // The stub stays installed: a straggling worker must not reach the real downloader.
        DesktopDownloadQueue.cancelAll()
    }

    private fun state(id: String) = DesktopDownloadQueue.active.value[id]?.state

    private suspend fun until(condition: () -> Boolean) = withTimeout(5_000) {
        while (!condition()) delay(5)
    }

    @Test
    fun `cancelling one running download leaves the rest to finish`() = runBlocking {
        val ids = (1..6).map { "run$it" }
        ids.forEach { DesktopDownloadQueue.enqueue(song(it)) }
        until { ids.take(4).all { state(it) is DesktopDownloadState.Running } }

        DesktopDownloadQueue.cancel("run1")
        until { state("run5") is DesktopDownloadState.Running }
        ids.drop(1).take(4).forEach { assertTrue(state(it) is DesktopDownloadState.Running, it) }
        assertEquals(DesktopDownloadState.Queued, state("run6"))

        ids.drop(1).forEach { gate(it).complete(Unit) }
        until { ids.none { it in DesktopDownloadQueue.active.value } }
    }

    @Test
    fun `a cancelled transfer finishing late leaves its replacement alone`() = runBlocking {
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        val lateProgressSent = CompletableDeferred<Unit>()
        DesktopDownloadQueue.transfer = { song, onProgress ->
            if (calls.incrementAndGet() == 1) {
                // Blocking, like a socket read: cancellation cannot interrupt it.
                release.await(5, TimeUnit.SECONDS)
                onProgress(1, 2)
                lateProgressSent.complete(Unit)
            } else {
                gate(song.videoId).await()
            }
            Result.success(song)
        }
        DesktopDownloadQueue.enqueue(song("again"))
        until { calls.get() == 1 }
        DesktopDownloadQueue.cancel("again")
        DesktopDownloadQueue.enqueue(song("again"))
        until { calls.get() == 2 }

        release.countDown()
        withTimeout(5_000) { lateProgressSent.await() }
        delay(50)
        assertEquals(DesktopDownloadState.Running(0f), state("again"))

        gate("again").complete(Unit)
        until { "again" !in DesktopDownloadQueue.active.value }
    }

    @Test
    fun `a track is queued once however many times it is asked for`() {
        DesktopDownloadQueue.enqueue(song("a"))
        DesktopDownloadQueue.enqueue(song("a"))
        assertEquals(1, DesktopDownloadQueue.active.value.count { it.key == "a" })
    }

    @Test
    fun `the queue keeps the order it was asked in`() {
        listOf("a", "b", "c").forEach { DesktopDownloadQueue.enqueue(song(it)) }
        val order = DesktopDownloadQueue.active.value.values
            .sortedBy(DesktopDownloadItem::sequence)
            .map { it.song.videoId }
        assertEquals(listOf("a", "b", "c"), order.take(3))
    }

    @Test
    fun `a cancelled track leaves the manager rather than sitting in it`() {
        DesktopDownloadQueue.enqueue(song("gone"))
        assertTrue("gone" in DesktopDownloadQueue.active.value)
        DesktopDownloadQueue.cancel("gone")
        assertFalse("gone" in DesktopDownloadQueue.active.value)
    }

    @Test
    fun `cancel all empties the queue`() {
        listOf("a", "b", "c").forEach { DesktopDownloadQueue.enqueue(song(it)) }
        DesktopDownloadQueue.cancelAll()
        assertTrue(DesktopDownloadQueue.active.value.isEmpty())
    }

    @Test
    fun `a blank id is not something that can be downloaded`() {
        DesktopDownloadQueue.enqueue(song(""))
        assertFalse("" in DesktopDownloadQueue.active.value)
    }

    @Test
    fun `the summary line says what the queue is doing`() {
        assertEquals("Nothing downloading", summary(total = 0, failed = 0, busy = false))
        assertEquals("1 track", summary(total = 1, failed = 0, busy = true))
        assertEquals("4 tracks", summary(total = 4, failed = 0, busy = true))
        assertEquals("1 download failed", summary(total = 1, failed = 1, busy = false))
        assertEquals("3 downloads failed", summary(total = 3, failed = 3, busy = false))
        // Still going, so the count is what matters rather than the failures behind it.
        assertEquals("5 tracks", summary(total = 5, failed = 1, busy = true))
    }

    @Test
    fun `four transfers run at once, matching Android`() {
        assertEquals(4, DesktopDownloadQueue.WORKERS)
    }
}
