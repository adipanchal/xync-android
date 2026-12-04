package com.theadidev.xync.mirror

import android.app.Activity
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.theadidev.xync.R
import com.theadidev.xync.graph

/**
 * Invisible activity that shows Android's screen-capture consent and starts MirrorService.
 * With [alwaysAllowed] the system answers right away, without showing the dialog.
 */
class MirrorConsentActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        opened = true
        getSystemService(NotificationManager::class.java).cancel(PROMPT_ID)
        if (savedInstanceState != null) return
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()) // whole screen
        } else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION") startActivityForResult(intent, REQUEST)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        val granted = requestCode == REQUEST && resultCode == RESULT_OK && data != null
        graph.mirror.consentResult(granted)
        if (!granted) graph.controlAccess.mirroringStopped()
        if (granted) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, MirrorService::class.java)
                    .putExtra(MirrorService.EXTRA_RESULT, resultCode)
                    .putExtra(MirrorService.EXTRA_DATA, data)
                    .putExtra(MirrorService.EXTRA_MAX_SHORT, intent.getIntExtra(MirrorService.EXTRA_MAX_SHORT, 1080))
                    .putExtra(MirrorService.EXTRA_FPS, intent.getIntExtra(MirrorService.EXTRA_FPS, 30)),
            )
        }
        finish()
    }

    companion object {
        private const val REQUEST = 7
        private const val PROMPT_ID = 4
        private const val OP_PROJECT_MEDIA = "android:project_media" // AppOpsManager.OPSTR_PROJECT_MEDIA (hidden)
        @Volatile private var opened = false

        /** One-time grant that skips the dialog, done over USB: [GRANT_COMMAND]. */
        const val GRANT_COMMAND = "adb shell appops set com.theadidev.xync PROJECT_MEDIA allow"

        fun alwaysAllowed(ctx: Context): Boolean = runCatching {
            ctx.getSystemService(AppOpsManager::class.java)
                .unsafeCheckOpNoThrow(OP_PROJECT_MEDIA, Process.myUid(), ctx.packageName) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)

        /**
         * Open the consent dialog. Starting an activity from the background works while Xync's
         * accessibility service is on; as a fallback a notification lets the user open it.
         */
        fun launch(ctx: Context, maxShort: Int, fps: Int) {
            val i = Intent(ctx, MirrorConsentActivity::class.java)
                .putExtra(MirrorService.EXTRA_MAX_SHORT, maxShort).putExtra(MirrorService.EXTRA_FPS, fps)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("mirror_prompt", "Mirroring requests", NotificationManager.IMPORTANCE_HIGH))
            fun prompt() = nm.notify(
                PROMPT_ID,
                NotificationCompat.Builder(ctx, "mirror_prompt")
                    .setSmallIcon(R.drawable.ic_stat_xync)
                    .setContentTitle("Your Mac wants to mirror this screen")
                    .setContentText("Tap to allow")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setTimeoutAfter(60_000)
                    .setContentIntent(PendingIntent.getActivity(ctx, 0, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                    .build(),
            )
            opened = false
            if (alwaysAllowed(ctx)) {
                // nothing to ask: only bring up the notification if Android didn't let the activity open
                runCatching { ctx.startActivity(i) }
                Handler(Looper.getMainLooper()).postDelayed({ if (!opened) prompt() }, 2500)
            } else {
                prompt() // first, so the activity's onCreate always removes it when it does open
                runCatching { ctx.startActivity(i) }
            }
        }
    }
}

/** MirrorPlatform backed by MirrorConsentActivity + MirrorService. */
class AndroidMirror(private val ctx: Context, private val control: com.theadidev.xync.accessibility.ControlAccess) : MirrorPlatform {
    override fun requestConsent(maxShortSide: Int, fps: Int) {
        Thread {
            control.mirroringStarting() // remote control on (also lets us open the consent screen from the background)
            MirrorConsentActivity.launch(ctx, maxShortSide, fps)
        }.start()
    }
    override fun stopCapture() = MirrorService.stop(ctx)
    override fun requestKeyframe() { MirrorService.instance?.requestKeyframe() }
}
