package com.music.bitchord.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/** The files a download leaves behind: resuming, naming and never exposing a half-written one. */
class DesktopDownloadFileTest {

    private val scratch = Files.createTempDirectory("bitchord-fetch")
    private val content = ByteArray(1000) { it.toByte() }
    private var honoursRange = true

    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/a") { exchange ->
            val from = exchange.requestHeaders.getFirst("Range")
                ?.removePrefix("bytes=")?.removeSuffix("-")?.toInt()
                ?.takeIf { honoursRange }
            when {
                from == null -> {
                    exchange.sendResponseHeaders(200, content.size.toLong())
                    exchange.responseBody.write(content)
                }
                from >= content.size -> {
                    exchange.responseHeaders.add("Content-Range", "bytes */${content.size}")
                    exchange.sendResponseHeaders(416, -1)
                }
                else -> {
                    exchange.responseHeaders.add("Content-Range", "bytes $from-${content.size - 1}/${content.size}")
                    exchange.sendResponseHeaders(206, (content.size - from).toLong())
                    exchange.responseBody.write(content, from, content.size - from)
                }
            }
            exchange.close()
        }
        createContext("/missing") { exchange ->
            exchange.sendResponseHeaders(404, -1)
            exchange.close()
        }
        start()
    }

    private val base = "http://127.0.0.1:${server.address.port}"

    @AfterTest
    fun cleanUp() {
        server.stop(0)
        scratch.toFile().deleteRecursively()
    }

    private fun resume(partial: ByteArray): ByteArray = runBlocking {
        val part = scratch.resolve("x.part")
        Files.write(part, partial)
        DesktopDownloadManager.fetchToPart("$base/a", emptyMap(), part) { _, _ -> }
        Files.readAllBytes(part)
    }

    @Test
    fun `a partial file is continued`() = assertContentEquals(content, resume(content.copyOf(400)))

    @Test
    fun `a complete partial file is accepted on 416`() = assertContentEquals(content, resume(content))

    @Test
    fun `an oversized partial file is fetched again on 416`() = assertContentEquals(content, resume(ByteArray(1500)))

    @Test
    fun `a server ignoring the range replaces the partial file`() {
        honoursRange = false
        assertContentEquals(content, resume(ByteArray(400)))
    }

    @Test
    fun `partial files differ by recording and format`() {
        fun name(id: String, kbps: Int) = DesktopDownloadManager.partName(
            id, "HIGH", "m4a", DesktopStream("$base/a", DesktopStreamFormat(codec = "aac", kbps = kbps)),
        )
        assertEquals(name("a", 128), name("a", 128))
        assertNotEquals(name("a", 128), name("b", 128))
        assertNotEquals(name("a", 128), name("a", 256))
    }

    @Test
    fun `another version of a track does not take over the first one's file`() {
        fun commit(id: String, byte: Byte) = DesktopDownloadManager.commit(
            Files.write(scratch.resolve("$id.part"), byteArrayOf(byte)), scratch, "Artist - Title", "m4a", id,
        )
        val first = commit("one", 1)
        val second = commit("two", 2)

        assertEquals("Artist - Title.m4a", first.fileName.toString())
        assertEquals("Artist - Title [two].m4a", second.fileName.toString())
        assertContentEquals(byteArrayOf(1), Files.readAllBytes(first))
        assertContentEquals(byteArrayOf(2), Files.readAllBytes(second))
    }

    @Test
    fun `a failed clip leaves nothing behind`() {
        val target = scratch.resolve("clip.mp4")
        assertFails { DesktopCanvasCache.download("$base/missing", target) }
        assertFalse(Files.exists(target))
        assertEquals(0, scratch.toFile().list()!!.size)

        DesktopCanvasCache.download("$base/a", target)
        assertContentEquals(content, Files.readAllBytes(target))
        assertEquals(1, scratch.toFile().list()!!.size)
    }
}
