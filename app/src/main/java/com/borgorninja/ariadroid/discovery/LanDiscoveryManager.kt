package com.borgorninja.ariadroid.discovery

import android.content.Context
import android.net.wifi.WifiManager
import com.borgorninja.ariadroid.model.DiscoveredPeer
import com.borgorninja.ariadroid.model.ProtocolConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

object DiscoveryPacketCodec {
    fun encodeBeacon(
        deviceId: String,
        name: String,
        platform: String = "android",
        port: Int = ProtocolConstants.DEFAULT_HTTP_PORT,
        v: Int = ProtocolConstants.PROTOCOL_VERSION,
    ): ByteArray {
        val obj = JSONObject()
        obj.put("device_id", deviceId)
        obj.put("name", name)
        obj.put("platform", platform)
        obj.put("port", port)
        obj.put("v", v)
        return obj.toString().toByteArray(Charsets.UTF_8)
    }

    fun decodeBeacon(
        data: ByteArray,
        senderIp: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DiscoveredPeer? {
        return try {
            val obj = JSONObject(String(data, Charsets.UTF_8))
            val deviceId = obj.optString("device_id", "").trim()
            val name = obj.optString("name", "").trim()
            val platform = obj.optString("platform", "unknown").trim()
            val port = obj.optInt("port", 0)
            val v = obj.optInt("v", 0)
            if (deviceId.isEmpty() || name.isEmpty() || port !in 1..65535 || v != ProtocolConstants.PROTOCOL_VERSION) {
                return null
            }
            DiscoveredPeer(
                deviceId = deviceId,
                name = name,
                platform = platform,
                host = senderIp,
                port = port,
                v = v,
                lastSeenMs = nowMs,
            )
        } catch (_: Exception) {
            null
        }
    }
}

class PeerRegistry(
    private val selfDeviceId: String,
    private val peerTtlMs: Long = 10_000L,
) {
    private val peers = ConcurrentHashMap<String, DiscoveredPeer>()
    private val pairedTokens = ConcurrentHashMap<String, String>()

    fun registerPairedPeer(
        host: String,
        port: Int,
        token: String,
        name: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DiscoveredPeer {
        val endpointKey = "$host:$port"
        pairedTokens[endpointKey] = token
        val key = "paired:$endpointKey"
        val peer = DiscoveredPeer(
            deviceId = key,
            name = name,
            platform = "paired",
            host = host,
            port = port,
            v = ProtocolConstants.PROTOCOL_VERSION,
            lastSeenMs = nowMs,
            token = token,
            paired = true,
        )
        var updatedExisting = false
        for ((existingKey, existing) in peers.entries) {
            if (existing.host == host && existing.port == port) {
                peers[existingKey] = existing.copy(token = token, paired = true, lastSeenMs = nowMs)
                updatedExisting = true
            }
        }
        if (!updatedExisting) {
            peers[key] = peer
        }
        return peer
    }

    fun ingestPacket(
        data: ByteArray,
        senderIp: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DiscoveredPeer? {
        val decoded = DiscoveryPacketCodec.decodeBeacon(data, senderIp, nowMs) ?: return null
        if (decoded.deviceId == selfDeviceId) return null

        val endpointKey = "${decoded.host}:${decoded.port}"
        val knownToken = pairedTokens[endpointKey]
            ?: peers[decoded.deviceId]?.takeIf { it.paired }?.token.orEmpty()

        val peer = if (knownToken.isNotEmpty()) {
            peers.remove("paired:$endpointKey")
            decoded.copy(token = knownToken, paired = true)
        } else {
            decoded
        }
        peers[decoded.deviceId] = peer
        return peer
    }

    fun pruneAndSnapshot(nowMs: Long = System.currentTimeMillis()): List<DiscoveredPeer> {
        val expiredKeys = peers.entries
            .filter { !it.value.paired && (nowMs - it.value.lastSeenMs) > peerTtlMs }
            .map { it.key }
        expiredKeys.forEach { peers.remove(it) }
        return peers.values.sortedWith(
            compareByDescending<DiscoveredPeer> { it.paired }
                .thenBy { it.name.lowercase() }
                .thenBy { it.host }
        )
    }
}

class LanDiscoveryManager(
    private val context: Context,
    private val deviceId: String,
    @Volatile var deviceName: String,
    @Volatile var httpPort: Int = ProtocolConstants.DEFAULT_HTTP_PORT,
    private val discoveryPort: Int = ProtocolConstants.DEFAULT_DISCOVERY_PORT,
    private val broadcastIntervalMs: Long = 2_000L,
    private val peerTtlMs: Long = 10_000L,
) {
    private val registry = PeerRegistry(deviceId, peerTtlMs)
    private val _peers = MutableStateFlow<List<DiscoveredPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredPeer>> = _peers.asStateFlow()

    private var socket: DatagramSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var jobs: List<Job> = emptyList()

    fun registerPairedPeer(host: String, port: Int, token: String, name: String) {
        registry.registerPairedPeer(host, port, token, name)
        _peers.value = registry.pruneAndSnapshot()
    }

    fun start(scope: CoroutineScope) {
        if (socket != null) return
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifi?.createMulticastLock("AriaDroidDiscovery")?.apply {
            setReferenceCounted(false)
            acquire()
        }

        val sock = DatagramSocket(null).apply {
            reuseAddress = true
            broadcast = true
            soTimeout = 1500
            bind(InetSocketAddress("0.0.0.0", discoveryPort))
        }
        socket = sock

        val recvJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(4096)
            while (isActive && !sock.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val senderIp = packet.address?.hostAddress ?: continue
                    val payload = packet.data.copyOf(packet.length)
                    if (registry.ingestPacket(payload, senderIp) != null) {
                        _peers.value = registry.pruneAndSnapshot()
                    }
                } catch (_: Exception) {
                    // Socket timeout or closing
                }
            }
        }

        val sendJob = scope.launch(Dispatchers.IO) {
            while (isActive && !sock.isClosed) {
                sendBeaconOnce(sock)
                _peers.value = registry.pruneAndSnapshot()
                delay(broadcastIntervalMs)
            }
        }

        jobs = listOf(recvJob, sendJob)
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
        socket?.close()
        socket = null
        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private fun sendBeaconOnce(sock: DatagramSocket) {
        val payload = DiscoveryPacketCodec.encodeBeacon(
            deviceId = deviceId,
            name = deviceName,
            platform = "android",
            port = httpPort,
        )
        val targets = resolveBroadcastAddresses()
        for (addr in targets) {
            try {
                val pkt = DatagramPacket(payload, payload.size, addr, discoveryPort)
                sock.send(pkt)
            } catch (_: Exception) {
            }
        }
    }

    private fun resolveBroadcastAddresses(): List<InetAddress> {
        val result = linkedSetOf<InetAddress>()
        try {
            result.add(InetAddress.getByName("255.255.255.255"))
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return result.toList()
            for (iface in interfaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (ifaceAddr in iface.interfaceAddresses) {
                    val bcast = ifaceAddr.broadcast
                    if (bcast is Inet4Address) {
                        result.add(bcast)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result.toList()
    }

    companion object {
        fun getLocalLanIp(): String {
            return try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces.hasMoreElements()) {
                    val iface = interfaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress ?: continue
                        }
                    }
                }
                "127.0.0.1"
            } catch (_: Exception) {
                "127.0.0.1"
            }
        }
    }
}
