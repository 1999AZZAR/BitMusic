package com.music.bitchord.desktop

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.net.URI
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** Downloads resolved audio into the user's own BitChord folder. */
object DesktopDownloadManager {
    /** One writer per partial file: a cancelled transfer can outlive the request that replaces it. */
    private val partLocks = ConcurrentHashMap<Path, Mutex>()

    /** Keeps an interrupted transfer in place and resumes it when the user tries again. */
    suspend fun download(
        song: Song,
        quality: String = DesktopPersistence().string("download_quality", "LOSSLESS"),
        onProgress: (downloaded: Long, total: Long?) -> Unit = { _, _ -> },
    ): Result<Song> {
        return try {
            require(song.localPath == null) { "This track is already local" }
            val stream = DesktopMusicSources.resolve(song, quality, forDownload = true).getOrThrow()
            val directory = Path.of(System.getProperty("user.home"), "Music", "BitMusic")
            Files.createDirectories(directory)
            val safeName = buildString {
                append(song.artist)
                append(" - ")
                append(song.title)
            }.replace(ILLEGAL_FILENAME, "_").trim().take(180).ifBlank { song.videoId }
            // A manifest is an index of the audio, not the audio: fetched as a file it saved a few
            // KB of XML as `.flac`. Its segments are fMP4, so it can only become FLAC or M4A.
            val manifest = DesktopManifestDownload.isManifest(stream)
            val extension = stream.format.fileExtension().let { if (manifest && it != "flac") "m4a" else it }
            val temporary = directory.resolve(partName(song.videoId, quality, extension, stream))

            val target = partLocks.getOrPut(temporary) { Mutex() }.withLock {
                // The plain name may belong to another version of this track, so only the
                // id-tagged one is known to be this recording.
                val tagged = taggedTarget(directory, safeName, extension, song.videoId)
                if (hasContent(tagged)) return@withLock tagged
                if (manifest) {
                    // Segments are fetched and joined whole, so there is no partial file to resume.
                    Files.newOutputStream(temporary).buffered().use { output ->
                        DesktopManifestDownload.save(
                            stream,
                            extension,
                            output,
                            tempDir = java.io.File(System.getProperty("java.io.tmpdir")),
                            userAgent = DOWNLOAD_USER_AGENT,
                        ) { done, total -> onProgress(done, total) }
                    }
                } else {
                    fetchToPart(stream.url, stream.headers, temporary, onProgress)
                }
                check(Files.size(temporary) > 0L) { "Download failed: nothing was sent" }
                commit(temporary, directory, safeName, extension, song.videoId)
            }
            Result.success(song.copy(localUri = target.toUri().toString(), localPath = target.toString()))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Result.failure(failure)
        }
    }

    /**
     * The partial file's name, distinct for every recording and format so a resume never splices two.
     * The URL is left out: signed ones change on each resolve.
     */
    internal fun partName(videoId: String, quality: String, extension: String, stream: DesktopStream): String {
        val format = stream.format
        val identity = listOf(
            videoId, stream.sourceId, quality, extension, format.codec, format.kbps,
            format.sampleRateHz, format.bitDepth, format.channels, stream.isDolbyAtmos,
        ).joinToString("|")
        return ".${digest(identity)}.part"
    }

    /** Appends to [part] from where it stops, or starts it over when the server cannot continue it. */
    internal suspend fun fetchToPart(
        url: String,
        headers: Map<String, String>,
        part: Path,
        onProgress: (downloaded: Long, total: Long?) -> Unit,
    ) {
        val existing = if (Files.isRegularFile(part)) Files.size(part) else 0L
        val request = DesktopDownloadHttp.request(
            url,
            DOWNLOAD_USER_AGENT,
            headers,
            rangeFrom = existing.takeIf { it > 0L },
        )
        val restart = DesktopDownloadHttp.client.newCall(request).execute().use { response ->
            val contentRange = response.header("Content-Range")
            val rangeTotal = contentRange?.substringAfterLast('/')?.toLongOrNull()
            if (existing > 0L && response.code == HTTP_RANGE_NOT_SATISFIABLE) {
                // Nothing left past a complete file; any other length means it is not this file.
                if (rangeTotal != existing) return@use true
                onProgress(existing, existing)
                return@use false
            }
            check(response.isSuccessful) { "Download failed (HTTP ${response.code})" }
            val append = existing > 0L && response.code == HTTP_PARTIAL
            if (append && contentRange?.substringAfter(' ')?.substringBefore('-')?.toLongOrNull() != existing) {
                return@use true
            }
            val body = response.body
            val offset = if (append) existing else 0L
            val total = rangeTotal?.takeIf { it > 0L }
                ?: body.contentLength().takeIf { it > 0L }?.let { it + offset }
            Files.newOutputStream(
                part,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                if (append) StandardOpenOption.APPEND else StandardOpenOption.TRUNCATE_EXISTING,
            ).use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var downloaded = offset
                    onProgress(downloaded, total)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(downloaded, total)
                    }
                }
            }
            false
        }
        if (restart) {
            Files.delete(part)
            fetchToPart(url, headers, part, onProgress)
        }
    }

    /**
     * Moves a finished [part] to "name.ext", or to "name [id].ext" when that is taken. Synchronized,
     * so two versions finishing together cannot both claim the plain name.
     */
    @Synchronized
    internal fun commit(part: Path, directory: Path, name: String, extension: String, videoId: String): Path {
        val plain = directory.resolve("$name.$extension")
        val target = if (hasContent(plain)) taggedTarget(directory, name, extension, videoId) else plain
        try {
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (unsupported: AtomicMoveNotSupportedException) {
            Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
        }
        return target
    }

    private fun taggedTarget(directory: Path, name: String, extension: String, videoId: String): Path {
        val safeId = videoId.replace(ILLEGAL_FILENAME, "_")
        val tag = if (safeId.length <= MAX_TAG_LENGTH) safeId else digest(videoId)
        return directory.resolve("$name [$tag].$extension")
    }

    private fun hasContent(path: Path): Boolean = Files.isRegularFile(path) && Files.size(path) > 0L

    private fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
        .take(32)

    /**
     * The file saved for [song], or null when the record has outlived it.
     *
     * A download record is a claim about a folder this app does not own: the listener is expected
     * to manage it with a file manager, so an entry can name a file that has since been moved or
     * deleted. Android checks before it answers for the same reason — without it the player is
     * handed a path that is simply not there and the track refuses to play, saying only "could not
     * open stream".
     */
    fun savedFile(song: Song): Path? {
        val path = song.localPath?.let { runCatching { Path.of(it) }.getOrNull() }
            ?: song.localUri?.takeIf { it.startsWith("file:") }
                ?.let { runCatching { Path.of(URI(it)) }.getOrNull() }
            ?: return null
        return path.takeIf { Files.isRegularFile(it) && runCatching { Files.size(it) > 0 }.getOrDefault(false) }
    }

    /** Whether [song] is really on this computer, rather than merely recorded as being. */
    fun isSaved(song: Song): Boolean = savedFile(song) != null

    /**
     * The records that still name a file, with the rest dropped.
     *
     * A claim that has just been shown to be false is not worth keeping to be shown false again on
     * the next play.
     */
    fun verified(downloads: List<Song>): List<Song> = downloads.filter(::isSaved)

    /** Deletes the file saved for [song]. Returns whether there was one to delete. */
    fun delete(song: Song): Boolean {
        val file = savedFile(song) ?: return false
        return runCatching { Files.deleteIfExists(file) }
            .onFailure { DesktopTrackLog.log("could not delete the download of '${song.title}': ${it.message}") }
            .getOrDefault(false)
    }

    private fun DesktopStreamFormat.fileExtension(): String {
        val codec = codec.orEmpty().substringAfterLast('/').substringBefore(';').lowercase()
        return when (codec) {
            "flac" -> "flac"
            "wav", "wave" -> "wav"
            "alac" -> "m4a"
            "aac" -> "m4a"
            "mp3" -> "mp3"
            "ogg", "opus" -> "ogg"
            "webm" -> "webm"
            else -> "m4a"
        }
    }

    private const val HTTP_PARTIAL = 206
    private const val HTTP_RANGE_NOT_SATISFIABLE = 416
    private const val MAX_TAG_LENGTH = 32
    private const val DOWNLOAD_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"
    private val ILLEGAL_FILENAME = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]")
}
