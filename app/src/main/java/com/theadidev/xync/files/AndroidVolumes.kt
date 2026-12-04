package com.theadidev.xync.files

import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import java.io.File

/** Mounted storage volumes (PROTOCOL.md §6.11): internal storage first, then SD cards and USB drives. */
class AndroidVolumes(private val ctx: Context) {
    fun list(): List<Volume> {
        val sm = ctx.getSystemService(StorageManager::class.java) ?: return emptyList()
        return sm.storageVolumes.mapNotNull { v ->
            val state = v.state
            if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) return@mapNotNull null
            val id = if (v.isPrimary) "primary" else v.uuid ?: return@mapNotNull null
            @Suppress("DEPRECATION")
            val dir = (if (Build.VERSION.SDK_INT >= 30) v.directory else null)
                ?: if (v.isPrimary) Environment.getExternalStorageDirectory() else File("/storage/$id")
            val label = runCatching { v.getDescription(ctx) }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: if (v.isPrimary) "Internal storage" else "Storage $id"
            val kind = when {
                v.isPrimary -> "internal"
                label.contains("usb", ignoreCase = true) -> "usb"
                v.isRemovable -> "sdcard"
                else -> "other"
            }
            Volume(id, label, kind, dir, writable = state == Environment.MEDIA_MOUNTED)
        }.sortedBy { if (it.id == "primary") 0 else 1 }
    }
}
