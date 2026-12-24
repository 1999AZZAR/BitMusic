package com.music.bitchord.desktop

import java.util.prefs.Preferences
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

class DesktopPreferenceChunksConcurrencyTest {

    @Test
    fun concurrentWritersNeverMixChunks() {
        val node = Preferences.userRoot().node("bitchord-test-concurrent-${System.nanoTime()}")
        try {
            val values = listOf("a", "b").map { it.repeat(Preferences.MAX_VALUE_LENGTH * 2) }
            val writers = values.map { value ->
                thread { repeat(10) { DesktopPreferenceChunks.write(node, "k", value) } }
            }
            repeat(50) {
                val read = DesktopPreferenceChunks.read(node, "k")
                assertTrue(read == null || read in values)
            }
            writers.forEach(Thread::join)
            assertTrue(DesktopPreferenceChunks.read(node, "k") in values)
        } finally {
            node.removeNode()
        }
    }
}
