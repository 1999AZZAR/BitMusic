package com.music.bitchord.desktop

import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Disk cache for whole audio streams, so a track that was played once can be replayed offline and
 * does not have to be fetched again.
 *
 * YouTube streams are excluded: their URLs are signed and expire, so caching them would only ever
 * store dead links. Everything else — SoundCloud, JioSaavn, add-ons, remote/SMB/WebDAV files and
 * locally imported tracks that are already on disk — is eligible, and the cache is keyed by the
 * stream URL so the same track is never downloaded twice.
 *
 * It reuses [DesktopMediaCache]'s LRU eviction shape but keeps its own directory and budget, so
 * audio (megabytes per track) and motion clips (a few megabytes per loop) do not evict each other.
 */
internal object DesktopAudioCache {

    /** Where the files live, created on first use. */
    val directory: Path by lazy {
        val state = System.getenv("XDG_CACHE_HOME")?.takeIf(String::isNotBlank)
            ?: "${System.getProperty("user.home")}/.cache"
        Path.of(state, "bitchord", "audio").also { runCatching { Files.createDirectories(it) } }
    }

    private val known = java.util.concurrent.ConcurrentHashMap<String, Path>()

    /** One writer at a time, so the size budget cannot be oversubscribed by parallel tracks. */
    private val downloadLock = ReentrantLock()

    /** True when [url] points at a stream worth keeping (http(s), non-YouTube). */
    fun isCacheable(url: String): Boolean {
        val lower = url.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false
        if (lower.contains("googlevideo.com") || lower.contains("youtube.com")) return false
        return true
    }

    /** Extension to store [url] under, taken from its path or, failing that, a neutral one. */
    fun extensionFor(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('.', "").lowercase()
        return if (ext.length in 2..5 && ext.all { it.isLetterOrDigit() }) ext else "audio"
    }

    /** The cached file for [url], or null when nothing has been kept for it. */
    fun existing(url: String, extension: String = extensionFor(url)): Path? {
        val target = pathFor(url, extension)
        return target.takeIf { Files.isReadable(it) && runCatching { Files.size(it) > 0 }.getOrDefault(false) }
    }

    /** Where [url] would be written, whether or not it has been. */
    fun pathFor(url: String, extension: String = extensionFor(url)): Path =
        known.getOrPut("$url|$extension") { directory.resolve("${digest(url)}.$extension") }

    /** Drops [url]'s cached copy, if any, so the next lookup downloads it again. */
    fun discard(url: String, extension: String = extensionFor(url)): Boolean {
        val key = "$url|$extension"
        val target = pathFor(url, extension)
        known.remove(key)
        return runCatching { Files.deleteIfExists(target) }.getOrDefault(false)
    }

    /**
     * Returns the cached file for [url], downloading it first when it is missing. Returns null on
     * any failure, so callers can fall back to the network stream without special-casing errors.
     *
     * The download goes to a temporary file beside the target and is moved into place only after
     * the whole response has arrived. A process kill therefore leaves a `.part` file that [trim]
     * and the next cache attempt discard, never a short file that [existing] would later prefer.
     * While writing, the copy is capped by the space left under [limitBytes]; an oversized or
     * endless response is abandoned instead of filling the filesystem.
     */
    fun fileFor(
        url: String,
        headers: Map<String, String> = emptyMap(),
        extension: String = extensionFor(url),
    ): Path? {
        existing(url, extension)?.let { return it }
        if (!isCacheable(url)) return null
        return runCatching {
            downloadLock.withLock {
                // A previous wait may have completed the same download.
                existing(url, extension)?.let { return@withLock it }
                cleanupPartials()

                val limit = limitBytes()
                if (limit <= 0L) return@withLock null

                val connection = (URI.create(url).toURL().openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 60_000
                    instanceFollowRedirects = true
                    headers.forEach { (name, value) -> setRequestProperty(name, value) }
                    setRequestProperty("User-Agent", headers["User-Agent"] ?: "BitMusic/1.0")
                }
                try {
                    if (connection.responseCode !in 200..299) return@withLock null
                    val declared = connection.contentLengthLong
                    if (declared > limit) return@withLock null
                    makeRoom(if (declared > 0L) declared else UNKNOWN_SIZE_RESERVE)
                    val allowed = (limit - sizeBytes()).coerceAtLeast(0L)
                    if (allowed <= 0L || (declared > 0L && declared > allowed)) return@withLock null

                    val target = pathFor(url, extension)
                    val temporary = Files.createTempFile(directory, PART_PREFIX, PART_SUFFIX)
                    try {
                        connection.inputStream.use { input ->
                            Files.newOutputStream(
                                temporary,
                                StandardOpenOption.WRITE,
                                StandardOpenOption.TRUNCATE_EXISTING,
                            ).use { output ->
                                val buffer = ByteArray(DEFAULT_COPY_BUFFER)
                                var copied = 0L
                                while (true) {
                                    val read = input.read(buffer)
                                    if (read < 0) break
                                    if (read == 0) continue
                                    copied += read
                                    check(copied <= allowed) { "the stream exceeded the audio cache budget" }
                                    output.write(buffer, 0, read)
                                }
                            }
                        }
                        check(Files.size(temporary) > 0L) { "audio came back empty" }
                        check(declared <= 0L || Files.size(temporary) == declared) {
                            "the stream ended before its stated length"
                        }
                        moveInto(temporary, target)
                        trim()
                        target
                    } finally {
                        Files.deleteIfExists(temporary)
                    }
                } finally {
                    connection.disconnect()
                }
            }
        }
            .onFailure { DesktopTrackLog.log("audio cache: could not cache a stream: ${it.message}") }
            .getOrNull()
    }

    /** What the cache is currently holding, in bytes. */
    fun sizeBytes(): Long = files().sumOf { runCatching { Files.size(it) }.getOrDefault(0L) }

    /** Everything in it, thrown away. Returns how many bytes were freed. */
    fun clear(): Long = downloadLock.withLock {
        val freed = sizeBytes()
        files().forEach { runCatching { Files.deleteIfExists(it) } }
        cleanupPartials()
        known.clear()
        freed
    }

    fun trim() = downloadLock.withLock {
        cleanupPartials()
        val limit = limitBytes()
        var total = sizeBytes()
        if (total > limit) {
            files()
                .sortedBy(::lastAccess)
                .forEach { path ->
                    if (total <= limit) return@forEach
                    val size = runCatching { Files.size(path) }.getOrDefault(0L)
                    if (runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) total -= size
                }
        }
    }

    /** Evicts the least recently used files until [required] more bytes fit under the limit. */
    private fun makeRoom(required: Long) {
        val limit = limitBytes()
        if (limit <= 0L) return
        val need = required.coerceIn(1L, limit)
        var total = sizeBytes()
        if (total + need <= limit) return
        files()
            .sortedBy(::lastAccess)
            .forEach { path ->
                if (total + need <= limit) return@forEach
                val size = runCatching { Files.size(path) }.getOrDefault(0L)
                if (runCatching { Files.deleteIfExists(path) }.getOrDefault(false)) total -= size
            }
    }

    fun limitBytes(): Long =
        DesktopPersistence().int(KEY_CACHE_LIMIT_MB, DEFAULT_LIMIT_MB).toLong() * 1024 * 1024

    fun setLimitMb(megabytes: Int) {
        DesktopPersistence().saveInt(KEY_CACHE_LIMIT_MB, megabytes.coerceIn(MIN_LIMIT_MB, MAX_LIMIT_MB))
        trim()
    }

    fun limitMb(): Int = DesktopPersistence().int(KEY_CACHE_LIMIT_MB, DEFAULT_LIMIT_MB)

    private fun files(): List<Path> = runCatching {
        Files.list(directory).use { stream ->
            stream.filter { Files.isRegularFile(it) && !it.fileName.toString().startsWith(PART_PREFIX) }.toList()
        }
    }.getOrDefault(emptyList())

    /** Drops half-finished downloads left by a killed process; only one writer runs at a time. */
    private fun cleanupPartials() {
        runCatching {
            Files.list(directory).use { stream ->
                stream.filter { it.fileName.toString().startsWith(PART_PREFIX) }
                    .forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    /** Atomic where the filesystem allows it, replacing where it does not. */
    private fun moveInto(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun lastAccess(path: Path): Long = runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java).lastAccessTime().toMillis()
    }.getOrDefault(0L)

    private fun digest(url: String): String = MessageDigest.getInstance("SHA-256")
        .digest(url.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(32)

    private const val PART_PREFIX = ".bitchord-download-"
    private const val PART_SUFFIX = ".part"
    private const val DEFAULT_COPY_BUFFER = 64 * 1024

    /** Leave room for an average track when the server will not state a size. */
    private const val UNKNOWN_SIZE_RESERVE = 64L * 1024 * 1024

    internal const val KEY_CACHE_LIMIT_MB = "audio_cache_limit_mb"

    /** Larger than the clip cache: a single track is already tens of megabytes. */
    internal const val DEFAULT_LIMIT_MB = 2048
    internal const val MIN_LIMIT_MB = 512
    internal const val MAX_LIMIT_MB = 20 * 1024

    internal const val WARNING_MB = 4096
}