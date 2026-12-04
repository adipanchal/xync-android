package com.theadidev.xync

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaScannerConnection
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.theadidev.xync.accessibility.AccessibilityInjector
import com.theadidev.xync.accessibility.ControlAccess
import com.theadidev.xync.calls.AndroidCalls
import com.theadidev.xync.calls.CallsSync
import com.theadidev.xync.calls.PhoneStateWatcher
import com.theadidev.xync.clipboard.AndroidClipboardIO
import com.theadidev.xync.clipboard.ClipboardSync
import com.theadidev.xync.clipboard.PrefsClipStore
import com.theadidev.xync.connection.ConnectionManager
import com.theadidev.xync.connection.ConnectionSettings
import com.theadidev.xync.crypto.IdentityStore
import com.theadidev.xync.crypto.SecureStore
import com.theadidev.xync.files.AndroidVolumes
import com.theadidev.xync.files.CachedSource
import com.theadidev.xync.files.FileNotifications
import com.theadidev.xync.files.FileTransfers
import com.theadidev.xync.files.FileTransport
import com.theadidev.xync.files.FolderIncoming
import com.theadidev.xync.files.MediaStoreIncoming
import com.theadidev.xync.files.PhoneFilesSync
import com.theadidev.xync.files.RoutingIncoming
import com.theadidev.xync.files.TransferInfo
import com.theadidev.xync.mirror.AndroidMirror
import com.theadidev.xync.mirror.MirrorSync
import com.theadidev.xync.notifications.AndroidApps
import com.theadidev.xync.notifications.NotificationsSync
import com.theadidev.xync.notifications.Outcome
import com.theadidev.xync.pairing.PairingStore
import com.theadidev.xync.phonebook.AndroidPhoneBook
import com.theadidev.xync.phonebook.PhoneBookSync
import com.theadidev.xync.photos.AndroidMedia
import com.theadidev.xync.photos.PhotosSync
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.sms.AndroidSms
import com.theadidev.xync.sms.ContactNames
import com.theadidev.xync.sms.SmsObserver
import com.theadidev.xync.sms.SmsSync
import com.theadidev.xync.wallpaper.AndroidWallpaper
import com.theadidev.xync.wallpaper.WallpaperSync
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class XyncApp : Application() {
    lateinit var graph: Graph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = Graph(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_STATUS, getString(R.string.channel_status), NotificationManager.IMPORTANCE_LOW)
                .apply { description = getString(R.string.channel_status_desc); setShowBadge(false) },
        )
    }

    companion object {
        const val CHANNEL_STATUS = "status"
    }
}

/** App-wide singletons (no DI framework needed for an app this size). */
class Graph(app: Context) {
    private val secure = SecureStore.open(app)
    val identity = IdentityStore(app, secure)
    val pairing = PairingStore(secure)
    val settings = ConnectionSettings(app)
    val connection = ConnectionManager(app, identity, pairing, settings)
    val clipboard = ClipboardSync(identity.deviceId, AndroidClipboardIO(app), PrefsClipStore(app), connection::send).also {
        it.setEnabled(settings.clipboardEnabled)
        connection.register(it)
    }
    val notifications = NotificationsSync(connection::send, connection::resendSnapshot, Executors.newSingleThreadExecutor(), AndroidApps(app))
        .also { connection.register(it) }

    /** Background work that must outlive a screen (e.g. copying a file picked in the app). */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val volumes = AndroidVolumes(app)
    val files = FileTransfers(
        transport = object : FileTransport {
            override fun queueAction(msg: Msg) = connection.sendAction(msg)
            override fun sendNow(msg: Msg, payload: ByteArray, action: Boolean) = connection.sendNow(msg, payload, action)
        },
        store = RoutingIncoming(MediaStoreIncoming(app), FolderIncoming(app, volumes::list)).also { scope.launch { it.cleanup() } },
        worker = Executors.newSingleThreadExecutor(),
        onFinished = { if (!(it.pulled && it.state == TransferInfo.State.DONE)) FileNotifications.finished(app, it) },
    ).also {
        CachedSource.cleanup(app)
        connection.register(it)
    }

    val phoneFiles = PhoneFilesSync(
        send = connection::send,
        worker = Executors.newSingleThreadExecutor(),
        volumes = volumes::list,
        hasAccess = { Environment.isExternalStorageManager() },
        offer = { src, pullId, relPath -> files.send(src, pullId, relPath) },
        mime = { name -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream" },
        editWorker = Executors.newSingleThreadExecutor(),
        onAdded = { added -> MediaScannerConnection.scanFile(app, added.map { it.path }.toTypedArray(), null, null) }, // show up in Gallery
    ).also { connection.register(it) }

    private val androidMedia = AndroidMedia(app)
    val photos = PhotosSync(
        send = connection::send,
        sendPayload = { m, payload -> connection.sendNow(m, payload) },
        worker = Executors.newSingleThreadExecutor(),
        thumbWorker = Executors.newSingleThreadExecutor(),
        timer = Executors.newSingleThreadScheduledExecutor(),
        source = androidMedia,
        offer = { src, pullId, relPath -> files.send(src, pullId, relPath) },
    ).also {
        connection.register(it)
        androidMedia.watch(it::libraryChanged)
    }

    /** The Mac's desktop picture, shown on the drawn MacBook (null = the drawn wallpaper). */
    val macWallpaper = MutableStateFlow<ImageBitmap?>(null)
    private val androidWallpaper = AndroidWallpaper(app)
    val wallpaper = WallpaperSync(
        sendPayload = { m, payload -> connection.sendNow(m, payload) },
        worker = Executors.newSingleThreadExecutor(),
        source = androidWallpaper,
        timer = Executors.newSingleThreadScheduledExecutor(),
        onMac = { jpeg ->
            macWallpaper.value = jpeg?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }?.apply { setHasMipMap(true) }?.asImageBitmap()
        },
    ).also {
        connection.register(it)
        androidWallpaper.watch(it::changed)
    }

    val contacts = ContactNames(app)
    private val androidSms = AndroidSms(app, contacts) { notifications.source?.markConversationRead(it) ?: Outcome.NOT_FOUND }
    val sms = SmsSync(connection::send, Executors.newSingleThreadExecutor(), androidSms).also { connection.register(it) }
    val smsObserver = SmsObserver(app, androidSms) { sms.received(it) }
    val calls = CallsSync(connection::send, AndroidCalls(app)).also { connection.register(it) }
    val phoneWatcher = PhoneStateWatcher(app, calls, contacts)
    val phoneBook = PhoneBookSync(connection::send, Executors.newSingleThreadExecutor(), AndroidPhoneBook(app, contacts) { notifications.source?.clearMissedCalls() }).also { connection.register(it) }

    val controlAccess = ControlAccess(app)
    val mirror = MirrorSync(connection::send, AndroidMirror(app, controlAccess), AccessibilityInjector).also { connection.register(it) }

    /** Start what needs runtime permissions (call again after the user grants them). */
    fun startPermissionedWatchers() {
        controlAccess.apply()
        smsObserver.start()
        phoneWatcher.start()
        photos.libraryChanged() // photo access may have just been granted: let the Mac reload
    }
}

val Context.graph: Graph get() = (applicationContext as XyncApp).graph
