package com.theadidev.xync.files

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.UUID

private const val TAG = "XyncFiles"
private const val PARTIAL_TTL_MS = 24 * 3600 * 1000L

/** A private copy of a shared file in the app cache (PROTOCOL.md §6.5: survives the share activity). */
class CachedSource(private val file: File, override val name: String, override val mime: String) : OutgoingSource {
    override val size: Long = file.length()
    private var raf: RandomAccessFile? = null
    private var hash: String? = null

    @Synchronized
    override fun read(offset: Long, len: Int): ByteArray {
        val f = raf ?: RandomAccessFile(file, "r").also { raf = it }
        f.seek(offset)
        return ByteArray(len).also { f.readFully(it) }
    }

    @Synchronized
    override fun sha256(): String = hash ?: digest(file.inputStream()).also { hash = it }

    @Synchronized
    override fun close() {
        runCatching { raf?.close() }
        raf = null
        file.delete()
    }

    companion object {
        /** Copy a content:// file into the cache. Blocking; call off the main thread. */
        fun copyFrom(ctx: Context, uri: Uri, onProgress: (Long, Long) -> Unit = { _, _ -> }): CachedSource {
            val cr = ctx.contentResolver
            var name = "file"
            var size = -1L
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let { c.getString(it) }?.let { name = it }
                    c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let { size = c.getLong(it) }
                }
            }
            val mime = cr.getType(uri) ?: "application/octet-stream"
            val dir = File(ctx.cacheDir, "outgoing").apply { mkdirs() }
            val out = File(dir, UUID.randomUUID().toString())
            cr.openInputStream(uri)!!.use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(1 shl 16)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        total += n
                        onProgress(total, size)
                    }
                }
            }
            return CachedSource(out, name, mime)
        }

        /** Leftover copies from a previous run (app was killed mid-transfer). */
        fun cleanup(ctx: Context) {
            File(ctx.cacheDir, "outgoing").listFiles()?.forEach { it.delete() }
        }
    }
}

/**
 * Incoming files go straight into Downloads/Xync as *pending* MediaStore items (invisible
 * to other apps until finished), so a transfer can resume after a reconnect or app restart.
 */
class MediaStoreIncoming(private val ctx: Context) : IncomingStore {
    private val prefs = ctx.getSharedPreferences("xync_incoming", Context.MODE_PRIVATE)
    private val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val relativePath = Environment.DIRECTORY_DOWNLOADS + "/Xync"

    override fun open(fileId: String, name: String, size: Long, mime: String, destDir: String?): IncomingSink {
        prefs.getString(fileId, null)?.let { JSONObject(it) }?.let { rec ->
            val uri = Uri.parse(rec.getString("uri"))
            runCatching { return Sink(fileId, uri) }.onFailure { Log.w(TAG, "partial $fileId unusable, starting over", it) }
            forget(fileId)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(collection, values) ?: error("MediaStore insert failed")
        prefs.edit().putString(fileId, JSONObject().put("uri", uri.toString()).put("created", System.currentTimeMillis()).toString()).apply()
        return Sink(fileId, uri)
    }

    private fun forget(fileId: String) = prefs.edit().remove(fileId).apply()

    /** Delete partial files older than 24 h (§6.5). */
    fun cleanup() {
        val now = System.currentTimeMillis()
        for ((id, v) in prefs.all) {
            val rec = runCatching { JSONObject(v as String) }.getOrNull() ?: continue
            if (now - rec.optLong("created") > PARTIAL_TTL_MS) {
                runCatching { ctx.contentResolver.delete(Uri.parse(rec.getString("uri")), null, null) }
                forget(id)
            }
        }
    }

    private inner class Sink(val fileId: String, val uri: Uri) : IncomingSink {
        private val pfd: ParcelFileDescriptor = ctx.contentResolver.openFileDescriptor(uri, "rw") ?: error("can't open $uri")
        private val channel: FileChannel = FileOutputStream(pfd.fileDescriptor).channel
        @Volatile override var written: Long = channel.size()
            private set
        private var sinceSync = 0L

        override fun write(bytes: ByteArray) {
            val buf = ByteBuffer.wrap(bytes)
            var pos = written
            while (buf.hasRemaining()) pos += channel.write(buf, pos)
            written = pos
            sinceSync += bytes.size
            if (sinceSync >= 4L shl 20) { channel.force(false); sinceSync = 0 } // not every chunk (§6.5)
        }

        override fun sha256(): String {
            channel.force(false)
            return digest(ctx.contentResolver.openInputStream(uri)!!)
        }

        override fun finish(): String {
            channel.force(true)
            close()
            ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            forget(fileId)
            return uri.toString()
        }

        override fun discard() {
            close()
            runCatching { ctx.contentResolver.delete(uri, null, null) }
            forget(fileId)
        }

        private fun close() {
            runCatching { channel.close() }
            runCatching { pfd.close() }
        }
    }
}

/** Picks the store: Downloads/Xync (MediaStore) normally, a shared-storage folder for offers with destDir (§6.11). */
class RoutingIncoming(private val media: MediaStoreIncoming, private val folder: FolderIncoming) : IncomingStore {
    override fun open(fileId: String, name: String, size: Long, mime: String, destDir: String?): IncomingSink =
        if (destDir == null) media.open(fileId, name, size, mime, null) else folder.open(fileId, name, size, mime, destDir)

    fun cleanup() { media.cleanup(); folder.cleanup() }
}

/**
 * Files the Mac dropped into a phone folder on any volume (PROTOCOL.md §6.11). Needs All files access. The partial
 * file is a hidden `.<fileId>.xyncpart` in the target folder (resumable), renamed when finished.
 */
class FolderIncoming(
    private val ctx: Context,
    private val volumes: () -> List<Volume>,
    private val hasAccess: () -> Boolean = { Environment.isExternalStorageManager() },
) : IncomingStore {
    private val prefs = ctx.getSharedPreferences("xync_incoming_dir", Context.MODE_PRIVATE)

    override fun open(fileId: String, name: String, size: Long, mime: String, destDir: String?): IncomingSink {
        if (!hasAccess()) throw SecurityException("no All files access")
        val segs = destDir.orEmpty().split('/').filter { it.isNotEmpty() }
        // first segment = volume id (kept as is), the rest are folder names
        val rel = (segs.take(1) + segs.drop(1).map { FileTransfers.sanitize(it) }).joinToString("/")
        val (vol, dir) = StoragePaths.resolve(volumes(), rel) ?: throw java.io.FileNotFoundException("no such volume")
        if (!vol.writable) throw SecurityException("read-only volume")
        if (!dir.isDirectory && !dir.mkdirs()) error("can't create $rel")
        val part = File(dir, ".$fileId.xyncpart")
        if (!prefs.contains(fileId)) {
            prefs.edit().putString(fileId, JSONObject().put("part", part.path).put("created", System.currentTimeMillis()).toString()).apply()
        }
        return FileSink(fileId, part, dir, name)
    }

    private fun forget(fileId: String) = prefs.edit().remove(fileId).apply()

    /** Delete partial files older than 24 h (§6.5). */
    fun cleanup() {
        val now = System.currentTimeMillis()
        for ((id, v) in prefs.all) {
            val rec = runCatching { JSONObject(v as String) }.getOrNull() ?: continue
            if (now - rec.optLong("created") > PARTIAL_TTL_MS) {
                runCatching { File(rec.getString("part")).delete() }
                forget(id)
            }
        }
    }

    private inner class FileSink(val fileId: String, val part: File, val dir: File, val name: String) : IncomingSink {
        private val raf = RandomAccessFile(part, "rw")
        private val channel: FileChannel = raf.channel
        @Volatile override var written: Long = channel.size()
            private set
        private var sinceSync = 0L

        override fun write(bytes: ByteArray) {
            val buf = ByteBuffer.wrap(bytes)
            var pos = written
            while (buf.hasRemaining()) pos += channel.write(buf, pos)
            written = pos
            sinceSync += bytes.size
            if (sinceSync >= 4L shl 20) { channel.force(false); sinceSync = 0 }
        }

        override fun sha256(): String {
            channel.force(false)
            return digest(part.inputStream())
        }

        override fun finish(): String {
            channel.force(true)
            runCatching { raf.close() }
            val dest = uniqueFile(dir, name)
            if (!part.renameTo(dest)) { part.copyTo(dest); part.delete() }
            forget(fileId)
            MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), null, null) // show up in Gallery / Files
            return dest.path
        }

        override fun discard() {
            runCatching { raf.close() }
            part.delete()
            forget(fileId)
        }
    }
}

/** `name`, or `name (1).ext`, `name (2).ext`… if taken. */
internal fun uniqueFile(dir: File, name: String): File {
    var f = File(dir, name)
    val stem = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var n = 1
    while (f.exists()) {
        f = File(dir, if (ext.isEmpty() || stem.isEmpty()) "$name ($n)" else "$stem ($n).$ext")
        n++
    }
    return f
}
