package com.theadidev.xync.calls

import com.theadidev.xync.connection.Feature
import com.theadidev.xync.connection.FeatureResult
import com.theadidev.xync.protocol.Ack
import com.theadidev.xync.protocol.CallAction
import com.theadidev.xync.protocol.CallDial
import com.theadidev.xync.protocol.CallState
import com.theadidev.xync.protocol.CallView
import com.theadidev.xync.protocol.Msg
import com.theadidev.xync.protocol.SyncSnapshot

enum class CallOutcome { OK, NOT_FOUND, PERMISSION_DENIED, FAILED }

/** Call control on the phone (Android implementation: AndroidCalls). */
interface CallControl {
    fun answer(): CallOutcome
    fun hangUp(): CallOutcome
    fun dial(number: String): CallOutcome
    /** The phone's microphone during a call (§6.7 Mute). */
    fun setMuted(muted: Boolean): CallOutcome = CallOutcome.FAILED
    fun isMuted(): Boolean = false
}

/**
 * Calls (PROTOCOL.md §6.7). Pure JVM: forwards call state changes, includes the current call in
 * the snapshot, executes call.action / call.dial.
 */
class CallsSync(private val send: (Msg) -> Boolean, @Volatile var control: CallControl? = null) : Feature {
    @Volatile var current: CallView? = null
        private set
    /** Number the Mac asked to dial, used for the outgoing call's `active` state. */
    @Volatile var dialedNumber: String? = null
        private set
    /** The Mac muted the microphone during this call: unmute it again when the call ends. */
    private var mutedForMac = false

    /** Android telephony state changed: "ringing" | "active" | "ended". */
    @Synchronized
    fun stateChanged(state: String, number: String?, contactName: String?) {
        val prev = current
        if (state == "ended") {
            if (prev == null) return // already idle
            current = null
            dialedNumber = null
            if (mutedForMac) { mutedForMac = false; runCatching { control?.setMuted(false) } }
            send(CallState("ended", prev.number, prev.contactName))
            return
        }
        val num = number ?: prev?.number ?: dialedNumber.takeIf { state == "active" }
        val muted = if (state == "active") (prev?.muted ?: runCatching { control?.isMuted() }.getOrNull()).takeIf { it == true } else null
        val next = CallView(state, num, contactName ?: prev?.contactName, muted)
        if (next == prev) return
        current = next
        send(next.toMsg())
    }

    /** The microphone was muted / unmuted (by the Mac, or on the phone): tell the Mac while a call is active. */
    @Synchronized
    fun mutedChanged(muted: Boolean) {
        val cur = current ?: return
        if (cur.state != "active") return
        val next = cur.copy(muted = muted.takeIf { it })
        if (next == cur) return
        current = next
        send(next.toMsg())
    }

    @Synchronized
    private fun mute(c: CallControl, on: Boolean): CallOutcome {
        if (current?.state != "active") return CallOutcome.NOT_FOUND
        val r = c.setMuted(on)
        if (r == CallOutcome.OK) { mutedForMac = on; mutedChanged(on) }
        return r
    }

    private fun CallView.toMsg() = CallState(state, number, contactName, muted)

    override fun contribute(snapshot: SyncSnapshot): SyncSnapshot = snapshot.copy(call = current)

    override fun onMessage(msg: Msg, payload: ByteArray): FeatureResult = when (msg) {
        is CallAction -> FeatureResult.Handled(ack(msg.id) {
            val cur = current
            when (msg.action) {
                "answer" -> if (cur?.state == "ringing") it.answer() else CallOutcome.NOT_FOUND
                "decline" -> if (cur?.state == "ringing") it.hangUp() else CallOutcome.NOT_FOUND
                "end" -> if (cur != null) it.hangUp() else CallOutcome.NOT_FOUND
                "mute" -> mute(it, true)
                "unmute" -> mute(it, false)
                else -> CallOutcome.FAILED
            }
        })
        is CallDial -> FeatureResult.Handled(ack(msg.id) {
            dialedNumber = msg.number
            it.dial(msg.number)
        })
        else -> FeatureResult.NotMine
    }

    private fun ack(refId: String, block: (CallControl) -> CallOutcome): Ack {
        val c = control ?: return Ack(refId, false, "permission_denied")
        return when (runCatching { block(c) }.getOrDefault(CallOutcome.FAILED)) {
            CallOutcome.OK -> Ack(refId, true)
            CallOutcome.NOT_FOUND -> Ack(refId, false, "not_found")
            CallOutcome.PERMISSION_DENIED -> Ack(refId, false, "permission_denied")
            CallOutcome.FAILED -> Ack(refId, false, "failed")
        }
    }
}
