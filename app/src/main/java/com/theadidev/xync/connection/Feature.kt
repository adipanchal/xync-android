package com.theadidev.xync.connection

import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SyncSnapshot

/** A feature module (Clipboard, Notifications, Files, …) plugged into the connection. */
interface Feature {
    /** Handle a message from the Mac. Return [FeatureResult.NotMine] to let other features try. */
    fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = FeatureResult.NotMine

    /** Add this feature's state to the phone's `sync.snapshot`. */
    fun contribute(snapshot: SyncSnapshot): SyncSnapshot = snapshot

    /** The Mac's `sync.snapshot` arrived (start of every paired session). */
    fun onPeerSnapshot(snapshot: SyncSnapshot) {}

    /** An action the phone sent finished: acked ([ok]) or failed ([error]: ack error, "expired", "disconnected"). */
    fun onActionResult(msg: Msg, ok: Boolean, error: String?) {}
}

sealed interface FeatureResult {
    data object NotMine : FeatureResult
    /** Handled; [ack] is the reply for actions (null for plain messages). */
    data class Handled(val ack: Ack? = null) : FeatureResult
    /** The feature will send the ack itself later (e.g. after hashing a file, §5.2). */
    data object Deferred : FeatureResult
}
