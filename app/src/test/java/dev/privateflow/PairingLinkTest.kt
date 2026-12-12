package dev.privateflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PairingLinkTest {
    @Test fun parsesBridgeLink() {
        // Exactly what bridge/server.py pairing_link() emits.
        val link = PairingLink.parse("privateflow://pair?url=http%3A%2F%2F100.64.1.2%3A8767&code=ab12cd34")
        assertEquals("http://100.64.1.2:8767", link.endpoint)
        assertEquals("ab12cd34", link.code)
        assertEquals("100.64.1.2:8767", link.host)
    }
    @Test fun toleratesWhitespaceCaseAndTrailingSlash() {
        val link = PairingLink.parse("  PrivateFlow://PAIR?code=AB12CD34&url=http://127.0.0.1:8768/ \n")
        assertEquals("http://127.0.0.1:8768", link.endpoint)
        assertEquals("AB12CD34", link.code)
    }
    @Test fun rejectsOtherCodes() {
        listOf("https://example.com", "hello", "", "privateflow://other?url=http://127.0.0.1:8768&code=abcd", "WIFI:S:home;T:WPA;P:x;;").forEach {
            assertThrows(it, IllegalArgumentException::class.java) { PairingLink.parse(it) }
        }
    }
    @Test fun rejectsMissingOrMalformedParts() {
        listOf(
            "privateflow://pair?url=http://127.0.0.1:8768",
            "privateflow://pair?code=abcd1234",
            "privateflow://pair?url=http://127.0.0.1:8768&code=ab",
            "privateflow://pair?url=http://127.0.0.1:8768&code=ab%20cd%3Bef",
        ).forEach { assertThrows(it, IllegalArgumentException::class.java) { PairingLink.parse(it) } }
    }
    @Test fun appliesEndpointSafetyRules() {
        // Cleartext only to Tailscale/loopback, same gate as manual entry.
        listOf("http://192.168.1.5:8767", "http://100.64.1.2.evil.com:8767", "http://100.64.1.2:8767/path").forEach { url ->
            assertThrows(url, RuntimeException::class.java) { PairingLink.parse("privateflow://pair?url=${java.net.URLEncoder.encode(url, "UTF-8")}&code=abcd1234") }
        }
    }
}
