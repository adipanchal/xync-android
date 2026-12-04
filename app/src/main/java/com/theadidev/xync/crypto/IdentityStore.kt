package com.theadidev.xync.crypto

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

/** EncryptedSharedPreferences (Keystore-backed) holding the identity key and the paired Mac. */
object SecureStore {
    private const val FILE = "xync_secure"

    @Suppress("DEPRECATION")
    fun open(ctx: Context): SharedPreferences {
        fun create(): SharedPreferences {
            val key = MasterKey.Builder(ctx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            return EncryptedSharedPreferences.create(
                ctx, FILE, key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }
        return try {
            create()
        } catch (e: Exception) {
            // Keystore key lost (e.g. data restored onto another device): start fresh, user re-pairs.
            Log.w("Xync", "secure store unreadable, resetting", e)
            ctx.deleteSharedPreferences(FILE)
            create()
        }
    }
}

/** Long-term identity (PROTOCOL.md §4.1): deviceId + X25519 key pair, generated once. */
class IdentityStore(private val ctx: Context, private val prefs: SharedPreferences) {
    val deviceId: String
    val keyPair: X25519KeyPair

    init {
        synchronized(IdentityStore::class.java) {
            val id = prefs.getString("deviceId", null)
            val priv = prefs.getString("identityPriv", null)
            if (id != null && priv != null) {
                deviceId = id
                keyPair = X25519KeyPair.fromPrivate(unb64(priv))
            } else {
                deviceId = UUID.randomUUID().toString()
                keyPair = X25519KeyPair.generate()
                prefs.edit().putString("deviceId", deviceId).putString("identityPriv", b64(keyPair.priv)).commit()
            }
        }
    }

    /** "Aditya's M34" (Settings → About phone → Device name), else the model. 1–64 chars. */
    val name: String
        get() {
            val n = Settings.Global.getString(ctx.contentResolver, "device_name")?.trim().orEmpty()
            return (n.ifEmpty { Build.MODEL ?: "Android phone" }).take(64)
        }
}
