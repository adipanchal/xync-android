package com.theadidev.xync

import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.Wallpaper
import com.theadidev.xync.protocol.WallpaperChanged
import com.theadidev.xync.protocol.WallpaperGet
import com.theadidev.xync.protocol.WallpaperMac
import com.theadidev.xync.wallpaper.WallpaperSource
import com.theadidev.xync.wallpaper.WallpaperSync
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/** §6.13: wallpaper.get → one wallpaper reply (JPEG payload, or an error with an empty payload). */
class WallpaperTest {
    private class FakeSource(var pic: () -> WallpaperSource.Picture) : WallpaperSource {
        override fun screenSize() = 1080 to 2340
        override fun picture() = pic()
    }

    private fun ask(source: WallpaperSource): Pair<Wallpaper, ByteArray> {
        val sent = mutableListOf<Pair<Msg, ByteArray>>()
        val sync = WallpaperSync({ m, p -> sent += m to p; true }, { it.run() }, source)
        val get = WallpaperGet()
        sync.onMessage(get, ByteArray(0))
        assertEquals(1, sent.size)
        val w = sent[0].first as Wallpaper
        assertEquals(get.id, w.refId)
        assertEquals(1080, w.screenWidth); assertEquals(2340, w.screenHeight)
        assertEquals(sent[0].second.size, w.payloadSize)
        return w to sent[0].second
    }

    @Test fun sendsTheJpeg() {
        val jpeg = byteArrayOf(1, 2, 3, 4)
        val (w, payload) = ask(FakeSource { WallpaperSource.Picture.Jpeg(jpeg, 369, 800) })
        assertNull(w.error); assertEquals(369, w.width); assertEquals(800, w.height)
        assertArrayEquals(jpeg, payload)
    }

    @Test fun receivesTheMacsPicture() {
        val got = mutableListOf<ByteArray?>()
        val sync = WallpaperSync({ _, _ -> true }, { it.run() }, FakeSource { WallpaperSource.Picture.Unavailable }) { got += it }
        sync.onMessage(WallpaperMac(800, 450, 3), byteArrayOf(1, 2, 3))
        sync.onMessage(WallpaperMac(payloadSize = 0), ByteArray(0))
        assertArrayEquals(byteArrayOf(1, 2, 3), got[0]); assertNull(got[1])
    }

    @Test fun severalChangesSendOneMessage() {
        val sent = CopyOnWriteArrayList<Msg>()
        val timer = Executors.newSingleThreadScheduledExecutor()
        val sync = WallpaperSync({ m, _ -> sent += m; true }, { it.run() }, FakeSource { WallpaperSource.Picture.Unavailable }, timer = timer)
        repeat(3) { sync.changed() }
        Thread.sleep(WallpaperSync.SETTLE_MS + 500)
        timer.shutdownNow()
        assertEquals(1, sent.size); assertEquals(true, sent[0] is WallpaperChanged)
    }

    @Test fun errorsHaveNoPicture() {
        assertEquals("permission_denied", ask(FakeSource { WallpaperSource.Picture.Denied }).first.error)
        assertEquals("unavailable", ask(FakeSource { WallpaperSource.Picture.Unavailable }).first.error)
        val (w, payload) = ask(FakeSource { throw IllegalStateException("boom") })
        assertEquals("failed", w.error); assertNull(w.width); assertEquals(0, payload.size)
    }
}
