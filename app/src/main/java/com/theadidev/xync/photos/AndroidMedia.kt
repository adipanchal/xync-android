package com.theadidev.xync.photos

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import android.util.Size
import com.theadidev.xync.files.OutgoingSource
import com.theadidev.xync.files.digest
import com.theadidev.xync.protocol.MediaItem
import com.theadidev.xync.sms.has
import java.io.ByteArrayOutputStream
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private const val TAG = "XyncPhotos"

/** The phone's photos and videos from MediaStore (PROTOCOL.md §6.12). mediaId = "i<_ID>" (image) or "v<_ID>" (video). */
class AndroidMedia(private val ctx: Context) : MediaSource {
    private val cr = ctx.contentResolver

    override fun access(): MediaSource.Access = when {
        Environment.isExternalStorageManager() -> MediaSource.Access.FULL
        Build.VERSION.SDK_INT >= 33 && (ctx.has(Manifest.permission.READ_MEDIA_IMAGES) || ctx.has(Manifest.permission.READ_MEDIA_VIDEO)) -> MediaSource.Access.FULL
        Build.VERSION.SDK_INT < 33 && ctx.has(Manifest.permission.READ_EXTERNAL_STORAGE) -> MediaSource.Access.FULL
        Build.VERSION.SDK_INT >= 34 && ctx.has(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) -> MediaSource.Access.LIMITED
        else -> MediaSource.Access.NONE
    }

    override fun records(): List<MediaRecord> = query(video = false) + query(video = true)

    private fun collection(video: Boolean): Uri =
        if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL) else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)

    private fun uri(item: MediaItem): Uri? {
        val id = item.mediaId.drop(1).toLongOrNull() ?: return null
        return ContentUris.withAppendedId(collection(item.video), id)
    }

    private fun query(video: Boolean): List<MediaRecord> {
        val cols = buildList {
            addAll(listOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED,
                MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.BUCKET_ID,
                MediaStore.MediaColumns.BUCKET_DISPLAY_NAME, MediaStore.MediaColumns.ORIENTATION, MediaStore.MediaColumns.VOLUME_NAME))
            if (video) add(MediaStore.MediaColumns.DURATION)
        }
        val out = ArrayList<MediaRecord>()
        runCatching {
            cr.query(collection(video), cols.toTypedArray(), null, null, null)?.use { c ->
                val iOrient = c.getColumnIndex(MediaStore.MediaColumns.ORIENTATION)
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val taken = if (!c.isNull(4) && c.getLong(4) > 0) c.getLong(4) else c.getLong(5) * 1000
                    var w = c.getInt(6); var h = c.getInt(7)
                    if (iOrient >= 0 && !c.isNull(iOrient) && c.getInt(iOrient) % 180 != 0) { val t = w; w = h; h = t }
                    val name = c.getString(1)?.takeIf { it.isNotBlank() } ?: "${if (video) "VID" else "IMG"}_$id"
                    out += MediaRecord(
                        MediaItem(
                            mediaId = (if (video) "v" else "i") + id, name = name,
                            mime = c.getString(2) ?: if (video) "video/mp4" else "image/jpeg", video = video,
                            size = c.getLong(3), taken = taken, width = max(w, 0), height = max(h, 0),
                            albumId = c.getString(8) ?: "0",
                            durationMs = if (video && !c.isNull(12)) c.getLong(12) else null,
                        ),
                        albumName = c.getString(9)?.takeIf { it.isNotBlank() } ?: "Other",
                        albumHint = volumeLabel(c.getString(11)),
                    )
                }
            }
        }.onFailure { Log.w(TAG, "query failed", it) }
        return out
    }

    private val volumeLabels = HashMap<String, String?>()

    /** null for internal storage; the volume's name ("SanDisk SD card", "USB drive") for others. */
    private fun volumeLabel(volume: String?): String? {
        if (volume == null || volume == MediaStore.VOLUME_EXTERNAL_PRIMARY) return null
        return volumeLabels.getOrPut(volume) {
            val sm = ctx.getSystemService(android.os.storage.StorageManager::class.java)
            val v = if (Build.VERSION.SDK_INT >= 30) sm.storageVolumes.firstOrNull { it.mediaStoreVolumeName == volume } else null
            v?.getDescription(ctx)?.takeIf { it.isNotBlank() } ?: "SD card"
        }
    }

    // ------------------------------------------------------------ thumbnails

    override fun thumbnail(item: MediaItem, large: Boolean, maxBytes: Int): MediaSource.Thumb {
        val uri = uri(item) ?: return MediaSource.Thumb.Missing
        val bmp = (if (large) largeBitmap(item, uri) else gridBitmap(uri)) ?: return MediaSource.Thumb.Missing
        var b = if (large) fitLongest(bmp, 1600) else fitShortest(bmp, 256)
        for (round in 0 until 3) {
            for (q in if (large) intArrayOf(85, 70, 55) else intArrayOf(78, 60, 45)) {
                val jpeg = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, q, it) }.toByteArray()
                if (jpeg.size <= maxBytes) return MediaSource.Thumb.Jpeg(jpeg)
            }
            b = Bitmap.createScaledBitmap(b, max(1, (b.width * 0.7).roundToInt()), max(1, (b.height * 0.7).roundToInt()), true)
        }
        return MediaSource.Thumb.TooBig
    }

    /** MediaStore's cached thumbnail: fast, already rotated. Asked at 512 so the shorter side can reach 256. */
    private fun gridBitmap(uri: Uri): Bitmap? = runCatching { cr.loadThumbnail(uri, Size(512, 512), null) }.getOrNull()

    /** A sharper picture for the big view: decode the image itself (EXIF rotation applied), or a video frame. */
    private fun largeBitmap(item: MediaItem, uri: Uri): Bitmap? {
        if (item.video) {
            val frame = runCatching {
                MediaMetadataRetriever().use { r ->
                    r.setDataSource(ctx, uri)
                    val w = item.width.takeIf { it > 0 } ?: 1600
                    val h = item.height.takeIf { it > 0 } ?: 900
                    val s = min(1.0, 1600.0 / max(w, h))
                    r.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, max(1, (w * s).roundToInt()), max(1, (h * s).roundToInt()))
                }
            }.getOrNull()
            return frame ?: runCatching { cr.loadThumbnail(uri, Size(1600, 1600), null) }.getOrNull()
        }
        return runCatching {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(cr, uri)) { d, info, _ ->
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = max(info.size.width, info.size.height)
                if (longest > 1600) {
                    val s = 1600.0 / longest
                    d.setTargetSize(max(1, (info.size.width * s).roundToInt()), max(1, (info.size.height * s).roundToInt()))
                }
            }
        }.getOrNull() ?: runCatching { cr.loadThumbnail(uri, Size(1600, 1600), null) }.getOrNull()
    }

    private fun fitShortest(b: Bitmap, side: Int): Bitmap {
        val s = side.toDouble() / min(b.width, b.height)
        return if (s >= 1) b else Bitmap.createScaledBitmap(b, max(1, (b.width * s).roundToInt()), max(1, (b.height * s).roundToInt()), true)
    }

    private fun fitLongest(b: Bitmap, side: Int): Bitmap {
        val s = side.toDouble() / max(b.width, b.height)
        return if (s >= 1) b else Bitmap.createScaledBitmap(b, max(1, (b.width * s).roundToInt()), max(1, (b.height * s).roundToInt()), true)
    }

    // ------------------------------------------------------------ originals

    override fun open(item: MediaItem): OutgoingSource? {
        val plain = uri(item) ?: return null
        // With ACCESS_MEDIA_LOCATION, ask for the original bytes (Android otherwise blanks the GPS tags).
        val original = if (ctx.has(Manifest.permission.ACCESS_MEDIA_LOCATION)) runCatching { MediaStore.setRequireOriginal(plain) }.getOrNull() else null
        for (u in listOfNotNull(original, plain)) {
            val size = runCatching { cr.openFileDescriptor(u, "r")?.use { it.statSize } }.getOrNull() ?: continue
            return UriSource(ctx, u, item.name, item.mime, if (size >= 0) size else item.size)
        }
        return null
    }

    /** Watch the library; [onChange] runs on a background thread. */
    fun watch(onChange: () -> Unit) {
        val thread = HandlerThread("xync-photos").apply { start() }
        val observer = object : ContentObserver(Handler(thread.looper)) {
            override fun onChange(selfChange: Boolean) = onChange()
        }
        for (u in listOf(collection(false), collection(true))) {
            runCatching { cr.registerContentObserver(u, true, observer) }.onFailure { Log.w(TAG, "observer", it) }
        }
    }
}

/** A photo or video sent straight from MediaStore. Opened on first read, closed when the transfer ends. */
class UriSource(private val ctx: Context, private val uri: Uri, override val name: String, override val mime: String, override val size: Long) : OutgoingSource {
    private var pfd: ParcelFileDescriptor? = null
    private var channel: FileChannel? = null
    private var hash: String? = null

    @Synchronized
    override fun read(offset: Long, len: Int): ByteArray {
        val ch = channel ?: run {
            val p = ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw java.io.FileNotFoundException(name)
            pfd = p
            FileInputStream(p.fileDescriptor).channel.also { channel = it }
        }
        val buf = ByteBuffer.allocate(len)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = ch.read(buf, pos)
            if (n < 0) throw java.io.EOFException(name)
            pos += n
        }
        return buf.array()
    }

    @Synchronized
    override fun sha256(): String = hash ?: digest(ctx.contentResolver.openInputStream(uri) ?: throw java.io.FileNotFoundException(name)).also { hash = it }

    @Synchronized
    override fun close() {
        runCatching { channel?.close() }
        runCatching { pfd?.close() }
        channel = null; pfd = null
    }
}
