package com.music.bitchord.desktop

import java.nio.file.Files
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalPathApi::class)
class DesktopPartyServerTest {
    @Test
    fun `the bundled server replaces a missing or different copy only`() {
        val directory = Files.createTempDirectory("party-server")
        try {
            val target = directory.resolve("listen-together")

            DesktopPartyServer.installExecutable(byteArrayOf(1), target)
            assertContentEquals(byteArrayOf(1), Files.readAllBytes(target))
            assertTrue(target.toFile().canExecute())

            val installedAt = Files.getLastModifiedTime(target)
            DesktopPartyServer.installExecutable(byteArrayOf(1), target)
            assertEquals(installedAt, Files.getLastModifiedTime(target))

            DesktopPartyServer.installExecutable(byteArrayOf(2), target)
            assertContentEquals(byteArrayOf(2), Files.readAllBytes(target))
            assertEquals(1L, Files.list(directory).use { it.count() })
        } finally {
            directory.deleteRecursively()
        }
    }
}
