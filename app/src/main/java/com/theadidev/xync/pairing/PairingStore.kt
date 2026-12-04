package com.theadidev.xync.pairing

import android.content.SharedPreferences
import com.theadidev.xync.protocol.Hello
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class PairedMac(val deviceId: String, val identityPub: String, val name: String)

/** The one paired Mac (PROTOCOL.md §4.8: the phone keeps exactly one). */
class PairingStore(private val prefs: SharedPreferences) {
    private val _paired = MutableStateFlow(load())
    val paired: StateFlow<PairedMac?> = _paired

    val current: PairedMac? get() = _paired.value

    fun isKnown(peer: Hello): Boolean =
        current?.let { it.deviceId == peer.deviceId && it.identityPub == peer.identityPub } == true

    fun save(peer: Hello) {
        prefs.edit().putString("mac.deviceId", peer.deviceId).putString("mac.identityPub", peer.identityPub)
            .putString("mac.name", peer.name).commit()
        _paired.value = load()
    }

    fun forget() {
        prefs.edit().remove("mac.deviceId").remove("mac.identityPub").remove("mac.name").commit()
        _paired.value = null
    }

    private fun load(): PairedMac? {
        val id = prefs.getString("mac.deviceId", null) ?: return null
        val pub = prefs.getString("mac.identityPub", null) ?: return null
        return PairedMac(id, pub, prefs.getString("mac.name", null) ?: "Mac")
    }
}
