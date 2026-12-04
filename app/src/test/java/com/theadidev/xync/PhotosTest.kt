package com.theadidev.xync

import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.files.OutgoingSource
import com.theadidev.xync.photos.MediaRecord
import com.theadidev.xync.photos.MediaSource
import com.theadidev.xync.photos.PhotosSync
import com.theadidev.xync.protocol.MediaAlbums
import com.theadidev.xync.protocol.MediaAlbumsGet
import com.theadidev.xync.protocol.MediaChanged
import com.theadidev.xync.protocol.MediaGet
import com.theadidev.xync.protocol.MediaItem
import com.theadidev.xync.protocol.MediaList
import com.theadidev.xync.protocol.MediaPull
import com.theadidev.xync.protocol.MediaPulling
import com.theadidev.xync.protocol.MediaThumbs
import com.theadidev.xync.protocol.MediaThumbsGet
import com.theadidev.xync.protocol.Msg
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PhotosTest {
    private fun item(id: String, taken: Long, album: String = "cam", video: Boolean = false) =
        MediaItem(id, "$id.jpg", if (video) "video/mp4" else "image/jpeg", video, 100L + id.drop(1).toLong(), taken, 4000, 3000, album)

    private class FakeSource(var records: List<MediaRecord>) : MediaSource {
        var access = MediaSource.Access.FULL
        var queries = 0
        val thumbs = HashMap<String, MediaSource.Thumb>()
        override fun access() = access
        override fun records(): List<MediaRecord> { queries++; return records }
        override fun thumbnail(item: MediaItem, large: Boolean, maxBytes: Int) = thumbs[item.mediaId] ?: MediaSource.Thumb.Missing
        override fun open(item: MediaItem): OutgoingSource = object : OutgoingSource {
            override val name = item.name
            override val size = item.size
            override val mime = item.mime
            override fun read(offset: Long, len: Int) = ByteArray(len)
            override fun sha256() = ""
            override fun close() {}
        }
    }

    private val src = FakeSource(listOf(
        MediaRecord(item("i1", 1000), "Camera"),
        MediaRecord(item("i5", 5000, "shots"), "Screenshots"),
        MediaRecord(item("v3", 3000, video = true), "Camera"),
        MediaRecord(item("i4", 3000), "Camera"), // same time as v3: higher id first
        MediaRecord(item("i2", 2000, "shots"), "Screenshots"),
    ))
    private val sent = mutableListOf<Msg>()
    private val payloads = mutableListOf<ByteArray>()
    private val offered = mutableListOf<Triple<OutgoingSource, String, String>>()
    private val timer = Executors.newSingleThreadScheduledExecutor()
    private val sync = PhotosSync(
        send = { synchronized(sent) { sent += it }; true },
        sendPayload = { m, p -> sent += m; payloads += p; true },
        worker = { it.run() }, thumbWorker = { it.run() }, timer = timer, source = src,
        offer = { s, p, r -> offered += Triple(s, p, r) },
    )

    @After fun tearDown() { timer.shutdownNow() }

    @Test
    fun pagesNewestFirstWithStableOffsets() {
        assertEquals(FeatureResult.Handled(), sync.onMessage(MediaGet(limit = 2), ByteArray(0)))
        val a = sent.removeAt(0) as MediaList
        assertEquals(listOf("i5", "i4"), a.items.map { it.mediaId })
        assertEquals(5, a.total)
        assertTrue(a.hasMore)
        assertNull(a.limited)
        sync.onMessage(MediaGet(limit = 2, offset = 2), ByteArray(0))
        sync.onMessage(MediaGet(limit = 2, offset = 4), ByteArray(0))
        assertEquals(listOf("v3", "i2"), (sent[0] as MediaList).items.map { it.mediaId })
        val last = sent[1] as MediaList
        assertEquals(listOf("i1"), last.items.map { it.mediaId })
        assertTrue(!last.hasMore)
        assertEquals("the sorted list is kept between pages", 1, src.queries)
    }

    @Test
    fun filtersByAlbumAndKind() {
        sync.onMessage(MediaGet(limit = 10, albumId = "shots"), ByteArray(0))
        sync.onMessage(MediaGet(limit = 10, kind = "video"), ByteArray(0))
        sync.onMessage(MediaGet(limit = 10, albumId = "cam", kind = "image"), ByteArray(0))
        assertEquals(listOf("i5", "i2"), (sent[0] as MediaList).items.map { it.mediaId })
        assertEquals(listOf("v3"), (sent[1] as MediaList).items.map { it.mediaId })
        assertEquals(listOf("i4", "i1"), (sent[2] as MediaList).items.map { it.mediaId })
        assertEquals(2, (sent[2] as MediaList).total)
    }

    @Test
    fun albumsLargestFirstWithNewestCover() {
        sync.onMessage(MediaAlbumsGet(), ByteArray(0))
        val a = sent.single() as MediaAlbums
        assertEquals(listOf("cam", "shots"), a.albums.map { it.albumId })
        assertEquals(listOf("Camera", "Screenshots"), a.albums.map { it.name })
        assertEquals(listOf(3, 2), a.albums.map { it.count })
        assertEquals(listOf("i4", "i5"), a.albums.map { it.coverId })
    }

    @Test
    fun sameNamedAlbumsGetTheirStorageName() {
        src.records = src.records + MediaRecord(item("i7", 7000, "sdcam"), "Camera", "SanDisk SD card") +
            MediaRecord(item("i8", 500, "sdshots"), "Downloads", "SanDisk SD card")
        sync.libraryChanged()
        sync.onMessage(MediaAlbumsGet(), ByteArray(0))
        val names = (sent.filterIsInstance<MediaAlbums>().single()).albums.map { it.name }
        assertEquals(listOf("Camera", "Screenshots", "Camera · SanDisk SD card", "Downloads"), names)
    }

    @Test
    fun permissionDeniedAndLimited() {
        src.access = MediaSource.Access.NONE
        sync.onMessage(MediaGet(limit = 10), ByteArray(0))
        sync.onMessage(MediaAlbumsGet(), ByteArray(0))
        sync.onMessage(MediaPull(listOf("i1")), ByteArray(0))
        assertEquals("permission_denied", (sent[0] as MediaList).error)
        assertEquals("permission_denied", (sent[1] as MediaAlbums).error)
        assertEquals("permission_denied", (sent[2] as MediaPulling).error)
        assertTrue(offered.isEmpty())
        src.access = MediaSource.Access.LIMITED
        sync.onMessage(MediaGet(limit = 10), ByteArray(0))
        assertEquals(true, (sent[3] as MediaList).limited)
    }

    @Test
    fun thumbsGoInOnePayloadInOrder() {
        src.thumbs["i5"] = MediaSource.Thumb.Jpeg(byteArrayOf(1, 2, 3))
        src.thumbs["i4"] = MediaSource.Thumb.Jpeg(byteArrayOf(9))
        src.thumbs["i2"] = MediaSource.Thumb.TooBig
        sync.onMessage(MediaThumbsGet(listOf("i5", "nope", "i4", "i1", "i2"), "grid"), ByteArray(0))
        val t = sent.single() as MediaThumbs
        assertEquals(listOf("i5", "i4"), t.thumbs.map { it.mediaId })
        assertEquals(listOf(3, 1), t.thumbs.map { it.length })
        assertEquals("unknown and picture-less ids are missing; too big is left out", listOf("nope", "i1"), t.missing)
        assertEquals(4, t.payloadSize)
        assertArrayEquals(byteArrayOf(1, 2, 3, 9), payloads.single())
    }

    @Test
    fun thumbsStayUnderBudgetAndLimits() {
        val big = ByteArray(PhotosSync.PAYLOAD_BUDGET / 2 + 10)
        for (id in listOf("i5", "i4", "v3")) src.thumbs[id] = MediaSource.Thumb.Jpeg(big)
        sync.onMessage(MediaThumbsGet(listOf("i5", "i4", "v3"), "large"), ByteArray(0)) // large: at most 2 ids
        val t = sent.single() as MediaThumbs
        assertEquals("the second doesn't fit in what's left", listOf("i5"), t.thumbs.map { it.mediaId })
        assertNull(t.missing)
        assertTrue(payloads.single().size <= PhotosSync.PAYLOAD_BUDGET)
    }

    @Test
    fun pullOffersOriginalsWithName() {
        sync.onMessage(MediaPull(listOf("i5", "gone", "v3", "i5")), ByteArray(0))
        val p = sent.single() as MediaPulling
        assertEquals(2, p.files)
        assertEquals(105L + 103L, p.bytes)
        assertEquals(listOf("i5.jpg", "v3.jpg"), offered.map { it.third })
        assertTrue(offered.all { it.second == p.refId })
        sent.clear()
        sync.onMessage(MediaPull(listOf("gone")), ByteArray(0))
        assertEquals("not_found", (sent.single() as MediaPulling).error)
    }

    @Test
    fun changeDropsCacheAndNotifiesOnce() {
        sync.onMessage(MediaGet(limit = 1), ByteArray(0))
        repeat(5) { sync.libraryChanged() }
        src.records = src.records + MediaRecord(item("i9", 9000), "Camera")
        Thread.sleep(600)
        val changed = synchronized(sent) { sent.filterIsInstance<MediaChanged>() }
        assertEquals(1, changed.size)
        sent.clear()
        sync.onMessage(MediaGet(limit = 1), ByteArray(0))
        assertEquals("i9", (sent.single() as MediaList).items.single().mediaId)
        timer.shutdown(); timer.awaitTermination(1, TimeUnit.SECONDS)
    }
}
