package com.theadidev.xync

import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.files.FileTransfers
import com.theadidev.xync.files.FileTransport
import com.theadidev.xync.files.IncomingSink
import com.theadidev.xync.files.IncomingStore
import com.theadidev.xync.files.OutgoingSource
import com.theadidev.xync.files.PhoneFilesSync
import com.theadidev.xync.files.StoragePaths
import com.theadidev.xync.files.Volume
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.FileOffer
import com.theadidev.xync.protocol.FsChanged
import com.theadidev.xync.protocol.FsCopy
import com.theadidev.xync.protocol.FsDelete
import com.theadidev.xync.protocol.FsList
import com.theadidev.xync.protocol.FsListing
import com.theadidev.xync.protocol.FsMkdir
import com.theadidev.xync.protocol.FsPull
import com.theadidev.xync.protocol.FsPulling
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SmsThreadsGet
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class PhoneFilesTest {
    private val root = Files.createTempDirectory("xync-fs").toFile()
    private val sd = Files.createTempDirectory("xync-sd").toFile()
    private val volumes = listOf(
        Volume("primary", "Internal storage", "internal", root, true),
        Volume("1A2B-3C4D", "SD card", "sdcard", sd, false),
    )
    private val sent = mutableListOf<Msg>()
    private val offered = mutableListOf<Triple<OutgoingSource, String, String>>()
    private var access = true
    private val sync = PhoneFilesSync({ sent += it; true }, { it.run() }, { volumes }, { access }, { s, p, r -> offered += Triple(s, p, r) })

    @After fun tearDown() { root.deleteRecursively(); sd.deleteRecursively() }

    private fun file(rel: String, text: String) = File(root, rel).apply { parentFile.mkdirs(); writeText(text) }

    @Test
    fun resolveRejectsTraversal() {
        assertEquals(root, StoragePaths.resolve(root, ""))
        assertEquals(File(root, "DCIM/Camera"), StoragePaths.resolve(root, "DCIM/Camera"))
        for (bad in listOf("..", "a/../b", "a//b", "/a", "a/", "./a")) assertNull(bad, StoragePaths.resolve(root, bad))
        assertEquals(File(sd, "Music"), StoragePaths.resolve(volumes, "1A2B-3C4D/Music")?.second)
        assertEquals(root, StoragePaths.resolve(volumes, "primary")?.second)
        for (bad in listOf("", "primary/", "nope/DCIM", "primary/../x")) assertNull(bad, StoragePaths.resolve(volumes, bad))
    }

    @Test
    fun listsFolderWithSizesAndKinds() {
        file("DCIM/Camera/a.jpg", "12345")
        file("DCIM/notes.txt", "hi")
        val req = FsList("primary/DCIM")
        assertEquals(FeatureResult.Handled(), sync.onMessage(req, ByteArray(0)))
        val r = sent.single() as FsListing
        assertEquals(req.id, r.refId); assertEquals("primary/DCIM", r.path); assertNull(r.error)
        val byName = r.entries.associateBy { it.name }
        assertTrue(byName.getValue("Camera").dir); assertEquals(0L, byName.getValue("Camera").size)
        assertEquals(2L, byName.getValue("notes.txt").size)
    }

    @Test
    fun listErrors() {
        sync.onMessage(FsList("primary/nope"), ByteArray(0))
        sync.onMessage(FsList("primary/../etc"), ByteArray(0))
        sync.onMessage(FsList("DCIM"), ByteArray(0)) // not a volume id
        access = false
        sync.onMessage(FsList("primary"), ByteArray(0))
        assertEquals(listOf("not_found", "not_found", "not_found", "permission_denied"), sent.map { (it as FsListing).error })
    }

    @Test
    fun topLevelListsVolumesWithoutPermission() {
        access = false
        sync.onMessage(FsList(""), ByteArray(0))
        val r = sent.single() as FsListing
        assertNull(r.error)
        assertEquals(listOf("primary", "1A2B-3C4D"), r.entries.map { it.name })
        assertTrue(r.entries.all { it.dir })
        val card = r.entries[1].volume!!
        assertEquals("sdcard", card.kind); assertEquals("SD card", card.label); assertEquals(false, card.writable)
        assertTrue(card.total > 0)
    }

    @Test
    fun pullFolderOffersEveryFileWithRelativePaths() {
        file("DCIM/Camera/a.jpg", "aaa")
        file("DCIM/Camera/2024/b.jpg", "bb")
        val req = FsPull("primary/DCIM/Camera")
        sync.onMessage(req, ByteArray(0))
        val p = sent.single() as FsPulling
        assertEquals(req.id, p.refId); assertEquals(2, p.files); assertEquals(5L, p.bytes)
        assertEquals(setOf("Camera/a.jpg", "Camera/2024/b.jpg"), offered.map { it.third }.toSet())
        assertTrue(offered.all { it.second == req.id })
        val a = offered.first { it.third == "Camera/a.jpg" }.first
        assertEquals("aaa", String(a.read(0, 3))); assertEquals("image/jpeg", a.mime)
        a.close()
        assertTrue("pulled files are never deleted", File(root, "DCIM/Camera/a.jpg").exists())
    }

    @Test
    fun pullSingleFileAndErrors() {
        file("Download/x.pdf", "pdf")
        File(sd, "Music").mkdirs(); File(sd, "Music/song.mp3").writeText("la")
        sync.onMessage(FsPull("primary/Download/x.pdf"), ByteArray(0))
        sync.onMessage(FsPull("1A2B-3C4D/Music"), ByteArray(0)) // from the SD card
        assertEquals(listOf("x.pdf", "Music/song.mp3"), offered.map { it.third })
        sync.onMessage(FsPull("primary/Download/missing"), ByteArray(0))
        sync.onMessage(FsPull("primary"), ByteArray(0)) // never a whole volume
        sync.onMessage(FsPull(""), ByteArray(0))
        assertEquals(listOf(null, null, "not_found", "not_found", "not_found"), sent.map { (it as FsPulling).error })
    }

    private fun change(m: Msg): String? { sent.clear(); sync.onMessage(m, ByteArray(0)); return (sent.single() as FsChanged).also { assertEquals(m.id, it.refId) }.error }

    @Test
    fun makesFolders() {
        assertNull(change(FsMkdir("primary/New")))
        assertTrue(File(root, "New").isDirectory)
        assertEquals("exists", change(FsMkdir("primary/New")))
        assertEquals("not_found", change(FsMkdir("primary/no/parent")))
        assertEquals("not_found", change(FsMkdir("primary")))
        assertEquals("not_found", change(FsMkdir("primary/../x")))
        assertEquals("permission_denied", change(FsMkdir("1A2B-3C4D/New"))) // read-only volume
        access = false
        assertEquals("permission_denied", change(FsMkdir("primary/Other")))
    }

    @Test
    fun copiesAndNeverOverwrites() {
        file("A/a.txt", "one"); file("B/a.txt", "other"); file("A/sub/deep/b.txt", "two")
        assertNull(change(FsCopy(listOf("primary/A/a.txt", "primary/A/sub"), "primary/B", false)))
        assertEquals("other", File(root, "B/a.txt").readText())
        assertEquals("one", File(root, "B/a (1).txt").readText())
        assertEquals("two", File(root, "B/sub/deep/b.txt").readText())
        assertTrue(File(root, "A/a.txt").exists())
        assertNull(change(FsCopy(listOf("primary/A/a.txt"), "primary/A", false))) // duplicate in place
        assertEquals("one", File(root, "A/a (1).txt").readText())
    }

    @Test
    fun movesWithinAndFromReadOnly() {
        file("A/a.txt", "one"); file("A/sub/b.txt", "two"); File(root, "B").mkdirs()
        assertNull(change(FsCopy(listOf("primary/A/a.txt", "primary/A/sub"), "primary/B", true)))
        assertEquals("one", File(root, "B/a.txt").readText()); assertEquals("two", File(root, "B/sub/b.txt").readText())
        assertEquals(emptyList<String>(), File(root, "A").list()!!.toList())
        assertNull(change(FsCopy(listOf("primary/B/a.txt"), "primary/B", true))) // already there
        assertEquals(setOf("a.txt", "sub"), File(root, "B").list()!!.toSet())
        File(sd, "s.mp3").writeText("la")
        assertEquals("permission_denied", change(FsCopy(listOf("1A2B-3C4D/s.mp3"), "primary/B", true)))
        assertNull(change(FsCopy(listOf("1A2B-3C4D/s.mp3"), "primary/B", false)))
        assertTrue(File(root, "B/s.mp3").exists() && File(sd, "s.mp3").exists())
    }

    @Test
    fun refusesFolderIntoItselfAndBadPathsWithoutChangingAnything() {
        file("A/sub/b.txt", "two"); file("C/c.txt", "c"); file("AB/x", "x")
        assertEquals("failed", change(FsCopy(listOf("primary/A"), "primary/A/sub", true)))
        assertEquals("failed", change(FsCopy(listOf("primary/A"), "primary/A", false)))
        assertEquals("not_found", change(FsCopy(listOf("primary/C/c.txt", "primary/nope"), "primary/A", true)))
        assertEquals("not_found", change(FsCopy(listOf("primary"), "primary/A", false)))
        assertEquals("not_found", change(FsDelete(listOf("primary/C/c.txt", "primary/nope"))))
        for (bad in listOf("", "primary", "primary/", "primary/..", "primary/A/../C")) assertEquals(bad, "not_found", change(FsDelete(listOf(bad))))
        assertTrue(File(root, "C/c.txt").exists() && File(root, "A/sub/b.txt").exists())
        assertNull(change(FsCopy(listOf("primary/A"), "primary/AB", true))) // a name that only starts the same is fine
        assertTrue(File(root, "AB/A/sub/b.txt").exists())
    }

    @Test
    fun deletesWithoutFollowingLinks() {
        file("A/sub/b.txt", "two"); file("keep/k.txt", "k")
        Files.createSymbolicLink(File(root, "A/link").toPath(), File(root, "keep").toPath())
        Files.createSymbolicLink(File(root, "top").toPath(), File(root, "keep").toPath())
        assertEquals("not_found", change(FsDelete(listOf("primary/top"))))
        assertNull(change(FsDelete(listOf("primary/A"))))
        assertTrue(!File(root, "A").exists() && File(root, "keep/k.txt").exists())
        File(sd, "s.mp3").writeText("la")
        assertEquals("permission_denied", change(FsDelete(listOf("1A2B-3C4D/s.mp3"))))
        assertTrue(File(sd, "s.mp3").exists())
    }

    @Test
    fun ignoresOtherMessages() {
        assertEquals(FeatureResult.NotMine, sync.onMessage(SmsThreadsGet(10), ByteArray(0)))
    }
}

/** The transfer engine carries the §6.11 fields: pullId/relPath out, destDir in. */
class TransferFieldsTest {
    private val queued = mutableListOf<Msg>()
    private var openedDest: String? = "unset"
    private var deny = false
    private val store = object : IncomingStore {
        override fun open(fileId: String, name: String, size: Long, mime: String, destDir: String?): IncomingSink {
            if (deny) throw SecurityException("no access")
            openedDest = destDir
            return object : IncomingSink {
                override val written = 0L
                override fun write(bytes: ByteArray) {}
                override fun sha256() = ""
                override fun finish() = "x"
                override fun discard() {}
            }
        }
    }
    private val files = FileTransfers(object : FileTransport {
        override fun queueAction(msg: Msg) { queued += msg }
        override fun sendNow(msg: Msg, payload: ByteArray, action: Boolean) = true
    }, store, { it.run() })

    private val src = object : OutgoingSource {
        override val name = "a.jpg"; override val size = 0L; override val mime = "image/jpeg"
        override fun read(offset: Long, len: Int) = ByteArray(0)
        override fun sha256() = ""
        override fun close() {}
    }

    @Test
    fun pulledOfferCarriesPullIdAndRelPath() {
        files.send(src, pullId = "p1", relPath = "Camera/a.jpg")
        val o = queued.single() as FileOffer
        assertEquals("p1", o.pullId); assertEquals("Camera/a.jpg", o.relPath); assertNull(o.destDir)
        assertTrue(files.transfers.value.single().pulled)
    }

    @Test
    fun incomingDestDirReachesStoreAndDenialIsReported() {
        val a = files.onMessage(FileOffer("f1", "r.pdf", 3, "application/pdf", destDir = "primary/Documents/Work"), ByteArray(0))
        assertEquals("primary/Documents/Work", openedDest)
        assertTrue(((a as FeatureResult.Handled).ack as Ack).ok)
        deny = true
        val b = files.onMessage(FileOffer("f2", "r.pdf", 3, "application/pdf", destDir = "Documents"), ByteArray(0))
        assertEquals("permission_denied", ((b as FeatureResult.Handled).ack as Ack).error)
    }
}
