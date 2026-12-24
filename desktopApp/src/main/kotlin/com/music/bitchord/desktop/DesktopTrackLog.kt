package com.music.bitchord.desktop

import com.music.bitchord.data.innertube.redactUrls
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The few lines a resolve has to say about itself. */
internal object DesktopTrackLog {

    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss")

    /** `$XDG_STATE_HOME/bitchord/desktop.log`, or the usual default under $HOME. */
    private val file: Path? by lazy {
        runCatching {
            val state = System.getenv("XDG_STATE_HOME")?.takeIf { it.isNotBlank() }
                ?: "${System.getProperty("user.home")}/.local/state"
            val directory = Path.of(state, "bitchord")
            Files.createDirectories(directory)
            directory.resolve("desktop.log").also { log -> runCatching { restrictToOwner(log) } }
        }.getOrNull()
    }

    /** Creates [log] as 0600, or tightens one an earlier build left readable. */
    internal fun restrictToOwner(log: Path) {
        if ("posix" !in log.fileSystem.supportedFileAttributeViews()) return
        val ownerOnly = PosixFilePermissions.fromString("rw-------")
        if (Files.notExists(log)) Files.createFile(log, PosixFilePermissions.asFileAttribute(ownerOnly))
        Files.setPosixFilePermissions(log, ownerOnly)
    }

    fun log(line: String) {
        val stamped = "${LocalTime.now().format(clock)}  ${redactUrls(line)}"
        println("BitMusic: $stamped")
        val target = file ?: return
        runCatching {
            Files.writeString(
                target,
                stamped + System.lineSeparator(),
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
            )
        }
    }
}
