package com.theadidev.xync.photos

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.files.OutgoingSource
import com.theadidev.xync.protocol.MediaAlbum
import com.theadidev.xync.protocol.MediaAlbums
import com.theadidev.xync.protocol.MediaAlbumsGet
import com.theadidev.xync.protocol.MediaChanged
import com.theadidev.xync.protocol.MediaGet
import com.theadidev.xync.protocol.MediaItem
import com.theadidev.xync.protocol.MediaList
import com.theadidev.xync.protocol.MediaPull
import com.theadidev.xync.protocol.MediaPulling
import com.theadidev.xync.protocol.MediaThumb
import com.theadidev.xync.protocol.MediaThumbs
import com.theadidev.xync.protocol.MediaThumbsGet
import com.theadidev.xync.protocol.Msg
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * One photo or video, with the name of the album (folder) it is in. [albumHint] tells same-named
 * albums apart (the SD card's name for a folder on the SD card); null on internal storage.
 */
data class MediaRecord(val item: MediaItem, val albumName: String, val albumHint: String? = null)

/** The phone's photo library (Android implementation: AndroidMedia). */
interface MediaSource {
    enum class Access { NONE, LIMITED, FULL }
    sealed interface Thumb {
        data class Jpeg(val bytes: ByteArray) : Thumb
        /** Gone, or no picture can be made. */
        data object Missing : Thumb
        /** Even the smallest version is larger than the budget. */
        data object TooBig : Thumb
    }

    fun access(): Access
    /** Every photo and video the app can see, in any order. */
    fun records(): List<MediaRecord>
    /** A JPEG of at most [maxBytes] (§6.12 sizes: grid = shorter side ≤ 256 px, large = longest side ≤ 1600 px). */
    fun thumbnail(item: MediaItem, large: Boolean, maxBytes: Int): Thumb
    /** The original file, or null if it can't be opened. */
    fun open(item: MediaItem): OutgoingSource?
}

/**
 * Photos & videos (PROTOCOL.md §6.12). Pure JVM: answers media.get / media.albums.get from a sorted
 * list kept between requests (dropped on [libraryChanged]), media.thumbs.get with a payload of JPEGs,
 * media.pull through the transfer engine ([offer] = FileTransfers.send with pullId/relPath), and sends
 * media.changed at most every 2 s.
 */
class PhotosSync(
    private val send: (Msg) -> Boolean,
    private val sendPayload: (Msg, ByteArray) -> Boolean,
    private val worker: Executor,
    private val thumbWorker: Executor,
    private val timer: ScheduledExecutorService,
    @Volatile var source: MediaSource? = null,
    private val offer: (src: OutgoingSource, pullId: String, relPath: String) -> Unit,
) : Feature {
    private val lock = Any()
    private var sorted: List<MediaRecord>? = null
    private val views = HashMap<Pair<String?, String?>, List<MediaItem>>()
    private var changeScheduled = false
    @Volatile private var lastChangeSent = 0L

    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is MediaGet -> { worker.execute { send(runCatching { list(msg) }.getOrElse { MediaList(msg.id, emptyList(), false, 0, error = "failed") }) }; FeatureResult.Handled() }
        is MediaAlbumsGet -> { worker.execute { send(runCatching { albums(msg) }.getOrElse { MediaAlbums(msg.id, emptyList(), "failed") }) }; FeatureResult.Handled() }
        is MediaThumbsGet -> { thumbWorker.execute { runCatching { thumbs(msg) }.onFailure { sendPayload(MediaThumbs(msg.id, msg.size, emptyList(), payloadSize = 0), ByteArray(0)) } }; FeatureResult.Handled() }
        is MediaPull -> { worker.execute { runCatching { pull(msg) }.onFailure { send(MediaPulling(msg.id, 0, 0, "failed")) } }; FeatureResult.Handled() }
        else -> FeatureResult.NotMine
    }

    /** The photo library changed (ContentObserver): forget the list, tell the Mac (at most every 2 s). */
    fun libraryChanged() {
        synchronized(lock) {
            sorted = null; views.clear()
            if (changeScheduled) return
            changeScheduled = true
        }
        val wait = (lastChangeSent + CHANGE_INTERVAL_MS - System.currentTimeMillis()).coerceIn(300, CHANGE_INTERVAL_MS)
        timer.schedule({
            synchronized(lock) { changeScheduled = false; sorted = null; views.clear() }
            lastChangeSent = System.currentTimeMillis()
            send(MediaChanged())
        }, wait, TimeUnit.MILLISECONDS)
    }

    private fun all(src: MediaSource): List<MediaRecord> {
        synchronized(lock) { sorted?.let { return it } }
        val list = src.records().sortedWith(compareByDescending<MediaRecord> { it.item.taken }.thenByDescending { it.item.mediaId.drop(1).toLongOrNull() ?: 0 }.thenByDescending { it.item.mediaId })
        synchronized(lock) { sorted = list; views.clear() }
        return list
    }

    private fun view(src: MediaSource, albumId: String?, kind: String?): List<MediaItem> {
        val key = albumId to kind
        synchronized(lock) { views[key]?.let { return it } }
        val v = all(src).asSequence().map { it.item }
            .filter { albumId == null || it.albumId == albumId }
            .filter { kind == null || it.video == (kind == "video") }
            .toList()
        synchronized(lock) { if (sorted != null) views[key] = v }
        return v
    }

    private fun list(m: MediaGet): MediaList {
        val src = source ?: return MediaList(m.id, emptyList(), false, 0, error = "failed")
        val access = src.access()
        if (access == MediaSource.Access.NONE) return MediaList(m.id, emptyList(), false, 0, error = "permission_denied")
        val v = view(src, m.albumId, m.kind)
        val offset = (m.offset ?: 0).coerceAtLeast(0)
        val page = v.drop(offset).take(m.limit.coerceIn(1, 500))
        return MediaList(m.id, page, offset + page.size < v.size, v.size, limited = if (access == MediaSource.Access.LIMITED) true else null)
    }

    private fun albums(m: MediaAlbumsGet): MediaAlbums {
        val src = source ?: return MediaAlbums(m.id, emptyList(), "failed")
        if (src.access() == MediaSource.Access.NONE) return MediaAlbums(m.id, emptyList(), "permission_denied")
        val groups = LinkedHashMap<String, MutableList<MediaRecord>>()
        for (r in all(src)) groups.getOrPut(r.item.albumId) { ArrayList() } += r // newest first inside each album
        val nameCount = groups.values.groupingBy { it.first().albumName }.eachCount()
        val albums = groups.map { (id, rs) ->
            val r = rs.first()
            val name = if ((nameCount[r.albumName] ?: 0) > 1 && r.albumHint != null) "${r.albumName} · ${r.albumHint}" else r.albumName
            MediaAlbum(id, name, rs.size, r.item.mediaId)
        }.sortedWith(compareByDescending<MediaAlbum> { it.count }.thenBy { it.name.lowercase() })
        return MediaAlbums(m.id, albums)
    }

    private fun thumbs(m: MediaThumbsGet) {
        val large = m.size == "large"
        val ids = m.mediaIds.distinct().take(if (large) 2 else 24)
        val src = source
        if (src == null || src.access() == MediaSource.Access.NONE) {
            sendPayload(MediaThumbs(m.id, m.size, emptyList(), ids.ifEmpty { null }, payloadSize = 0), ByteArray(0)); return
        }
        val byId = all(src).associateBy({ it.item.mediaId }, { it.item })
        val out = ByteArrayOutputStream()
        val thumbs = ArrayList<MediaThumb>()
        val missing = ArrayList<String>()
        for (id in ids) {
            val item = byId[id]
            if (item == null) { missing += id; continue }
            val budget = PAYLOAD_BUDGET - out.size()
            if (budget <= 0) break // the rest doesn't fit: the Mac asks again
            when (val t = runCatching { src.thumbnail(item, large, budget) }.getOrDefault(MediaSource.Thumb.Missing)) {
                is MediaSource.Thumb.Jpeg -> if (t.bytes.size <= budget) { out.write(t.bytes); thumbs += MediaThumb(id, t.bytes.size) }
                MediaSource.Thumb.Missing -> missing += id
                MediaSource.Thumb.TooBig -> {}
            }
        }
        val bytes = out.toByteArray()
        sendPayload(MediaThumbs(m.id, m.size, thumbs, missing.ifEmpty { null }, payloadSize = bytes.size), bytes)
    }

    private fun pull(m: MediaPull) {
        val src = source ?: run { send(MediaPulling(m.id, 0, 0, "failed")); return }
        if (src.access() == MediaSource.Access.NONE) { send(MediaPulling(m.id, 0, 0, "permission_denied")); return }
        val byId = all(src).associateBy({ it.item.mediaId }, { it.item })
        val sources = m.mediaIds.distinct().take(500).mapNotNull { byId[it] }.mapNotNull { item -> runCatching { src.open(item) }.getOrNull()?.let { item to it } }
        if (sources.isEmpty()) { send(MediaPulling(m.id, 0, 0, "not_found")); return }
        send(MediaPulling(m.id, sources.size, sources.sumOf { it.second.size }))
        for ((item, s) in sources) offer(s, m.id, item.name)
    }

    companion object {
        /** §6.12: the thumbnails' payload stays under 960 KiB. */
        const val PAYLOAD_BUDGET = 960 * 1024
        const val CHANGE_INTERVAL_MS = 2000L
    }
}
