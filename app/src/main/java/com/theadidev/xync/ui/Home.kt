package com.theadidev.xync.ui

import android.content.Intent
import android.net.Uri
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowOutward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.ContentPasteGo
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.UploadFile
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ScreenShare
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.theadidev.xync.accessibility.ControlAccess
import com.theadidev.xync.clipboard.readClipboardText
import com.theadidev.xync.connection.XyncService
import com.theadidev.xync.connection.ConnStatus
import com.theadidev.xync.files.CachedSource
import com.theadidev.xync.files.TransferInfo
import com.theadidev.xync.graph
import com.theadidev.xync.notifications.TestNotification
import kotlinx.coroutines.launch

private enum class Sheet { Notifications, Messages, Clipboard, Files, Mirror }

@Composable
fun HomeTab(onOpen: (Screen) -> Unit, onPermissions: () -> Unit) {
    val ctx = LocalContext.current
    val g = ctx.graph
    val status by g.connection.status.collectAsStateWithLifecycle()
    val paired by g.pairing.paired.collectAsStateWithLifecycle()
    val paused by g.settings.paused.collectAsStateWithLifecycle()
    val clipOn by g.clipboard.enabled.collectAsStateWithLifecycle()
    val transfers by g.files.transfers.collectAsStateWithLifecycle()
    val notifAccess by g.notifications.accessGranted.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    @Suppress("UNUSED_EXPRESSION") tick
    var sheet by remember { mutableStateOf<Sheet?>(null) }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        for (uri in uris) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            g.scope.launch { runCatching { CachedSource.copyFrom(ctx, uri) }.getOrNull()?.let { g.files.send(it) } }
        }
        if (uris.isNotEmpty()) Toast.makeText(ctx, "Sending to your Mac…", Toast.LENGTH_SHORT).show()
    }

    val wallpaper by g.macWallpaper.collectAsStateWithLifecycle()
    TabPage(title = "Xync", showTitle = false, glow = macGlowColor(wallpaper, status is ConnStatus.Connected)) {
        MacHero(status, paused, paired?.name ?: "Your Mac", wallpaper, onRetry = { XyncService.reconnect(ctx) }, onPair = { onOpen(Screen.Pair) })

        Spacer(Modifier.height(32.dp))
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) { // same height, even if a label wraps
            ActionCard(Icons.Rounded.UploadFile, Brand.Light, "Send files", "Photos, videos, docs", Modifier.weight(1f).fillMaxHeight()) {
                pickFiles.launch(arrayOf("*/*"))
            }
            ActionCard(Icons.Rounded.ContentPasteGo, FeatureColors.Clipboard, "Send clipboard", "Paste it on your Mac", Modifier.weight(1f).fillMaxHeight()) {
                val r = g.clipboard.sendLocal(readClipboardText(ctx))
                com.theadidev.xync.clipboard.ClipboardReaderActivity.toast(ctx, r)
            }
        }

        val left = setupStepsLeft(ctx)
        if (left > 0) {
            Spacer(Modifier.height(12.dp))
            SetupBanner(setupStepsTotal(ctx) - left, setupStepsTotal(ctx), onPermissions)
        }

        SectionTitle("On your Mac")
        Panel {
            FeatureRow(Icons.Rounded.Notifications, FeatureColors.Notifications, "Notifications", onOff(notifAccess)) { sheet = Sheet.Notifications }
            RowDivider()
            FeatureRow(Icons.Rounded.ChatBubble, FeatureColors.Messages, "Texts & calls", onOff(Actions.missingSmsCall(ctx).isEmpty())) { sheet = Sheet.Messages }
            RowDivider()
            FeatureRow(Icons.Rounded.ContentPaste, FeatureColors.Clipboard, "Clipboard", onOff(clipOn)) { sheet = Sheet.Clipboard }
            RowDivider()
            val active = transfers.firstOrNull { !it.finished }
            FeatureRow(Icons.Rounded.Folder, FeatureColors.Files, "Files & photos",
                active?.let { TileState("${if (it.outgoing) "Sending" else "Receiving"} ${(it.progress * 100).toInt()}%", busy = true) } ?: TileState("Send & browse")) { sheet = Sheet.Files }
            RowDivider()
            FeatureRow(Icons.Rounded.ScreenShare, FeatureColors.Mirror, "Screen mirroring", TileState("Start it from Xync on your Mac")) { sheet = Sheet.Mirror }
        }

        if (transfers.isNotEmpty()) {
            Row(verticalAlignment = Alignment.Bottom) {
                SectionTitle("Recent transfers", Modifier.weight(1f))
                LinkButton("See all", Modifier.padding(end = 8.dp)) { sheet = Sheet.Files }
            }
            TransferList(transfers, 3) { g.files.cancel(it) }
        }
    }

    sheet?.let { s ->
        XSheet(onDismiss = { sheet = null }) {
            when (s) {
                Sheet.Notifications -> NotificationsSheet()
                Sheet.Messages -> MessagesSheet()
                Sheet.Clipboard -> ClipboardSheet()
                Sheet.Files -> FilesSheet(transfers, onSend = { pickFiles.launch(arrayOf("*/*")) }, onPermissions = { sheet = null; onPermissions() })
                Sheet.Mirror -> MirrorSheet()
            }
        }
    }
}

private data class StatusLook(val dot: Color, val title: String, val text: String, val busy: Boolean)

/** The Mac itself, its name and whether it's connected; with what to do when it isn't. */
@Composable
private fun MacHero(status: ConnStatus, paused: Boolean, macName: String, wallpaper: ImageBitmap?, onRetry: () -> Unit, onPair: () -> Unit) {
    val look = when (status) {
        is ConnStatus.Connected -> StatusLook(StatusGreen, "Connected", "", false)
        is ConnStatus.Connecting -> StatusLook(StatusAmber, "Connecting…", "", true)
        is ConnStatus.Searching -> StatusLook(StatusAmber, "Looking for your Mac", "Make sure the Mac is awake, Xync is open on it, and you're on the same Wi-Fi.", true)
        is ConnStatus.Pairing -> StatusLook(StatusAmber, "Pairing…", "Check the number on both screens.", true)
        ConnStatus.NotPaired -> StatusLook(Color.Gray, "Not connected", "Connect to your Mac to get started.", false)
        is ConnStatus.VersionMismatch -> StatusLook(StatusRed, "Update needed", "Xync on the Mac and on the phone don't match. Update the older one.", false)
        is ConnStatus.Rejected -> StatusLook(StatusRed, "Removed on your Mac", "To use it again, click Connect a phone on the Mac and scan its QR code.", false)
        is ConnStatus.PausedByMac -> StatusLook(Color.Gray, "Disconnected", "You disconnected this phone on your Mac.", false)
        ConnStatus.Stopped -> if (paused) StatusLook(Color.Gray, "Disconnected", "", false) else StatusLook(Color.Gray, "Starting…", "", true)
    }
    Column(Modifier.fillMaxWidth().padding(top = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        MacBook(status is ConnStatus.Connected, wallpaper)
        Spacer(Modifier.height(10.dp))
        Text(macName.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center,
            maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = 24.dp))
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusChip(look.title, look.dot, pulsing = look.busy)
            if (status is ConnStatus.Connected) StatusChip("Encrypted", icon = Icons.Rounded.Lock)
        }
        if (look.text.isNotEmpty()) {
            Text(look.text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp).padding(top = 12.dp))
        }
        val action: Pair<String, () -> Unit>? = when (status) {
            is ConnStatus.VersionMismatch, is ConnStatus.Searching -> "Try again" to onRetry
            is ConnStatus.PausedByMac -> "Reconnect" to onRetry
            ConnStatus.Stopped -> if (paused) "Reconnect" to onRetry else null
            is ConnStatus.Rejected, ConnStatus.NotPaired -> "Connect to a Mac" to onPair
            else -> null
        }
        action?.let { (label, go) -> TonalButton(label, Modifier.padding(top = 16.dp).widthIn(min = 160.dp), onClick = go) }
    }
}

/** One of the two big buttons under the Mac. */
@Composable
private fun ActionCard(icon: ImageVector, color: Color, title: String, text: String, modifier: Modifier, onClick: () -> Unit) {
    Column(modifier.card().clickable(role = Role.Button, onClick = onClick).padding(18.dp)) {
        Row(verticalAlignment = Alignment.Top) {
            IconTile(icon, color, 46.dp)
            Spacer(Modifier.weight(1f))
            Icon(Icons.Rounded.ArrowOutward, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f), modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.height(18.dp))
        Text(title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(2.dp))
        Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** "Finish setting up", with a ring for how much is done. */
@Composable
private fun SetupBanner(done: Int, total: Int, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().card().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 18.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically) {
        ProgressRing(if (total == 0) 1f else done.toFloat() / total, 46.dp, 5.dp) {
            Text("$done/$total", style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, fontFeatureSettings = "tnum"))
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("Finish setting up", style = MaterialTheme.typography.titleMedium)
            val left = total - done
            Text("$left ${if (left == 1) "step" else "steps"} left. Each one unlocks a feature.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private class TileState(val text: String, val on: Boolean? = null, val busy: Boolean = false)

private fun onOff(on: Boolean) = TileState(if (on) "On" else "Off", on)

/** A feature in the Home list: icon, name, its state under it, and a chevron. */
@Composable
private fun FeatureRow(icon: ImageVector, color: Color, title: String, state: TileState, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 68.dp).padding(start = 18.dp, end = 14.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, color, 38.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                when {
                    state.busy -> { PulsingDot(MaterialTheme.colorScheme.primary, 7.dp); Spacer(Modifier.width(6.dp)) }
                    state.on == true -> { PulsingDot(StatusGreen, 7.dp, pulsing = false); Spacer(Modifier.width(6.dp)) }
                    else -> Unit
                }
                Text(state.text, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (state.on == true || state.busy) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f) else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Icon(Icons.Rounded.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f))
    }
}

@Composable
private fun TransferList(transfers: List<TransferInfo>, max: Int, onCancel: (String) -> Unit) {
    Panel {
        transfers.take(max).forEachIndexed { i, t ->
            if (i > 0) RowDivider(70.dp)
            TransferRow(t) { onCancel(t.fileId) }
        }
    }
}

@Composable
private fun TransferRow(t: TransferInfo, onCancel: () -> Unit) {
    val failed = t.state == TransferInfo.State.FAILED
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTile(if (t.outgoing) Icons.Rounded.ArrowUpward else Icons.Rounded.ArrowDownward,
            if (failed) StatusRed else if (t.outgoing) Brand.Light else StatusGreen, 36.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(t.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
            Text(
                "${Actions.humanSize(t.size)} · " + when (t.state) {
                    TransferInfo.State.WAITING -> "Waiting for Mac"
                    TransferInfo.State.ACTIVE -> "${(t.progress * 100).toInt()}%"
                    TransferInfo.State.VERIFYING -> "Checking…"
                    TransferInfo.State.DONE -> if (t.outgoing) "Sent to Mac" else "Saved"
                    TransferInfo.State.FAILED -> t.error ?: "Failed"
                    TransferInfo.State.CANCELLED -> "Cancelled"
                },
                style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (failed) StatusRed else muted,
            )
            if (!t.finished) ProgressLine(t.progress, Modifier.padding(top = 8.dp))
        }
        if (!t.finished) {
            Box(Modifier.padding(start = 8.dp).size(44.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onCancel), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.Close, "Cancel", tint = muted, modifier = Modifier.size(20.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- feature sheets

@Composable
private fun SheetHeader(icon: ImageVector, color: Color, title: String, text: String, on: Boolean? = null) {
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(150.dp, 100.dp)) { // the icon's colour, softly spilling around it
                drawCircle(Brush.radialGradient(listOf(color.copy(alpha = 0.32f), Color.Transparent), center, size.height / 2), size.height / 2, center)
            }
            IconTile(icon, color, 64.dp)
        }
        Spacer(Modifier.height(4.dp))
        Text(title, style = MaterialTheme.typography.headlineSmall)
        if (on != null) {
            Spacer(Modifier.height(8.dp))
            StatusChip(if (on) "On" else "Off", if (on) StatusGreen else Color.Gray)
        }
        Spacer(Modifier.height(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Hint(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
}

// Each sheet holds only its own feature's controls. Access is granted on the Permissions tab; a sheet only offers
// "Turn on" while its feature is off. App-wide things (Quick Settings tiles, VPN address) are in Settings.

@Composable
private fun NotificationsSheet() {
    val ctx = LocalContext.current
    val granted by ctx.graph.notifications.accessGranted.collectAsStateWithLifecycle()
    SheetHeader(Icons.Rounded.Notifications, FeatureColors.Notifications, "Notifications",
        "Your phone's notifications pop up on your Mac. Reply to messages or clear them there; they go away on both.", on = granted)
    if (granted) {
        Hint("To hide an app's notifications on the Mac: Xync on the Mac → Notifications, then switch the app off.")
        LinkButton("Send a test notification") { TestNotification.post(ctx) }
    } else {
        PrimaryButton("Turn on") { Actions.openNotificationAccess(ctx) }
        Hint("On the next screen, switch on Xync.")
    }
}

@Composable
private fun MessagesSheet() {
    val ctx = LocalContext.current
    var missing by remember { mutableStateOf(Actions.missingSmsCall(ctx)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        missing = Actions.missingSmsCall(ctx); ctx.graph.startPermissionedWatchers()
    }
    SheetHeader(Icons.Rounded.ChatBubble, FeatureColors.Messages, "Texts & calls",
        "Read and send text messages on your Mac, and answer or make calls from it.", on = missing.isEmpty())
    if (missing.isNotEmpty()) PrimaryButton("Turn on") { launcher.launch(missing.toTypedArray()) }
    Hint("Call audio stays on your phone (or its earbuds); Macs can't take over a phone call's sound. RCS chats can't be read by apps, but their notifications still show up.")
}

@Composable
private fun ClipboardSheet() {
    val ctx = LocalContext.current
    val g = ctx.graph
    val enabled by g.clipboard.enabled.collectAsStateWithLifecycle()
    val clip by g.clipboard.last.collectAsStateWithLifecycle()
    SheetHeader(Icons.Rounded.ContentPaste, FeatureColors.Clipboard, "Clipboard",
        "Copy text on your Mac and paste it on the phone, or the other way round. Passwords are never sent.")
    Panel {
        ListRow(Icons.Rounded.ContentPaste, FeatureColors.Clipboard, "Share clipboard", "Copying on the Mac arrives here right away.") {
            XSwitch(enabled) { g.settings.clipboardEnabled = it; g.clipboard.setEnabled(it) }
        }
        clip?.takeIf { enabled }?.let { c ->
            RowDivider()
            val ago = DateUtils.getRelativeTimeSpanString(c.at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS)
            ListRow(Icons.Rounded.Schedule, FeatureColors.Status, c.text?.replace('\n', ' ')?.take(60) ?: "Last copied text",
                "${if (c.fromMac) "From Mac" else "To Mac"} · $ago")
        }
    }
    Hint("To send from the phone: Send clipboard on Home, Share → Copy to Mac, or the Quick Settings tile (Settings → Quick Settings). " +
        "Copying while Xync is open also sends. To send every time you tap Copy, choose \"Always\" under Screen mirroring → Control from your Mac.")
}

@Composable
private fun FilesSheet(transfers: List<TransferInfo>, onSend: () -> Unit, onPermissions: () -> Unit) {
    val ctx = LocalContext.current
    val g = ctx.graph
    var access by remember { mutableStateOf(Actions.allFilesAccess() && Actions.photosAccess(ctx)) }
    LifecycleResumeEffect(Unit) { access = Actions.allFilesAccess() && Actions.photosAccess(ctx); onPauseOrDispose { } }
    SheetHeader(Icons.Rounded.Folder, FeatureColors.Files, "Files & photos",
        "Send photos, videos and documents to your Mac. Files from the Mac are saved in Downloads → Xync.")
    PrimaryButton("Choose files to send", onClick = onSend)
    if (!access) {
        Row(Modifier.padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("To browse this phone's files and photos from the Mac, allow access first.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            LinkButton("Permissions", onClick = onPermissions)
        }
    }
    Hint("Tip: in Gallery or any app, tap Share → Send to Mac.")
    if (transfers.isNotEmpty()) TransferList(transfers, 6) { g.files.cancel(it) }
}

@Composable
private fun MirrorSheet() {
    SheetHeader(Icons.Rounded.ScreenShare, FeatureColors.Mirror, "Screen mirroring",
        "See and use your phone's screen on your Mac. To start, open Xync on your Mac and click Mirror Screen.")
    Text("Control from your Mac", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 8.dp, top = 4.dp))
    RemoteControlChoice()
}

/** The three remote-control modes in plain words (Screen mirroring sheet). */
@Composable
fun RemoteControlChoice() {
    val control = LocalContext.current.graph.controlAccess
    val mode by control.mode.collectAsStateWithLifecycle()
    var help by remember { mutableStateOf(false) }
    Panel {
        listOf(
            ControlAccess.Mode.WHILE_MIRRORING to ("Only while mirroring" to "Recommended. Payment apps keep working the rest of the time."),
            ControlAccess.Mode.ALWAYS to ("Always" to "Also sends text when you tap Copy. Payment apps may refuse to open."),
            ControlAccess.Mode.OFF to ("Off" to "You can watch your phone on the Mac but not tap it."),
        ).forEachIndexed { i, (m, label) ->
            if (i > 0) RowDivider(58.dp)
            Row(
                Modifier.fillMaxWidth().selectable(mode == m, role = Role.RadioButton) { control.setMode(m) }.padding(horizontal = 20.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioMark(mode == m)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(label.first, style = MaterialTheme.typography.titleSmall)
                    Text(label.second, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
    if (!control.canSwitch && mode != ControlAccess.Mode.OFF) {
        Row(Modifier.padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Xync can't switch this by itself yet.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            LinkButton("Set it up") { help = true }
        }
    }
    if (help) ControlHelpDialog { help = false }
}
