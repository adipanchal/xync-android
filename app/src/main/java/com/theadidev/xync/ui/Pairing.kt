package com.theadidev.xync.ui

import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.LaptopMac
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.QrCodeScanner
import androidx.compose.material.icons.rounded.ScreenShare
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.theadidev.xync.connection.XyncService
import com.theadidev.xync.connection.ConnStatus
import com.theadidev.xync.connection.HostPort
import com.theadidev.xync.connection.QrPairing
import com.theadidev.xync.graph
import kotlinx.coroutines.delay

/** First-time setup: welcome → connect to the Mac → checklist. */
@Composable
fun OnboardingScreen(startAtConnect: Boolean, onBattery: () -> Unit, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val paired by ctx.graph.pairing.paired.collectAsStateWithLifecycle()
    var step by rememberSaveable { mutableStateOf(if (startAtConnect) 1 else 0) }
    LaunchedEffect(paired) { if (paired != null && step < 2) step = 2 }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Glow(brandGlow(), Modifier.fillMaxWidth().height(560.dp), strength = if (step == 0) 1f else 0.55f)
        AnimatedContent(step, Modifier.systemBarsPadding(), label = "onboarding") { s ->
            when (s) {
                0 -> Welcome { step = 1 }
                1 -> ConnectStep(onBack = null, step = 1)
                else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
                    StepDots(2, Modifier.padding(start = 8.dp, top = 24.dp))
                    Spacer(Modifier.height(20.dp))
                    Text("You're connected", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(horizontal = 4.dp))
                    Text("Now choose what your Mac can do. You can change this any time in Permissions.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))
                    SetupChecklist(onBattery)
                    Spacer(Modifier.height(24.dp))
                    PrimaryButton("Done", onClick = onDone)
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
        PairingPrompt()
    }
}

/** Three dots showing where the user is in setup. */
@Composable
private fun StepDots(current: Int, modifier: Modifier = Modifier) {
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(3) { i ->
            Box(
                Modifier.height(6.dp).width(if (i == current) 22.dp else 6.dp).clip(RoundedCornerShape(50))
                    .background(if (i <= current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainerHighest),
            )
        }
    }
}

@Composable
private fun Welcome(onNext: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(horizontal = 28.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(64.dp))
            XyncAppIcon(100.dp, Modifier.shadow(24.dp, RoundedCornerShape(28.dp), ambientColor = Brand.Deep, spotColor = Brand.Deep))
            Spacer(Modifier.height(28.dp))
            Text("Welcome to Xync", style = MaterialTheme.typography.headlineLarge, textAlign = TextAlign.Center)
            Spacer(Modifier.height(8.dp))
            Text("Your phone and your Mac, working as one.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center)
            Spacer(Modifier.height(44.dp))
            Column(verticalArrangement = Arrangement.spacedBy(24.dp)) {
                Benefit(Icons.Rounded.Notifications, FeatureColors.Notifications, "Notifications", "See and reply to them on your Mac.")
                Benefit(Icons.Rounded.ChatBubble, FeatureColors.Messages, "Texts & calls", "Text and answer calls from your Mac.")
                Benefit(Icons.Rounded.Folder, FeatureColors.Files, "Files, photos & clipboard", "Move anything between your devices.")
                Benefit(Icons.Rounded.ScreenShare, FeatureColors.Mirror, "Screen mirroring", "Use your phone's screen on your Mac.")
            }
            Spacer(Modifier.height(32.dp))
        }
        Text("Everything goes straight from your phone to your Mac over your own network, encrypted.", textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.fillMaxWidth().padding(vertical = 16.dp))
        PrimaryButton("Continue", onClick = onNext)
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun Benefit(icon: ImageVector, color: Color, title: String, text: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconTile(icon, color, 44.dp)
        Spacer(Modifier.width(18.dp))
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Pair with a scanned QR code (§4.12), also when Xync was switched off with the tile. */
fun startQrPairing(ctx: Context, code: QrPairing) {
    if (ctx.graph.settings.paused.value) XyncService.reconnect(ctx)
    ctx.graph.connection.pairWithQr(code)
}

/** Connect to a Mac (first setup, or "Use a different Mac"): scan its QR code, or pick it from the list. */
@Composable
fun ConnectStep(onBack: (() -> Unit)?, step: Int? = null) {
    val ctx = LocalContext.current
    val conn = ctx.graph.connection
    val macs by conn.discovery.macs.collectAsStateWithLifecycle()
    val notice by conn.notice.collectAsStateWithLifecycle()
    val pairedId = ctx.graph.pairing.current?.deviceId
    var tick by remember { mutableLongStateOf(0L) }
    var seconds by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        if (ctx.graph.settings.paused.value) XyncService.reconnect(ctx) // switched off with the tile: can't find Macs while off
        conn.enterPairingMode()
        while (true) { delay(1000); tick++; seconds++ }
    }
    val visible = remember(macs, tick) { macs.values.filter { it.ageMs() < 120_000 }.sortedByDescending { it.lastSeen } }
    var manual by remember { mutableStateOf(false) }
    var scanProblem by remember { mutableStateOf<String?>(null) }
    var preparing by remember { mutableStateOf(false) }
    val scan = {
        scanProblem = null
        QrScan.start(ctx) { r ->
            preparing = r == QrScanResult.Preparing
            when (r) {
                is QrScanResult.Code -> startQrPairing(ctx, r.pairing)
                is QrScanResult.Problem -> scanProblem = r.message
                else -> Unit
            }
        }
    }
    val problem = scanProblem ?: notice

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
        if (onBack != null) {
            BackButton({ conn.cancelPairingMode(); onBack() })
        } else if (step != null) {
            StepDots(step, Modifier.padding(start = 8.dp, top = 24.dp))
        }
        Spacer(Modifier.height(16.dp))
        Text("Connect to your Mac", style = MaterialTheme.typography.headlineLarge, modifier = Modifier.padding(horizontal = 4.dp))
        Text("Scan the code on your Mac's screen. It's the quickest and safest way.", color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 6.dp))

        Spacer(Modifier.height(16.dp))
        Panel {
            Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                IconTile(Icons.Rounded.QrCodeScanner, Brand.Light, 64.dp)
                Spacer(Modifier.height(20.dp))
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    NumberedStep(1, "On your Mac, open Xync from the menu bar at the top of the screen.")
                    NumberedStep(2, "Click \"Connect a phone\". A QR code appears.")
                    NumberedStep(3, "Tap Scan QR code and point your phone at it.")
                }
                Spacer(Modifier.height(22.dp))
                PrimaryButton(if (preparing) "Getting the scanner ready…" else "Scan QR code", enabled = !preparing,
                    icon = Icons.Rounded.QrCodeScanner, onClick = scan)
            }
        }
        if (problem != null) {
            Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), verticalAlignment = Alignment.Top) {
                Icon(Icons.Rounded.ErrorOutline, null, tint = StatusRed, modifier = Modifier.padding(top = 1.dp).size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text(problem, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionTitle("Or choose your Mac", Modifier.weight(1f))
            CircularProgressIndicator(Modifier.padding(top = 20.dp, end = 16.dp).size(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, strokeWidth = 2.dp)
        }
        if (visible.isEmpty()) {
            Panel {
                Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    PulsingDot(MaterialTheme.colorScheme.primary, 12.dp)
                    Spacer(Modifier.height(8.dp))
                    Text(if (seconds < 8) "Looking for Macs…" else "No Mac found yet", style = MaterialTheme.typography.titleSmall)
                    if (seconds >= 8) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Make sure Xync is open on your Mac and both are on the same Wi-Fi (or the Mac is on this phone's hotspot).",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        } else {
            Panel {
                visible.forEachIndexed { i, m ->
                    ListRow(
                        Icons.Rounded.LaptopMac, FeatureColors.Mac, m.name,
                        if (m.id == pairedId) "Your current Mac" else "You'll compare a code",
                        onClick = { conn.pairWith(m) },
                    ) { PillButton("Connect") { conn.pairWith(m) } }
                    if (i < visible.size - 1) RowDivider()
                }
            }
        }
        LinkButton("Can't find your Mac?", Modifier.padding(start = 8.dp, top = 8.dp)) { manual = true }
        Spacer(Modifier.height(24.dp))
    }
    if (manual) ManualAddressDialog { manual = false }
}

/** A pairing QR code that came from outside the app (the camera app): ask before connecting (§4.12). */
@Composable
fun QrLinkDialog(code: QrPairing, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val current = ctx.graph.pairing.current
    XAlert(
        "Connect to ${code.name.ifBlank { "this Mac" }}?", onDismiss = onDone,
        confirm = AlertAction("Connect") { startQrPairing(ctx, code); onDone() },
        cancel = AlertAction("Cancel", onClick = onDone),
    ) {
        Text("You scanned a Xync pairing code. Connect only if it's on your own Mac's screen.")
        if (current != null && current.deviceId != code.deviceId) {
            Text("This phone will stop using ${current.name}.", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun NumberedStep(n: Int, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Box(Modifier.size(26.dp).clip(CircleShape).background(tonal(MaterialTheme.colorScheme.primary)), contentAlignment = Alignment.Center) {
            Text("$n", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        }
        Spacer(Modifier.width(14.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 3.dp))
    }
}

@Composable
private fun ManualAddressDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf("") }
    XAlert(
        "Can't find your Mac?", onDismiss,
        confirm = AlertAction("Connect", enabled = HostPort.parse(text) != null) { HostPort.parse(text)?.let { ctx.graph.connection.pairWithAddress(it) }; onDismiss() },
        cancel = AlertAction("Close", onClick = onDismiss),
    ) {
        Text("• Open Xync on the Mac and keep it running.\n• Put both on the same Wi-Fi.\n• If your Wi-Fi blocks devices from seeing each other, use this phone's hotspot for the Mac.")
        Text("Or enter the Mac's address. On the Mac, it's in System Settings → Wi-Fi → Details.", style = MaterialTheme.typography.bodySmall)
        XTextField(text, { text = it }, "192.168.1.20")
    }
}

/** The pairing code, one digit per cell, in groups of three (read out as "946 921"). */
@Composable
private fun CodeCells(code: String, modifier: Modifier = Modifier) {
    Row(modifier.semantics(mergeDescendants = true) { contentDescription = code.chunked(3).joinToString(" ") },
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        code.chunked(3).forEachIndexed { g, group ->
            if (g > 0) Spacer(Modifier.width(14.dp))
            group.forEachIndexed { i, d ->
                if (i > 0) Spacer(Modifier.width(6.dp))
                Box(Modifier.size(40.dp, 54.dp).clip(RoundedCornerShape(12.dp)).background(tonal(MaterialTheme.colorScheme.primary)), contentAlignment = Alignment.Center) {
                    Text("$d", style = MaterialTheme.typography.headlineMedium.copy(fontFeatureSettings = "tnum"), color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
}

/** The violet glow at the top of the setup screens. */
@Composable
private fun brandGlow(): Color = if (isSystemInDarkTheme()) Brand.Tint.color(0.9f) else Brand.Tint.pastel(1.3f)

/** The "same code?" question, shown wherever the app is while pairing. */
@Composable
fun PairingPrompt() {
    val conn = LocalContext.current.graph.connection
    val status by conn.status.collectAsStateWithLifecycle()
    val p = status as? ConnStatus.Pairing ?: return
    if (p.viaQr) {
        XAlert(
            "Connecting to ${p.macName}", onDismiss = {}, dismissable = false, centered = true,
            confirm = AlertAction("Cancel", onClick = conn::rejectPairing),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), color = MaterialTheme.colorScheme.primary, strokeWidth = 2.dp)
                Spacer(Modifier.width(14.dp))
                Text("Checking the QR code with your Mac…", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        return
    }
    XAlert(
        "Connect to ${p.macName}?", onDismiss = {},
        dismissable = false,
        confirm = AlertAction(if (p.localConfirmed) "Waiting…" else "Connect", enabled = !p.localConfirmed, onClick = conn::confirmPairing),
        cancel = AlertAction("Cancel", onClick = conn::rejectPairing),
    ) {
        Text("Does your Mac show this number?")
        CodeCells(p.code, Modifier.fillMaxWidth().padding(vertical = 8.dp))
        Text(
            when {
                p.localConfirmed && !p.macConfirmed -> "Now click Confirm on your Mac."
                p.macConfirmed && !p.localConfirmed -> "Your Mac is ready. Tap Connect if the numbers match."
                else -> "This makes sure you're connecting to your own Mac."
            },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
