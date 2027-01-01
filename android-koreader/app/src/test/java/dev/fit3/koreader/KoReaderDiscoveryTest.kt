package dev.fit3.koreader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KoReaderDiscoveryTest {

    @Test
    fun buildsLocal24RangeAndSkipsSelf() {
        val t = KoReaderDiscovery.buildTarget("wlan0", "192.168.43.15", 24)
        assertEquals("192.168.43", t.scanBasePrefix)
        assertEquals(253, t.hosts.size)
        assertFalse(t.hosts.contains("192.168.43.15"))
        assertTrue(t.hosts.contains("192.168.43.1"))
        assertTrue(t.hosts.contains("192.168.43.254"))
    }

    @Test
    fun capsLargeSubnetToLocal24Block() {
        val t = KoReaderDiscovery.buildTarget("wlan0", "10.20.30.40", 16)
        assertEquals("10.20.30.0/24", t.displayCidr)
        assertEquals(253, t.hosts.size)
        assertFalse(t.hosts.contains("10.20.30.40"))
    }

    @Test
    fun respectsSmallSubnetMask() {
        val t = KoReaderDiscovery.buildTarget("ap0", "192.168.1.10", 28)
        // 192.168.1.0/28 => hosts .1..14 excluding .10 => 13 hosts
        assertEquals(13, t.hosts.size)
        assertTrue(t.hosts.contains("192.168.1.1"))
        assertTrue(t.hosts.contains("192.168.1.14"))
        assertFalse(t.hosts.contains("192.168.1.10"))
        assertFalse(t.hosts.contains("192.168.1.15"))
    }

    @Test
    fun matchesKoReaderBodiesSafely() {
        assertTrue(KoReaderDiscovery.looksLikeKoReaderBody("<html><title>KOReader HTTP</title></html>"))
        assertTrue(KoReaderDiscovery.looksLikeKoReaderBody("{\"device\":{},\"event\":{},\"ui\":{}}"))
        assertFalse(KoReaderDiscovery.looksLikeKoReaderBody("<html><title>Router Login</title></html>"))
    }

    @Test
    fun ignoresCellularAndVpnInterfaces() {
        assertTrue(KoReaderDiscovery.isIgnoredInterface("tun0"))
        assertTrue(KoReaderDiscovery.isIgnoredInterface("rmnet_data0"))
        assertFalse(KoReaderDiscovery.isIgnoredInterface("wlan0"))
        assertFalse(KoReaderDiscovery.isIgnoredInterface("swlan0"))
    }
}
