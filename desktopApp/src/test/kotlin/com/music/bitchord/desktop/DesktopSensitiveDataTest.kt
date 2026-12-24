package com.music.bitchord.desktop

import com.music.bitchord.data.innertube.redactUrls
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopSensitiveDataTest {
    @Test
    fun `URLs are logged without query or signed path segments`() {
        assertEquals(
            "probe REFUSED for https://rr1.googlevideo.com/videoplayback: HTTP 403",
            redactUrls("probe REFUSED for https://rr1.googlevideo.com/videoplayback?ip=1.2.3.4&sig=abc&pot=def: HTTP 403"),
        )
        assertEquals(
            "https://manifest.googlevideo.com/api/manifest/dash",
            redactUrls("https://manifest.googlevideo.com/api/manifest/dash/expire/1/ip/1.2.3.4/sig/abc"),
        )
        assertEquals("(https://example.com/a)", redactUrls("(https://user:pass@example.com/a#token)"))
    }

    @Test
    fun `the cookie copy is private and removed with its sidecars`() {
        val source = Files.createTempFile("source", ".sqlite")
        try {
            val directory = DesktopBrowserCookies.withPrivateCopy(source) { copy ->
                if (posix) {
                    assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copy.parent)))
                }
                Files.createFile(copy.resolveSibling("cookies.sqlite-wal"))
                copy.parent
            }
            assertFalse(Files.exists(directory))
        } finally {
            Files.deleteIfExists(source)
        }
    }

    @Test
    fun `the log is owner-only whether new or existing`() {
        if (!posix) return
        val directory = Files.createTempDirectory("log")
        try {
            val existing = Files.createFile(directory.resolve("old.log"))
            Files.setPosixFilePermissions(existing, PosixFilePermissions.fromString("rw-rw-r--"))
            listOf(existing, directory.resolve("new.log")).forEach { log ->
                DesktopTrackLog.restrictToOwner(log)
                assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(log)))
            }
        } finally {
            directory.toFile().deleteRecursively()
        }
    }

    private class Fixture {
        val plain = mutableMapOf("token" to "")
        val markers = mutableMapOf<String, Boolean>()
        var keyring: ByteArray? = null
        var writable = true
        var removable = true
        var reachable = true

        val secret = DesktopSecretPreference(
            key = "token",
            readPlain = { plain[it].orEmpty() },
            writePlain = { key, value -> plain[key] = value },
            isInKeyring = { markers[it] == true },
            setInKeyring = { key, value -> markers[key] = value },
            lookup = { keyring },
            store = { _, _, value -> if (writable) keyring = value; reachable },
            remove = { if (removable) keyring = null; removable },
        )
    }

    @Test
    fun `plaintext is dropped only after the keyring reads it back`() {
        val fixture = Fixture()
        fixture.plain["token"] = "old"
        fixture.writable = false
        assertEquals("old", fixture.secret.load())
        assertEquals("old", fixture.plain["token"])

        fixture.writable = true
        assertEquals("old", fixture.secret.load())
        assertEquals("", fixture.plain["token"])
        assertEquals("old", fixture.secret.load())
    }

    @Test
    fun `without a keyring the credential stays in preferences`() {
        val fixture = Fixture()
        fixture.writable = false
        fixture.reachable = false
        fixture.secret.save("token-value")
        assertEquals("token-value", fixture.plain["token"])
        assertFalse(fixture.markers.getValue("token_in_keyring"))
    }

    @Test
    fun `a newer plaintext value beats an older keyring one`() {
        val fixture = Fixture()
        fixture.secret.save("old")
        fixture.writable = false
        fixture.secret.save("new")
        assertEquals("new", fixture.secret.load())
    }

    @Test
    fun `signing out stays signed out when the keyring cannot delete`() {
        val fixture = Fixture()
        fixture.secret.save("token-value")
        fixture.removable = false
        fixture.secret.save("")
        assertTrue(fixture.keyring != null)
        assertEquals("", fixture.secret.load())
    }

    private val posix = "posix" in java.nio.file.FileSystems.getDefault().supportedFileAttributeViews()
}
