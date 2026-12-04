package com.theadidev.xync.connection

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Watches the local networks that can reach the Mac (Wi-Fi, Ethernet, VPN) and the hotspot.
 * Calls [onChange] (debounced) only when addresses/networks really change — not on signal-strength
 * updates. Also finds the [Network] a LAN address belongs to, so sockets go over Wi-Fi even when
 * Android's default network is cellular (Wi-Fi without internet, PROTOCOL.md §2.2).
 */
class NetworkMonitor(private val ctx: Context, private val onChange: (String) -> Unit) {
    private val cm = ctx.getSystemService(ConnectivityManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val links = HashMap<Network, LinkProperties>()
    private val transports = HashMap<Network, String>()
    private var signature = ""
    private var started = false
    @Volatile private var primed = false // ignore the burst of callbacks right after registering
    private var pendingWhy = ""
    private val fireRunnable = Runnable { onChange(pendingWhy) }

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val t = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                else -> null
            }
            synchronized(links) { if (t == null) transports.remove(network) else transports[network] = t }
            check()
        }

        override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
            synchronized(links) { links[network] = lp }
            check()
        }

        override fun onLost(network: Network) {
            synchronized(links) { links.remove(network); transports.remove(network) }
            check()
        }
    }

    private val tetherReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = fire("hotspot state changed")
    }

    fun start() {
        if (started) return
        started = true
        val req = NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        primed = false
        handler.postDelayed({ primed = true }, 1500)
        cm.registerNetworkCallback(req, callback)
        ContextCompat.registerReceiver(
            ctx, tetherReceiver, IntentFilter("android.net.conn.TETHER_STATE_CHANGED"), ContextCompat.RECEIVER_EXPORTED,
        )
    }

    fun stop() {
        if (!started) return
        started = false
        runCatching { cm.unregisterNetworkCallback(callback) }
        runCatching { ctx.unregisterReceiver(tetherReceiver) }
        handler.removeCallbacksAndMessages(null)
        synchronized(links) { links.clear(); transports.clear(); signature = "" } // they may be gone by the next start
    }

    private fun check() {
        val sig = synchronized(links) {
            transports.keys.mapNotNull { n ->
                val lp = links[n] ?: return@mapNotNull null
                // IPv4 only: IPv6 privacy addresses come and go on their own and don't affect reaching the Mac.
                val v4 = lp.linkAddresses.filter { it.address is Inet4Address }.map { it.toString() }.sorted()
                "${transports[n]}:${lp.interfaceName}:$v4"
            }.sorted().joinToString("|")
        }
        val changed = synchronized(links) {
            if (sig == signature) false else { signature = sig; true }
        }
        if (changed && primed) fire("network changed")
    }

    private fun fire(why: String) {
        if (!primed) return
        pendingWhy = why
        handler.removeCallbacks(fireRunnable)
        handler.postDelayed(fireRunnable, 400)
    }

    /** The Wi-Fi/Ethernet/VPN network whose subnet contains [addr], if any. */
    fun networkFor(addr: InetAddress): Network? {
        if (addr !is Inet4Address) return null
        val a = addr.address.toInt()
        synchronized(links) {
            for ((net, lp) in links) {
                if (net !in transports) continue
                for (la in lp.linkAddresses) {
                    val ip = la.address as? Inet4Address ?: continue
                    val bits = la.prefixLength
                    if (bits !in 1..32) continue
                    val mask = if (bits == 32) -1 else (-1 shl (32 - bits))
                    if ((ip.address.toInt() and mask) == (a and mask)) return net
                }
            }
        }
        return null
    }

    private fun ByteArray.toInt(): Int =
        ((this[0].toInt() and 0xff) shl 24) or ((this[1].toInt() and 0xff) shl 16) or
            ((this[2].toInt() and 0xff) shl 8) or (this[3].toInt() and 0xff)
}
