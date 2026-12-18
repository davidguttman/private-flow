package dev.privateflow

import java.net.URLEncoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PearPairingTest {
    private val key = "0123456789abcdef".repeat(4)
    private val code = "ab12CD34".repeat(4)
    private fun link(endpoint: String = "pear://$key", pairingCode: String = code) =
        "privateflow://pair?url=${URLEncoder.encode(endpoint, "UTF-8")}&code=$pairingCode"

    @Test fun preservesTheFullKeyButDisplaysOnlyTheFingerprint() {
        val parsed = PairingLink.parse(link())
        assertEquals("pear://$key", parsed.endpoint)
        assertEquals(code, parsed.code)
        assertEquals("01234567…89abcdef", parsed.host)
        assertEquals(parsed, PairingLink.fromInput("  pear://$key ", " $code "))
    }

    @Test fun directPairingRequiresTheExactPublicKey() {
        listOf(
            key.drop(1), key + "0", key.uppercase(), key.drop(1) + "g", "user@$key",
            "$key:8888", "$key/", "$key/path", "$key?x=1", "$key#other", "$key.example.org",
            "%30" + key.drop(1)
        ).forEach { address ->
            assertThrows(IllegalArgumentException::class.java) { Bridge.validateEndpoint("pear://$address") }
            assertThrows(IllegalArgumentException::class.java) { PairingLink.parse(link("pear://$address")) }
        }
        assertThrows(IllegalArgumentException::class.java) { PairingLink.parse(link("PEAR://$key")) }
    }

    @Test fun rejectsShortOrNonHexDirectCodesWithoutWeakeningExistingPairing() {
        listOf("abcd1234", code.drop(1), code + "1", "z".repeat(32)).forEach { badCode ->
            assertThrows(IllegalArgumentException::class.java) { PairingLink.parse(link(pairingCode = badCode)) }
            assertThrows(IllegalArgumentException::class.java) { PairingLink.fromInput("pear://$key", badCode) }
        }
        assertEquals("abcd1234", PairingLink.parse(link("http://100.64.1.1:8767/", "abcd1234")).code)
    }
}
