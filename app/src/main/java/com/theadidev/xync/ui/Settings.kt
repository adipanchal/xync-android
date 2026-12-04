package com.theadidev.xync.ui

import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.VpnLock
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.LinkOff
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.DeleteOutline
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.theadidev.xync.BuildConfig
import com.theadidev.xync.connection.XyncService
import com.theadidev.xync.connection.ConnStatus
import com.theadidev.xync.connection.HostPort
import com.theadidev.xync.graph

@Composable
fun SettingsTab(onOpen: (Screen) -> Unit) {
    val ctx = LocalContext.current
    val g = ctx.graph
    val paired by g.pairing.paired.collectAsStateWithLifecycle()
    val status by g.connection.status.collectAsStateWithLifecycle()
    val paused by g.settings.paused.collectAsStateWithLifecycle()
    val wallpaper by g.macWallpaper.collectAsStateWithLifecycle()
    var confirmForget by remember { mutableStateOf(false) }
    var editAddress by remember { mutableStateOf(false) }
    val manual by g.settings.manualAddress.collectAsStateWithLifecycle()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    @Suppress("UNUSED_EXPRESSION") tick

    TabPage(title = "Settings") {
        val connected = status is ConnStatus.Connected
        // off on purpose: with the tile or here (paused), or on the Mac
        val off = paused || status is ConnStatus.PausedByMac
        Box(Modifier.fillMaxWidth().card()) {
            Glow(macGlowColor(wallpaper, connected), Modifier.matchParentSize(), center = Offset(0.5f, 0.28f), strength = 0.75f)
            Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.width(170.dp)) { MacBook(connected, wallpaper) }
                Spacer(Modifier.height(6.dp))
                Text(paired?.name ?: "No Mac connected", style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (paired != null) {
                    Spacer(Modifier.height(10.dp))
                    when {
                        connected -> StatusChip("Connected", StatusGreen)
                        off -> StatusChip("Disconnected", Color.Gray)
                        else -> StatusChip("Not connected", StatusAmber)
                    }
                    Spacer(Modifier.height(20.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (off) TonalButton("Reconnect", Modifier.weight(1f), icon = Icons.Rounded.Link, glass = true) { XyncService.reconnect(ctx) }
                        else TonalButton("Disconnect", Modifier.weight(1f), icon = Icons.Rounded.LinkOff, glass = true) { XyncService.disconnect(ctx) }
                        TonalButton("Remove", Modifier.weight(1f), icon = Icons.Rounded.DeleteOutline, glass = true, glassContent = StatusRed) { confirmForget = true }
                    }
                } else {
                    Spacer(Modifier.height(20.dp))
                    PrimaryButton("Connect a Mac") { onOpen(Screen.Pair) }
                }
            }
        }

        // Only what belongs to the app as a whole: each feature's own options are in its sheet on Home,
        // and everything Android must allow is on the Permissions tab.
        if (Build.VERSION.SDK_INT >= 33) {
            SectionTitle("Quick Settings")
            Panel {
                ListRow(Icons.Rounded.LaptopMac, FeatureColors.Mac, "Connection tile", "See and switch the connection from the top of any screen.",
                    onClick = { Actions.addConnectionTile(ctx) }) { PillButton("Add") { Actions.addConnectionTile(ctx) } }
                RowDivider()
                ListRow(Icons.Rounded.ContentPaste, FeatureColors.Clipboard, "Send clipboard tile", "Send what you copied to the Mac with one tap.",
                    onClick = { Actions.addClipboardTile(ctx) }) { PillButton("Add") { Actions.addClipboardTile(ctx) } }
            }
        }

        SectionTitle("Connection")
        Panel {
            ListRow(Icons.Rounded.VpnLock, FeatureColors.Control, "Connect over VPN", value = manual ?: "Off", onClick = { editAddress = true })
        }

        SectionTitle("About")
        AboutCard()

    }

    if (editAddress) ManualAddressDialog { editAddress = false }
    if (confirmForget) {
        XAlert(
            "Remove ${paired?.name}?", onDismiss = { confirmForget = false },
            confirm = AlertAction("Remove", destructive = true) { g.connection.forgetMac(); confirmForget = false },
            cancel = AlertAction("Cancel") { confirmForget = false },
        ) { Text("You'll need to connect again to use Xync with this Mac.") }
    }
}

/** Xync's icon, name, version and who made it. */
@Composable
private fun AboutCard() {
    Column(Modifier.fillMaxWidth().card().padding(vertical = 24.dp, horizontal = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        XyncAppIcon(76.dp)
        Spacer(Modifier.height(14.dp))
        Text("Xync", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(2.dp))
        Text("Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(10.dp))
        Text("Made by Aditya Panchal", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A fixed Mac address, only needed when the Mac can't be found by itself (VPNs like Tailscale). */
@Composable
private fun ManualAddressDialog(onDismiss: () -> Unit) {
    val g = LocalContext.current.graph
    val manual by g.settings.manualAddress.collectAsStateWithLifecycle()
    var text by remember(manual) { mutableStateOf(manual.orEmpty()) }
    val valid = text.isBlank() || HostPort.parse(text) != null
    XAlert(
        "Connect over VPN", onDismiss,
        confirm = AlertAction("Save", enabled = valid) { g.settings.setManualAddress(text); onDismiss() },
        cancel = AlertAction("Cancel", onClick = onDismiss),
    ) {
        Text("Only needed with a VPN like Tailscale, when your phone and Mac aren't on the same Wi-Fi. Leave it empty otherwise.")
        XTextField(text, { text = it }, "mac.tailnet.ts.net")
        if (!valid) Text("That isn't a valid address.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
}
