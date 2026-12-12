package com.borgorninja.ariadroid

import com.borgorninja.ariadroid.pairing.QrPairingManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrPairingUriTest {
    @Test
    fun buildAndParseRoundTrip() {
        val token = "0123456789abcdef0123456789abcdef"
        val uri = QrPairingManager.buildPairingUri(
            host = "192.168.1.25",
            port = 53318,
            token = token,
            name = "Pixel 9 Pro",
            v = 1,
        )
        assertTrue(uri.startsWith("ariashare://pair?"))

        val parsed = QrPairingManager.parsePairingUri(uri)
        assertEquals("192.168.1.25", parsed.host)
        assertEquals(53318, parsed.port)
        assertEquals(token, parsed.token)
        assertEquals("Pixel 9 Pro", parsed.name)
        assertEquals(1, parsed.v)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBadScheme() {
        QrPairingManager.parsePairingUri("https://pair?host=1.2.3.4&port=53318&token=0123456789abcdef0123456789abcdef&v=1")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsBadTokenLength() {
        QrPairingManager.parsePairingUri("ariashare://pair?host=1.2.3.4&port=53318&token=abc&v=1")
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnsupportedVersion() {
        QrPairingManager.parsePairingUri("ariashare://pair?host=1.2.3.4&port=53318&token=0123456789abcdef0123456789abcdef&v=9")
    }
}
