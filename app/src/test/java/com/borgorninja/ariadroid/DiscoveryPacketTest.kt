package com.borgorninja.ariadroid

import com.borgorninja.ariadroid.discovery.DiscoveryPacketCodec
import com.borgorninja.ariadroid.discovery.PeerRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryPacketTest {
    @Test
    fun encodeDecodeAndTtlExpiry() {
        val registry = PeerRegistry(selfDeviceId = "droid-self", peerTtlMs = 10_000L)

        // Self packet ignored
        val selfBytes = DiscoveryPacketCodec.encodeBeacon("droid-self", "MyPhone", "android", 53318)
        assertNull(registry.ingestPacket(selfBytes, "192.168.1.10", nowMs = 1000L))

        // Remote peer ingested
        val winBytes = DiscoveryPacketCodec.encodeBeacon("win-1", "DesktopPC", "windows", 53318)
        val peer = registry.ingestPacket(winBytes, "192.168.1.20", nowMs = 1000L)
        assertNotNull(peer)
        assertEquals("DesktopPC", peer!!.name)
        assertEquals("windows", peer.platform)

        assertEquals(1, registry.pruneAndSnapshot(nowMs = 5000L).size)
        assertTrue(registry.pruneAndSnapshot(nowMs = 12_000L).isEmpty())
    }

    @Test
    fun pairedPeerSurvivesBeaconUpgrade() {
        val registry = PeerRegistry(selfDeviceId = "droid-self", peerTtlMs = 10_000L)
        registry.registerPairedPeer("192.168.1.20", 53318, "a1b2c3d4e5f60718293a4b5c6d7e8f90", "DesktopPC", nowMs = 1000L)

        val winBytes = DiscoveryPacketCodec.encodeBeacon("win-1", "DesktopPC", "windows", 53318)
        val merged = registry.ingestPacket(winBytes, "192.168.1.20", nowMs = 2000L)
        assertNotNull(merged)
        assertTrue(merged!!.paired)
        assertEquals("a1b2c3d4e5f60718293a4b5c6d7e8f90", merged.token)
    }
}
