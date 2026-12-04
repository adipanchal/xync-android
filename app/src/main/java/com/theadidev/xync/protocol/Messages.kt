package com.theadidev.xync.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.UUID

/**
 * Typed models for every message in protocol/PROTOCOL.md §6 (mirror: protocol/schema.json).
 * The JSON "type" field is the class discriminator (see [Wire]). Optional fields default to null
 * and are omitted on the wire; id/ts default to fresh values so `Ping()` is a valid new message.
 */

const val PROTOCOL_VERSION = 1

fun newId(): String = UUID.randomUUID().toString()
fun nowMs(): Long = System.currentTimeMillis()

@Serializable
sealed interface Msg {
    val id: String
    val ts: Long
}

/** Messages that carry `payloadSize` raw bytes after the JSON. */
interface HasPayload {
    val payloadSize: Int
}

// ---------------------------------------------------------------- shared objects

/** An app on the phone, for the Mac's per-app notification switches. */
@Serializable data class NotifApp(val packageName: String, val name: String, val iconPng: String? = null)

@Serializable
data class NotificationData(
    val key: String, val packageName: String, val appName: String, val title: String, val text: String,
    val canReply: Boolean, val postedAt: Long, val iconPng: String? = null,
)

@Serializable data class DndView(val on: Boolean)
@Serializable data class BatteryView(val level: Int, val charging: Boolean)
@Serializable data class CallView(val state: String, val number: String? = null, val contactName: String? = null, val muted: Boolean? = null)
@Serializable data class ClipboardView(val hash: String, val ts: Long)

@Serializable
data class SmsThread(
    val threadId: String, val addresses: List<String>, val contactName: String? = null,
    val snippet: String, val date: Long, val unreadCount: Int,
)

@Serializable
data class SmsMessage(
    val msgId: String, val threadId: String, val address: String, val contactName: String? = null,
    val body: String, val date: Long, val box: String, val read: Boolean,
)

@Serializable
data class CallLogEntry(
    val callId: String, val number: String? = null, val contactName: String? = null,
    val date: Long, val durationSec: Int, val kind: String,
)

@Serializable data class ContactNumber(val number: String, val label: String? = null)
@Serializable data class Contact(val contactId: String, val name: String, val numbers: List<ContactNumber>, val starred: Boolean, val hasPhoto: Boolean? = null)
@Serializable data class ContactPhoto(val contactId: String, val jpeg: String)

@Serializable data class FsVolume(val label: String, val kind: String, val total: Long, val free: Long, val writable: Boolean)
@Serializable data class FsEntry(val name: String, val dir: Boolean, val size: Long, val modified: Long, val volume: FsVolume? = null)

@Serializable
data class MediaItem(
    val mediaId: String, val name: String, val mime: String, val video: Boolean, val size: Long, val taken: Long,
    val width: Int, val height: Int, val albumId: String, val durationMs: Long? = null,
)
@Serializable data class MediaAlbum(val albumId: String, val name: String, val count: Int, val coverId: String)
@Serializable data class MediaThumb(val mediaId: String, val length: Int)

// ---------------------------------------------------------------- handshake

@Serializable @SerialName("hello.commit")
data class HelloCommit(val commit: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("hello")
data class Hello(
    val deviceId: String, val name: String, val platform: String, val protocolVersion: Int,
    val identityPub: String, val ephemeralPub: String,
    override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg

@Serializable @SerialName("error")
data class ErrorMsg(val code: String, val message: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- session

/** The phone's user just asked to connect: a Mac that was told to disconnect lets it back in (§4.11). */
@Serializable @SerialName("session.resume")
data class SessionResume(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("pair.request")
data class PairRequest(
    /** Phone only: proof that it scanned the Mac's QR code (§4.12). */
    val proof: String? = null,
    override val id: String = newId(),
    override val ts: Long = nowMs(),
) : Msg

@Serializable @SerialName("pair.confirm")
data class PairConfirm(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("pair.reject")
data class PairReject(val reason: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("ping")
data class Ping(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("pong")
data class Pong(val refId: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("ack")
data class Ack(val refId: String, val ok: Boolean, val error: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("sync.snapshot")
data class SyncSnapshot(
    val notifications: List<NotificationData>, val dnd: DndView, val battery: BatteryView? = null,
    val call: CallView? = null, val clipboard: ClipboardView? = null,
    override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg

@Serializable @SerialName("battery")
data class BatteryMsg(val level: Int, val charging: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- clipboard

@Serializable @SerialName("clipboard")
data class ClipboardMsg(val text: String, val hash: String, val origin: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- notifications

@Serializable @SerialName("notif.posted")
data class NotifPosted(
    val key: String, val packageName: String, val appName: String, val title: String, val text: String,
    val canReply: Boolean, val postedAt: Long, val iconPng: String? = null,
    override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg

@Serializable @SerialName("notif.removed")
data class NotifRemoved(val key: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("notif.reply")
data class NotifReply(val key: String, val text: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("notif.dismiss")
data class NotifDismiss(val key: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("notif.apps.get")
data class NotifAppsGet(val limit: Int, val offset: Int? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("notif.apps")
data class NotifApps(val refId: String, val apps: List<NotifApp>, val hasMore: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- files

@Serializable @SerialName("file.offer")
data class FileOffer(
    val fileId: String, val name: String, val size: Long, val mime: String,
    val pullId: String? = null, val relPath: String? = null, val destDir: String? = null,
    override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg

@Serializable @SerialName("file.accept")
data class FileAccept(val fileId: String, val offset: Long, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("file.reject")
data class FileReject(val fileId: String, val reason: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("file.chunk")
data class FileChunk(val fileId: String, val offset: Long, override val payloadSize: Int, override val id: String = newId(), override val ts: Long = nowMs()) : Msg, HasPayload

@Serializable @SerialName("file.done")
data class FileDone(val fileId: String, val sha256: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("file.cancel")
data class FileCancel(val fileId: String, val reason: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- sms

@Serializable @SerialName("sms.threads.get")
data class SmsThreadsGet(val limit: Int, val before: Long? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("sms.threads")
data class SmsThreads(val refId: String, val threads: List<SmsThread>, val hasMore: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("sms.messages.get")
data class SmsMessagesGet(val threadId: String, val limit: Int, val before: Long? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("sms.messages")
data class SmsMessages(val refId: String, val threadId: String, val messages: List<SmsMessage>, val hasMore: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("sms.received")
data class SmsReceived(val message: SmsMessage, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("sms.send")
data class SmsSend(val address: String, val body: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("sms.read")
data class SmsRead(val threadId: String, val upTo: Long, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("calls.log.get")
data class CallsLogGet(val limit: Int, val before: Long? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("calls.log")
data class CallsLog(val refId: String, val calls: List<CallLogEntry>, val hasMore: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("calls.read")
data class CallsRead(val upTo: Long, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("contacts.photos.get")
data class ContactsPhotosGet(val contactIds: List<String>, val size: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("contacts.photos")
data class ContactsPhotos(val refId: String, val size: String, val photos: List<ContactPhoto>, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.list")
data class FsList(val path: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.listing")
data class FsListing(val refId: String, val path: String, val entries: List<FsEntry>, val error: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.pull")
data class FsPull(val path: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.pulling")
data class FsPulling(val refId: String, val files: Int, val bytes: Long, val error: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.mkdir")
data class FsMkdir(val path: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.copy")
data class FsCopy(val paths: List<String>, val destDir: String, val move: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.delete")
data class FsDelete(val paths: List<String>, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("fs.changed")
data class FsChanged(val refId: String, val error: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("contacts.get")
data class ContactsGet(val limit: Int, val offset: Int? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("contacts")
data class Contacts(val refId: String, val contacts: List<Contact>, val hasMore: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- photos & videos (§6.12)

@Serializable @SerialName("media.get")
data class MediaGet(val limit: Int, val offset: Int? = null, val albumId: String? = null, val kind: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("media")
data class MediaList(
    val refId: String, val items: List<MediaItem>, val hasMore: Boolean, val total: Int,
    val limited: Boolean? = null, val error: String? = null,
    override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg

@Serializable @SerialName("media.albums.get")
data class MediaAlbumsGet(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("media.albums")
data class MediaAlbums(val refId: String, val albums: List<MediaAlbum>, val error: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("media.thumbs.get")
data class MediaThumbsGet(val mediaIds: List<String>, val size: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("media.thumbs")
data class MediaThumbs(
    val refId: String, val size: String, val thumbs: List<MediaThumb>, val missing: List<String>? = null,
    override val payloadSize: Int, override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg, HasPayload

@Serializable @SerialName("media.pull")
data class MediaPull(val mediaIds: List<String>, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("media.pulling")
data class MediaPulling(val refId: String, val files: Int, val bytes: Long, val error: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("media.changed")
data class MediaChanged(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- wallpaper (§6.13)

@Serializable @SerialName("wallpaper.get")
data class WallpaperGet(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("wallpaper.changed")
data class WallpaperChanged(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("wallpaper")
data class Wallpaper(
    val refId: String, val screenWidth: Int, val screenHeight: Int, val width: Int? = null, val height: Int? = null,
    val error: String? = null, override val payloadSize: Int, override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg, HasPayload

@Serializable @SerialName("wallpaper.mac")
data class WallpaperMac(
    val width: Int? = null, val height: Int? = null, override val payloadSize: Int, override val id: String = newId(), override val ts: Long = nowMs(),
) : Msg, HasPayload

// ---------------------------------------------------------------- calls

@Serializable @SerialName("call.state")
data class CallState(val state: String, val number: String? = null, val contactName: String? = null, val muted: Boolean? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("call.action")
data class CallAction(val action: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("call.dial")
data class CallDial(val number: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- dnd

@Serializable @SerialName("dnd.state")
data class DndState(val on: Boolean, val origin: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("dnd.set")
data class DndSet(val on: Boolean, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

// ---------------------------------------------------------------- mirroring & input

@Serializable @SerialName("mirror.start")
data class MirrorStart(val maxHeight: Int? = null, val fps: Int? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("mirror.stop")
data class MirrorStop(val reason: String? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("mirror.config")
data class MirrorConfig(val width: Int, val height: Int, val canControl: Boolean? = null, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("mirror.frame")
data class MirrorFrame(val keyframe: Boolean, val ptsUs: Long, override val payloadSize: Int, override val id: String = newId(), override val ts: Long = nowMs()) : Msg, HasPayload

@Serializable @SerialName("mirror.keyframe")
data class MirrorKeyframe(override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("input.tap")
data class InputTap(val x: Double, val y: Double, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("input.swipe")
data class InputSwipe(val x1: Double, val y1: Double, val x2: Double, val y2: Double, val durationMs: Int, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("input.key")
data class InputKey(val key: String, override val id: String = newId(), override val ts: Long = nowMs()) : Msg

@Serializable @SerialName("input.touch")
data class InputTouch(val action: String, val x: Double, val y: Double, override val id: String = newId(), override val ts: Long = nowMs()) : Msg
