package com.music.bitchord.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * Runs the Listen Together party server that ships inside this build, so a party can be hosted
 * without a separate download or a terminal. Linux only for now — other platforms keep using a
 * manually configured server, and the "Use built-in" button degrades to offline there.
 */
internal object DesktopPartyServer {
    private var process: Process? = null

    fun isAvailable(): Boolean = DesktopPlatform.isLinux

    @Synchronized
    fun start() {
        if (!isAvailable()) return
        if (process?.isAlive == true) return
        runCatching {
            val dir = DesktopMediaCache.directory.resolve("party-server")
            Files.createDirectories(dir)
            val bin = dir.resolve("listen-together")
            val bundled = DesktopPartyServer::class.java.getResourceAsStream("/backend/listen-together")
                ?.use { it.readBytes() }
                ?: return
            installExecutable(bundled, bin)
            val pb = ProcessBuilder(bin.toAbsolutePath().toString())
            // Only this machine unless the user opts into LAN hosting.
            pb.environment().putIfAbsent("JAM_BIND_ADDR", "127.0.0.1")
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD)
            pb.redirectError(ProcessBuilder.Redirect.DISCARD)
            process = pb.start()
            Runtime.getRuntime().addShutdownHook(Thread { stop() })
        }.onFailure { DesktopTrackLog.log("party server: failed to start: ${it.message}") }
    }

    /** Replaces [target] only when its content differs, so an app update ships its own server. */
    internal fun installExecutable(content: ByteArray, target: Path) {
        if (Files.isRegularFile(target) && Files.readAllBytes(target).contentEquals(content)) {
            target.toFile().setExecutable(true)
            return
        }
        // Renamed into place: a server still running from the old file cannot block the write.
        val staged = Files.createTempFile(target.parent, "listen-together", ".tmp")
        try {
            Files.write(staged, content)
            check(staged.toFile().setExecutable(true)) { "cannot mark the party server executable" }
            Files.move(staged, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(staged)
        }
    }

    @Synchronized
    fun stop() {
        runCatching { process?.destroy() }
        process = null
    }
}
