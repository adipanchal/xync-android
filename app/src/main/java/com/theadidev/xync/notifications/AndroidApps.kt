package com.theadidev.xync.notifications

import android.content.Context
import android.content.Intent
import java.text.Collator

/** Installed apps with a launcher icon, for the Mac's per-app notification switches (PROTOCOL.md §6.4). */
class AndroidApps(private val ctx: Context) : AppSource {
    private val extract = NotificationExtract(ctx)

    override fun list(): List<Pair<String, String>> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val byName = compareBy(Collator.getInstance()) { app: Pair<String, String> -> app.second }
        return ctx.packageManager.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.packageName }.distinct().filter { it != ctx.packageName }
            .map { it to extract.appName(it) } // the same name its notifications carry
            .sortedWith(byName)
    }

    override fun icon(packageName: String): String? = extract.appIcon(packageName)
}
