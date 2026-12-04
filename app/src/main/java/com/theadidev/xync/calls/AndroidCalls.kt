package com.theadidev.xync.calls

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.theadidev.xync.sms.ContactNames
import com.theadidev.xync.sms.has

private const val TAG = "XyncCalls"

/** Answer / hang up / dial through TelecomManager (works without opening a screen); mute through AudioManager. */
class AndroidCalls(private val ctx: Context) : CallControl {
    private val telecom = ctx.getSystemService(TelecomManager::class.java)
    private val audio = ctx.getSystemService(AudioManager::class.java)

    /** The same microphone switch the phone's call screen uses (MODIFY_AUDIO_SETTINGS, granted at install). */
    override fun setMuted(muted: Boolean): CallOutcome {
        audio.isMicrophoneMute = muted
        return if (audio.isMicrophoneMute == muted) CallOutcome.OK else CallOutcome.FAILED
    }

    override fun isMuted(): Boolean = audio.isMicrophoneMute

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    override fun answer(): CallOutcome {
        if (!ctx.has(Manifest.permission.ANSWER_PHONE_CALLS)) return CallOutcome.PERMISSION_DENIED
        telecom.acceptRingingCall()
        return CallOutcome.OK
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    override fun hangUp(): CallOutcome {
        if (!ctx.has(Manifest.permission.ANSWER_PHONE_CALLS)) return CallOutcome.PERMISSION_DENIED
        return if (telecom.endCall()) CallOutcome.OK else CallOutcome.FAILED
    }

    @SuppressLint("MissingPermission")
    override fun dial(number: String): CallOutcome {
        if (!ctx.has(Manifest.permission.CALL_PHONE)) return CallOutcome.PERMISSION_DENIED
        telecom.placeCall(Uri.fromParts("tel", number, null), Bundle())
        return CallOutcome.OK
    }
}

/** Translates PHONE_STATE broadcasts into CallsSync state changes. */
class PhoneStateWatcher(private val ctx: Context, private val calls: CallsSync, private val contacts: ContactNames) {
    private var registered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)?.takeIf { it.isNotBlank() }
            val state = when (intent.getStringExtra(TelephonyManager.EXTRA_STATE)) {
                TelephonyManager.EXTRA_STATE_RINGING -> "ringing"
                TelephonyManager.EXTRA_STATE_OFFHOOK -> "active"
                TelephonyManager.EXTRA_STATE_IDLE -> "ended"
                else -> return
            }
            val num = number ?: calls.current?.number ?: calls.dialedNumber
            Log.i(TAG, "call $state")
            calls.stateChanged(state, number, contacts.lookup(num))
        }
    }

    /** Mute changes from anyone (the phone's call screen too), so the Mac's mute button stays right. */
    private val muteReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            calls.mutedChanged(context.getSystemService(AudioManager::class.java).isMicrophoneMute)
        }
    }

    @Synchronized
    fun start() {
        if (registered || !ctx.has(Manifest.permission.READ_PHONE_STATE)) return
        ContextCompat.registerReceiver(ctx, receiver, IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED), ContextCompat.RECEIVER_EXPORTED)
        ContextCompat.registerReceiver(ctx, muteReceiver, IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        registered = true
    }

    @Synchronized
    fun stop() {
        if (registered) {
            runCatching { ctx.unregisterReceiver(receiver) }
            runCatching { ctx.unregisterReceiver(muteReceiver) }
        }
        registered = false
    }
}
