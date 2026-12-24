package com.music.bitchord.desktop

import com.music.bitchord.data.model.Song
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong

/** Where a track is between "not on this computer" and "on it". */
sealed interface DesktopDownloadState {

    /** Accepted, waiting for the one in front of it. */
    data object Queued : DesktopDownloadState

    /** [fraction] is 0f until the length is known, which is the first thing asked for. */
    data class Running(val fraction: Float) : DesktopDownloadState

    data class Failed(val reason: String) : DesktopDownloadState
}

/** One row of the downloads manager. */
data class DesktopDownloadItem(
    val song: Song,
    val state: DesktopDownloadState,
    /** The order it was asked for in, which is the order the queue reaches it in. */
    val sequence: Long,
)

/**
 * The download queue, and what came out of it.
 *
 * Android's `Downloads` split, kept: [active] is what is happening now and lives only in memory,
 * because a transfer interrupted by the process dying did not happen; what exists on disk is the
 * files themselves, which the library scan finds on its own.
 *
 * [WORKERS] run at once, each pulling from the same queue, so one slow track does not hold up the
 * rest and a release asked for as a whole arrives in the order it was asked for.
 */
object DesktopDownloadQueue {

    /** How many transfers run at once. Android's `DownloadService` uses the same number. */
    internal const val WORKERS = 4

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val sequence = AtomicLong(0)

    /** Asked for, not yet claimed by a worker. Insertion-ordered, which is queue order. */
    private val pending = LinkedHashMap<String, DesktopDownloadItem>()

    /**
     * Claimed by a worker; the job is attached once it exists. Matched on [Claim.sequence], not just
     * the id: a cancelled transfer can still be unwinding after the same track was asked for again.
     */
    private val running = LinkedHashMap<String, Claim>()

    private class Claim(val sequence: Long, var job: Job? = null)

    /** Replaced by tests, so the queue can be driven without the network. */
    internal var transfer: suspend (Song, (Long, Long?) -> Unit) -> Result<Song> = ::fetch

    private var workers = 0

    private val _active = MutableStateFlow<Map<String, DesktopDownloadItem>>(emptyMap())

    /** Everything queued, running or just failed, keyed by videoId. */
    val active: StateFlow<Map<String, DesktopDownloadItem>> = _active

    private val _finished = MutableSharedFlow<Song>(extraBufferCapacity = 64)

    /** Tracks that reached disk, for the library to record. */
    val finished: SharedFlow<Song> = _finished

    /**
     * Adds [song] to the queue, unless it is already in it.
     *
     * A second tap on a track already queued or running is a no-op rather than a second transfer:
     * the row it would produce is the same row.
     */
    fun enqueue(song: Song) {
        val id = song.videoId
        if (id.isBlank()) return
        synchronized(lock) {
            if (id in pending || id in running) return
            val item = DesktopDownloadItem(song, DesktopDownloadState.Queued, sequence.incrementAndGet())
            pending[id] = item
            _active.update { it + (id to item) }
        }
        ensureWorkers()
    }

    fun enqueueAll(songs: List<Song>) = songs.forEach(::enqueue)

    /**
     * Drops [videoId] from the queue, or stops it if it is one of the ones running.
     *
     * Dropping it from [running] is what makes this safe in the gap between a track being dequeued
     * and its job existing: a cancel landing in that window finds no job to stop, but [attach]
     * then finds the claim is gone and never starts it.
     */
    fun cancel(videoId: String) {
        val job = synchronized(lock) {
            pending.remove(videoId)
            // A download called off is not something anyone needs reminding to check on, so it
            // leaves the manager rather than sitting in it as a permanent "cancelled" row.
            _active.update { it - videoId }
            running.remove(videoId)?.job
        }
        job?.cancel()
    }

    fun cancelAll() = synchronized(lock) { _active.value.keys.toList().forEach(::cancel) }

    /** Drops the finished and failed rows, leaving whatever is still going. */
    fun clearFinished() {
        _active.update { current ->
            current.filterValues { it.state !is DesktopDownloadState.Failed }
        }
    }

    /** Puts a failed track back at the end of the queue. */
    fun retry(videoId: String) {
        synchronized(lock) {
            val song = _active.value[videoId]?.song ?: return
            if (videoId in pending || videoId in running) return
            _active.update { it - videoId }
            enqueue(song)
        }
    }

    private fun ensureWorkers() {
        val toStart = synchronized(lock) {
            // Not counted against [running]: a cancelled transfer leaves it before its worker is free.
            val starting = minOf(pending.size, WORKERS - workers).coerceAtLeast(0)
            workers += starting
            starting
        }
        repeat(toStart) { scope.launch { work() } }
    }

    private suspend fun work() {
        while (true) {
            val item = takeNext() ?: return
            // Its own job, so cancelling one download does not cancel the worker.
            val job = scope.launch(start = CoroutineStart.LAZY) {
                val result = runCatching {
                    transfer(item.song) { downloaded, total ->
                        val fraction = if (total != null && total > 0L) {
                            (downloaded.toDouble() / total).toFloat().coerceIn(0f, 1f)
                        } else {
                            0f
                        }
                        publish(item, DesktopDownloadState.Running(fraction))
                    }
                }.getOrElse { Result.failure(it) }
                settle(item, result)
            }
            attach(item, job)
            job.join()
        }
    }

    private suspend fun fetch(song: Song, onProgress: (Long, Long?) -> Unit): Result<Song> =
        DesktopDownloadManager.download(song, onProgress = onProgress)

    private fun claimed(item: DesktopDownloadItem): Boolean =
        running[item.song.videoId]?.sequence == item.sequence

    /** Updates the row only while this transfer still owns it, so a cancelled one cannot return. */
    private fun publish(item: DesktopDownloadItem, state: DesktopDownloadState) {
        synchronized(lock) {
            if (claimed(item)) _active.update { it + (item.song.videoId to item.copy(state = state)) }
        }
    }

    private fun settle(item: DesktopDownloadItem, result: Result<Song>) {
        // On disk is on disk, even if a cancel arrived too late to stop it.
        result.onSuccess { _finished.tryEmit(it) }
        val id = item.song.videoId
        synchronized(lock) {
            if (!claimed(item)) return
            running.remove(id)
            val cause = result.exceptionOrNull()
            if (cause == null) {
                _active.update { it - id }
                return
            }
            val reason = cause.message?.takeIf(String::isNotBlank) ?: "The download did not finish"
            _active.update { it + (id to item.copy(state = DesktopDownloadState.Failed(reason))) }
            DesktopTrackLog.log("download failed for '${item.song.title}' — $reason")
        }
    }

    /**
     * The next track to fetch, or null when the queue is empty, which retires the calling worker.
     *
     * Claims it as running under the same lock that removed it, so there is no instant where a
     * track is in neither the queue nor the running slot and a [cancel] for it would quietly do
     * nothing. The worker count drops under that lock too, so [ensureWorkers] never counts a worker
     * that has already decided to stop.
     */
    private fun takeNext(): DesktopDownloadItem? = synchronized(lock) {
        val entry = pending.entries.firstOrNull()
        if (entry == null) {
            workers--
            return@synchronized null
        }
        pending.remove(entry.key)
        running[entry.key] = Claim(entry.value.sequence)
        entry.value
    }

    /** Attaches and starts the job fetching [item], unless it has been cancelled meanwhile. */
    private fun attach(item: DesktopDownloadItem, job: Job) {
        synchronized(lock) {
            if (!claimed(item)) {
                job.cancel()
                return
            }
            running.getValue(item.song.videoId).job = job
            publish(item, DesktopDownloadState.Running(0f))
            job.start()
        }
    }
}
