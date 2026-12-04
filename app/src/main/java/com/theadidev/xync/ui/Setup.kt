package com.theadidev.xync.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BatteryChargingFull
import androidx.compose.material.icons.rounded.Bedtime
import androidx.compose.material.icons.rounded.ChatBubble
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.NotificationsActive
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.ScreenShare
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.theadidev.xync.graph
import com.theadidev.xync.mirror.MirrorConsentActivity
import kotlinx.coroutines.launch

// ---------------------------------------------------------------- battery helpers

fun isUnrestricted(ctx: Context): Boolean = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

val isSamsungDevice: Boolean get() = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

@SuppressLint("BatteryLife") // personal sideloaded app: asking for Unrestricted directly is the point
fun requestUnrestricted(ctx: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
    runCatching { ctx.startActivity(direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.onFailure { Actions.openAppSettings(ctx) }
}

/** One UI "Never auto sleeping apps" (falls back to the Battery screens). */
fun openNeverSleeping(ctx: Context) {
    val lool = "com.samsung.android.lool"
    val attempts = listOf(
        Intent().setComponent(ComponentName(lool, "com.samsung.android.sm.battery.ui.usage.CheckableAppListActivity")).putExtra("activity_type", 2),
        Intent().setComponent(ComponentName(lool, "com.samsung.android.sm.battery.ui.BatteryActivity")),
        Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS),
    )
    for (i in attempts) if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    Actions.openAppSettings(ctx)
}

// ---------------------------------------------------------------- checklist

private fun setupChecks(ctx: Context) = listOf(
    Actions.notificationAccess(ctx),
    Actions.missingSmsCall(ctx).isEmpty(),
    Actions.allFilesAccess(),
    Actions.photosAccess(ctx),
    isUnrestricted(ctx),
    Actions.hasPostNotifications(ctx),
)

/** What's still missing, for the "Finish setup" card. */
fun setupStepsLeft(ctx: Context): Int = setupChecks(ctx).count { !it }

/** How many of the setup steps are done. */
fun setupStepsTotal(ctx: Context): Int = setupChecks(ctx).size

/** Every permission Xync uses, in plain words, with one button each. */
@Composable
fun SetupChecklist(onBattery: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        tick++
        ctx.graph.startPermissionedWatchers()
    }
    var showControlHelp by remember { mutableStateOf(false) }
    var showMirrorHelp by remember { mutableStateOf(false) }
    @Suppress("UNUSED_EXPRESSION") tick // re-read the states below on every resume

    SectionTitle("Stay connected")
    Panel {
        SetupStepRow(
            Icons.Rounded.BatteryChargingFull, FeatureColors.Battery, "Keep Xync running",
            if (isSamsungDevice) "Stops Samsung from putting Xync to sleep, so it stays connected." else "Stops Android from putting Xync to sleep.",
            done = isUnrestricted(ctx), button = "Allow",
        ) { if (isSamsungDevice) onBattery() else requestUnrestricted(ctx) }
        RowDivider()
        SetupStepRow(
            Icons.Rounded.NotificationsActive, FeatureColors.Status, "Xync's own notifications",
            "Tells you when a file arrives from your Mac.",
            done = Actions.hasPostNotifications(ctx), button = "Allow",
        ) { if (Build.VERSION.SDK_INT >= 33) launcher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
    }

    SectionTitle("Features on your Mac")
    Panel {
        SetupStepRow(
            Icons.Rounded.Notifications, FeatureColors.Notifications, "Notifications",
            "See and reply to your phone's notifications from the Mac.",
            done = Actions.notificationAccess(ctx), button = "Allow",
        ) { Actions.openNotificationAccess(ctx) }
        RowDivider()
        SetupStepRow(
            Icons.Rounded.ChatBubble, FeatureColors.Messages, "Texts & calls",
            "Read and send texts, answer and make calls from the Mac.",
            done = Actions.missingSmsCall(ctx).isEmpty(), button = "Allow",
        ) { launcher.launch(Actions.missingSmsCall(ctx).toTypedArray()) }
        RowDivider()
        SetupStepRow(
            Icons.Rounded.Folder, FeatureColors.Files, "Files",
            "Browse this phone's files from the Mac and drag them back and forth.",
            done = Actions.allFilesAccess(), button = "Allow",
        ) { Actions.openAllFilesAccess(ctx) }
        RowDivider()
        SetupStepRow(
            Icons.Rounded.PhotoLibrary, FeatureColors.Photos, "Photos & videos",
            if (Actions.photosLimited(ctx)) "Your Mac sees only the photos you picked. Tap Allow and choose \"Allow all\" to show every one."
            else "See your photos and videos on the Mac and copy them over.",
            done = Actions.photosAccess(ctx), button = "Allow",
        ) { if (Actions.photosLimited(ctx)) Actions.openAppSettings(ctx) else launcher.launch(Actions.PHOTO_PERMISSIONS) }
        RowDivider()
        val control = ctx.graph.controlAccess
        SetupStepRow(
            Icons.Rounded.TouchApp, FeatureColors.Control, "Control from your Mac",
            if (control.canSwitch) "Ready. Xync turns this on only while you mirror, so payment apps keep working."
            else "Tap and swipe on the phone from your Mac while mirroring. Optional.",
            done = control.canSwitch, button = "How?",
        ) { showControlHelp = true }
        RowDivider()
        // also needs the control grant: that's what lets Xync start from the background
        val oneClick = MirrorConsentActivity.alwaysAllowed(ctx) && control.canSwitch
        SetupStepRow(
            Icons.Rounded.ScreenShare, FeatureColors.Mirror, "Mirror without asking",
            if (oneClick) "Ready. Mirror Screen on your Mac starts right away."
            else "Skip Android's question each time you mirror. Optional.",
            done = oneClick, button = "How?",
        ) { showMirrorHelp = true }
    }
    if (showControlHelp) ControlHelpDialog { showControlHelp = false }
    if (showMirrorHelp) MirrorHelpDialog { showMirrorHelp = false }
}

@Composable
private fun MirrorHelpDialog(onDismiss: () -> Unit) {
    XAlert("Mirror without asking", onDismiss, confirm = AlertAction("OK", onClick = onDismiss)) {
        Text("Android asks before every screen share. A one-time step with a computer lets Xync skip the question and start while it's in the background:")
        CommandText(MirrorConsentActivity.GRANT_COMMAND)
        CommandText("adb shell pm grant com.theadidev.xync android.permission.WRITE_SECURE_SETTINGS")
        Text("Your paired Mac can then see this screen at any time. A notification shows while it does.")
        Text("To undo it, run the first command with \"default\" instead of \"allow\".", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun ControlHelpDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    XAlert(
        "Control from your Mac", onDismiss,
        confirm = AlertAction("OK", onClick = onDismiss),
        cancel = AlertAction("Turn on by hand") { Actions.openAccessibility(ctx); onDismiss() },
    ) {
        Text("To tap and swipe from your Mac, Android needs Xync's \"Accessibility\" permission while you mirror.")
        Text("Payment and banking apps (GPay, PhonePe…) don't open while that permission is on, so Xync can switch it on only while you mirror and off right after. That needs a one-time step with a computer:")
        CommandText("adb shell pm grant com.theadidev.xync android.permission.WRITE_SECURE_SETTINGS")
        Text("Without it, you can turn it on by hand before mirroring (and off afterwards).", style = MaterialTheme.typography.bodySmall)
    }
}

// ---------------------------------------------------------------- Samsung screen

@Composable
fun BatteryScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    @Suppress("UNUSED_EXPRESSION") tick
    TabPage("Keep Xync running", onBack = onBack, bottomSpace = 24.dp) {
        Text(
            "Samsung phones put apps to sleep to save battery. Xync then loses the connection to your Mac until you open it again. Two quick settings fix that.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp),
        )
        Spacer(Modifier.height(20.dp))
        Panel {
            SetupStepRow(Icons.Rounded.BatteryChargingFull, FeatureColors.Battery, "Battery: Unrestricted", "Tap Allow on the next screen.", isUnrestricted(ctx), "Allow") { requestUnrestricted(ctx) }
            RowDivider()
            SetupStepRow(
                Icons.Rounded.Bedtime, FeatureColors.Control, "Never auto sleeping apps",
                "On the next screen tap + (top right), choose Xync, then Add.", false, "Open",
            ) { openNeverSleeping(ctx) }
        }
        Spacer(Modifier.height(32.dp))
        PrimaryButton("Done", onClick = onBack)
    }
}

/** The Permissions tab: progress on top, then every step. */
@Composable
fun PermissionsTab(onBattery: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    @Suppress("UNUSED_EXPRESSION") tick
    val total = setupStepsTotal(ctx)
    val done = total - setupStepsLeft(ctx)
    TabPage(
        title = "Permissions",
        subtitle = if (done == total) "Everything is set up." else "$done of $total ready. Each step unlocks something on your Mac, and you can skip any of them.",
    ) {
        SetupChecklist(onBattery)
        LinkButton("Open Android's app settings for Xync", Modifier.padding(start = 8.dp, top = 12.dp)) { Actions.openAppSettings(ctx) }
    }
}
