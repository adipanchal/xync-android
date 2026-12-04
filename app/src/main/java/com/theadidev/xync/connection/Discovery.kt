package com.theadidev.xync.connection

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/** A Mac seen via Bonjour or a UDP beacon. [host] is only a hint (PROTOCOL.md §1). */
data class DiscoveredMac(
    val id: String,
    val name: String,
    val host: String,
    val port: Int,
    val version: Int,
    val via: String,
    val lastSeen: Long = SystemClock.elapsedRealtime(),
) {
    val address get() = HostPort(host, port)
    fun ageMs() = SystemClock.elapsedRealtime() - lastSeen
}

/**
 * Discovery (PROTOCOL.md §2.2): NsdManager for `_xync._tcp` and the UDP beacon on port 52101.
 * Holds a MulticastLock while running so broadcasts arrive with the screen off.
 */
class Discovery(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val onSeen: (DiscoveredMac) -> Unit,
) {
    companion object {
        const val SERVICE_TYPE = "_xync._tcp"
        const val BEACON_PORT = 52101
        private const val TAG = "XyncDiscovery"
    }

    private val _macs = MutableStateFlow<Map<String, DiscoveredMac>>(emptyMap())
    /** Most recent sighting per Mac deviceId. */
    val macs: StateFlow<Map<String, DiscoveredMac>> = _macs

    /** Last time each (macId, host) sent anything, to tell a moved Mac from a multi-homed one. */
    private val hostSeen = HashMap<Pair<String, String>, Long>()

    private val nsd = ctx.getSystemService(NsdManager::class.java)
    private val wifi = ctx.applicationContext.getSystemService(WifiManager::class.java)
    private var multicastLock: WifiManager.MulticastLock? = null
    private var beaconJob: Job? = null
    private var beaconSocket: DatagramSocket? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private val resolveExecutor = Executors.newSingleThreadExecutor()

    fun start() {
        if (beaconJob != null) return
        multicastLock = wifi.createMulticastLock("xync-discovery").apply { setReferenceCounted(false); acquire() }
        beaconJob = scope.launch(Dispatchers.IO) { beaconLoop() }
        startNsd()
    }

    fun stop() {
        stopNsd()
        beaconJob?.cancel(); beaconJob = null
        beaconSocket?.close(); beaconSocket = null
        multicastLock?.let { if (it.isHeld) it.release() }; multicastLock = null
    }

    /** After a network change: NSD has to be restarted to search the new network. */
    fun restartNsd() {
        stopNsd()
        startNsd()
    }

    @Synchronized
    fun lastSeenFrom(macId: String, host: String): Long? = hostSeen[macId to host]

    @Synchronized
    private fun record(mac: DiscoveredMac) {
        hostSeen[mac.id to mac.host] = mac.lastSeen
        _macs.value = _macs.value + (mac.id to mac)
    }

    private fun seen(mac: DiscoveredMac) {
        record(mac)
        onSeen(mac)
    }

    // ------------------------------------------------------------------ UDP beacon

    private fun CoroutineScope.beaconLoop() {
        while (isActive) {
            try {
                DatagramSocket(null).use { sock ->
                    beaconSocket = sock
                    sock.reuseAddress = true
                    sock.broadcast = true
                    sock.bind(InetSocketAddress(BEACON_PORT))
                    val buf = ByteArray(2048)
                    while (true) {
                        val pkt = DatagramPacket(buf, buf.size)
                        sock.receive(pkt)
                        parseBeacon(String(pkt.data, 0, pkt.length, Charsets.UTF_8), pkt.address.hostAddress ?: continue)
                            ?.let(::seen)
                    }
                }
            } catch (e: Exception) {
                if (!isActive) return
                Log.w(TAG, "beacon socket: ${e.message}; retrying")
                Thread.sleep(2000)
            }
        }
    }

    private fun parseBeacon(text: String, host: String): DiscoveredMac? = try {
        val o = Json.parseToJsonElement(text).jsonObject
        if (o["xync"]?.jsonPrimitive?.int != 1) null
        else DiscoveredMac(
            id = o["id"]!!.jsonPrimitive.content,
            name = o["name"]?.jsonPrimitive?.content ?: "Mac",
            host = host,
            port = o["port"]!!.jsonPrimitive.int,
            version = o["v"]!!.jsonPrimitive.int,
            via = "beacon",
        )
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------ Bonjour (NSD)

    private fun startNsd() {
        if (discoveryListener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD start failed $errorCode"); discoveryListener = null
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) = resolve(info)
            override fun onServiceLost(info: NsdServiceInfo) {}
        }
        discoveryListener = l
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { Log.w(TAG, "NSD: ${it.message}"); discoveryListener = null }
    }

    private fun stopNsd() {
        discoveryListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discoveryListener = null
    }

    private fun resolve(info: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= 34) {
            val cb = object : NsdManager.ServiceInfoCallback {
                override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
                override fun onServiceUpdated(si: NsdServiceInfo) {
                    fromNsd(si)?.let(::seen)
                    runCatching { nsd.unregisterServiceInfoCallback(this) }
                }
                override fun onServiceLost() {}
                override fun onServiceInfoCallbackUnregistered() {}
            }
            runCatching { nsd.registerServiceInfoCallback(info, resolveExecutor, cb) }
        } else {
            resolveExecutor.execute {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(si: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(si: NsdServiceInfo) {
                        fromNsd(si)?.let(::seen)
                    }
                })
            }
        }
    }

    private fun fromNsd(si: NsdServiceInfo): DiscoveredMac? {
        val id = si.attributes["id"]?.let { String(it, Charsets.UTF_8) } ?: return null
        val v = si.attributes["v"]?.let { String(it, Charsets.UTF_8).toIntOrNull() } ?: 0
        val addr = if (Build.VERSION.SDK_INT >= 34) {
            si.hostAddresses.firstOrNull { it is java.net.Inet4Address } ?: si.hostAddresses.firstOrNull()
        } else {
            @Suppress("DEPRECATION") si.host
        } ?: return null
        return DiscoveredMac(id, si.serviceName, addr.hostAddress ?: return null, si.port, v, "bonjour")
    }
}
