package dev.privateflow

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class ConnectionsTest {
    private val tailscale = "http://100.64.1.1:8767"
    private val direct = "pear://" + "a".repeat(64)
    private val directToken = "t".repeat(43)
    private val disk = mutableMapOf("url" to tailscale, "token" to "legacy", "extra" to "preserved")
    private var writes = 0

    // As in BubblePositionTest, exercise the real keys and Editor boundary without an emulator.
    private fun open(): SharedPreferences {
        val pending = mutableMapOf<String, String?>()
        val editor = Proxy.newProxyInstance(SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putString" -> { pending[args!![0] as String] = args[1] as String?; proxy }
                "apply" -> {
                    pending.forEach { (key, value) -> if (value == null) disk.remove(key) else disk[key] = value }
                    pending.clear(); writes++; null
                }
                else -> error("Unexpected editor call: ${method.name}")
            }
        } as SharedPreferences.Editor
        return Proxy.newProxyInstance(SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java)) { _, method, _ ->
            when (method.name) {
                "getAll" -> disk.toMap()
                "edit" -> editor
                else -> error("Unexpected preferences call: ${method.name}")
            }
        } as SharedPreferences
    }

    @Test fun legacyConnectionIsActiveWithoutMigrationOrAutomaticFallback() {
        val connections = Connections.read(open())
        assertEquals(tailscale, connections.active?.endpoint)
        assertEquals("legacy", connections.active?.token)
        assertNull(connections.other)
        assertFalse(Connections.switchTo(open(), direct))
        assertEquals(0, writes)
    }

    @Test fun switchesAreAtomicAndNeverMixTokensAcrossHosts() {
        val inFlight = Connections.read(open()).active!!
        Connections.save(open(), direct, directToken)
        assertEquals(1, writes)
        assertEquals(direct, disk["url"])
        assertEquals(directToken, disk["token"])
        assertEquals(tailscale, Connections.read(open()).other?.endpoint)
        assertEquals(tailscale, inFlight.endpoint)
        assertEquals("legacy", inFlight.token)
        assertTrue(Connections.switchTo(open(), tailscale))
        assertEquals(2, writes)
        assertEquals(tailscale, disk["url"])
        assertEquals("legacy", disk["token"])
        assertTrue(Connections.switchTo(open(), direct))
        assertEquals(direct, disk["url"])
        assertEquals(directToken, disk["token"])
        assertEquals("preserved", disk["extra"])
    }

    @Test fun directFirstThenRepairEachTransportReplacesOnlyThatTransport() {
        disk.clear()
        Connections.save(open(), direct, directToken)
        assertNull(Connections.read(open()).other)
        Connections.save(open(), tailscale, "second")
        Connections.save(open(), tailscale, "third")
        val newKey = "pear://" + "b".repeat(64)
        Connections.save(open(), newKey, "f".repeat(43))
        assertEquals(newKey, disk["url"])
        assertEquals("f".repeat(43), disk["token"])
        assertTrue(Connections.switchTo(open(), tailscale))
        assertEquals("third", disk["token"])
        assertFalse(Connections.switchTo(open(), direct)) // stale button must not switch to another key
        assertFalse(disk.containsValue(directToken))
        assertFalse(disk.containsValue("second"))
    }

    @Test fun invalidDirectReplyCannotOverwriteAPairing() {
        Connections.save(open(), direct, directToken)
        val before = disk.toMap()
        for (bad in listOf("", "not-a-token", " ".repeat(43), directToken + "x")) {
            assertThrows(IllegalArgumentException::class.java) { Connections.save(open(), direct, bad) }
            assertEquals(before, disk)
        }
    }

    @Test fun aLatePairingReplyCannotUndoAnExplicitSwitch() {
        Connections.save(open(), direct, directToken)
        val beforePairing = open().all
        assertTrue(Connections.switchTo(open(), tailscale))
        assertThrows(IllegalStateException::class.java) {
            Connections.save(open(), direct, "f".repeat(43), beforePairing)
        }
        assertEquals(tailscale, disk["url"])
        assertEquals("legacy", disk["token"])
        assertEquals(directToken, Connections.read(open()).other?.token)
    }

    @Test fun partialCredentialsAreNeverOffered() {
        disk.remove("token")
        Connections.save(open(), direct, directToken)
        assertNull(Connections.read(open()).other)
        assertFalse(Connections.switchTo(open(), tailscale))
    }
}
