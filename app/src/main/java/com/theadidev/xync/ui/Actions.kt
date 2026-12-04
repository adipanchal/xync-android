package com.theadidev.xync.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.theadidev.xync.R
import com.theadidev.xync.accessibility.XyncAccessibilityService
import com.theadidev.xync.clipboard.SendClipboardTileService
import com.theadidev.xync.connection.ConnectionTileService
import com.theadidev.xync.notifications.XyncNotificationListener

/** Small helpers shared by the screens: open the right system page, check permissions. */
object Actions {
    val SMS_CALL_PERMISSIONS = arrayOf(
        Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.RECEIVE_SMS,
        Manifest.permission.READ_CONTACTS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_CALL_LOG,
        Manifest.permission.WRITE_CALL_LOG,
        Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.CALL_PHONE,
    )

    fun missingSmsCall(ctx: Context) = SMS_CALL_PERMISSIONS.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }

    /** Photos and videos for the Mac's Photos page (§6.12); ACCESS_MEDIA_LOCATION keeps the location in copied originals. */
    val PHOTO_PERMISSIONS: Array<String> get() = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.ACCESS_MEDIA_LOCATION)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.ACCESS_MEDIA_LOCATION)
    }

    private fun granted(ctx: Context, p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED

    /** Full access to photos and videos (not just a few the user picked). */
    fun photosAccess(ctx: Context) = when {
        Build.VERSION.SDK_INT >= 33 -> granted(ctx, Manifest.permission.READ_MEDIA_IMAGES) && granted(ctx, Manifest.permission.READ_MEDIA_VIDEO)
        else -> granted(ctx, Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    /** The user allowed only some photos (Android 14+ "Select photos"). */
    fun photosLimited(ctx: Context) = !photosAccess(ctx) && Build.VERSION.SDK_INT >= 34 && granted(ctx, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)

    fun hasPostNotifications(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun notificationAccess(ctx: Context) = XyncNotificationListener.isEnabled(ctx)

    private fun start(ctx: Context, vararg intents: Intent) {
        for (i in intents) {
            try { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); return } catch (_: Exception) {}
        }
    }

    fun openNotificationAccess(ctx: Context) = start(ctx, *XyncNotificationListener.settingsIntent(ctx).toTypedArray())

    fun openAccessibility(ctx: Context) = start(
        ctx,
        Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, ComponentName(ctx, XyncAccessibilityService::class.java).flattenToString()),
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
    )

    /** "All files access" (MANAGE_EXTERNAL_STORAGE): lets the Mac browse and copy the phone's files (§6.11). */
    fun allFilesAccess() = Environment.isExternalStorageManager()

    fun openAllFilesAccess(ctx: Context) = start(
        ctx,
        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${ctx.packageName}")),
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
    )

    fun openAppSettings(ctx: Context) = start(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")))

    fun addClipboardTile(ctx: Context) = addTile(ctx, SendClipboardTileService::class.java, R.string.tile_send_clipboard, R.drawable.ic_stat_xync)

    fun addConnectionTile(ctx: Context) = addTile(ctx, ConnectionTileService::class.java, R.string.tile_connection, R.drawable.ic_tile_mac)

    private fun addTile(ctx: Context, service: Class<*>, label: Int, icon: Int) {
        if (Build.VERSION.SDK_INT < 33) return
        ctx.getSystemService(StatusBarManager::class.java).requestAddTileService(
            ComponentName(ctx, service), ctx.getString(label), Icon.createWithResource(ctx, icon), ctx.mainExecutor,
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED -> Toast.makeText(ctx, "Added to Quick Settings", Toast.LENGTH_SHORT).show()
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> Toast.makeText(ctx, "Already in Quick Settings", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun humanSize(b: Long): String = when {
        b >= 1L shl 30 -> "%.1f GB".format(b / (1L shl 30).toDouble())
        b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
        b >= 1L shl 10 -> "%d KB".format(b shr 10)
        else -> "$b B"
    }
}
