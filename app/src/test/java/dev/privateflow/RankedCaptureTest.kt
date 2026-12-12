package dev.privateflow

import org.junit.Assert.*
import org.junit.Test

class RankedCaptureTest {
    private val earbuds = InputPreference(InputIdentity(7, "AA:BB:CC:DD:EE:01"), "Earbuds")
    private val phone = InputPreference(InputIdentity(15, ""), "Phone microphone")
    @Test fun migrationSerializationAndOrderEditing() {
        assertEquals(listOf(earbuds), PreferenceOrder.decode(null, earbuds))
        assertTrue(PreferenceOrder.decode(null, null).isEmpty())
        val weird = earbuds.copy(label = "One\nTwo | % 🎧")
        assertEquals(listOf(weird, phone), PreferenceOrder.decode(PreferenceOrder.encode(listOf(weird, phone))))
        assertTrue(PreferenceOrder.decode("", earbuds).isEmpty()) // New empty list overrides legacy explicit.
        assertEquals(listOf(phone, earbuds), PreferenceOrder.move(listOf(earbuds, phone), 1, -1))
        assertEquals(listOf(earbuds, phone), PreferenceOrder.move(listOf(earbuds, phone), 0, -1))
        assertEquals(listOf(phone), PreferenceOrder.remove(listOf(earbuds, phone), earbuds.identity))
        assertEquals(listOf(earbuds), PreferenceOrder.add(listOf(earbuds), earbuds))
        assertTrue(PreferenceOrder.decode("damaged").isEmpty())
    }
    private class FakeInput(private val reads: ArrayDeque<Int>, val fail: Boolean = false) : CaptureInput {
        var closed = false
        override fun read(buffer: ByteArray): Int {
            if (reads.isEmpty() && fail) throw RouteFailure("Route lost")
            val n = if (reads.isEmpty()) 0 else reads.removeFirst()
            buffer.fill(7, 0, n)
            return n
        }
        override fun close() { assertFalse(closed); closed = true }
    }
    @Test fun missingEarbudsUsesPhoneAndNeverUpgradesDuringRecording() {
        val opened = mutableListOf<InputPreference?>()
        var done = false
        val input = FakeInput(ArrayDeque(listOf(4)))
        val data = captureRanked(listOf(earbuds, phone), { it != earbuds }, { p, _ -> opened.add(p); input },
            { done }, { false }, onAudio = { _, _ -> done = true })
        assertEquals(listOf(phone), opened); assertEquals(4, data.size); assertTrue(input.closed)
    }
    @Test fun deniedOrRejectedCandidatesReachAutomaticOnce() {
        val opened = mutableListOf<InputPreference?>()
        var done = false
        val input = FakeInput(ArrayDeque(listOf(6)))
        val data = captureRanked(listOf(earbuds, phone), { it != earbuds }, { p, _ ->
            opened.add(p); if (p != null) throw RouteFailure("Rejected"); input
        }, { done }, { false }, onAudio = { _, _ -> done = true })
        assertEquals(listOf(phone, null), opened); assertEquals(6, data.size); assertTrue(input.closed)
    }
    @Test fun routeLossPreservesAudioAndReleasesBeforeNextOpen() {
        val first = FakeInput(ArrayDeque(listOf(4)), true)
        val second = FakeInput(ArrayDeque(listOf(6)))
        var done = false
        val opened = mutableListOf<InputPreference?>()
        val data = captureRanked(listOf(earbuds, phone), { true }, { p, _ ->
            opened.add(p)
            if (p == earbuds) first else { assertTrue(first.closed); second }
        }, { done }, { false }, onAudio = { _, n -> if (n == 6) done = true })
        assertEquals(listOf(earbuds, phone), opened); assertEquals(10, data.size)
        assertTrue(second.closed); assertTrue(data.all { it == 7.toByte() })
    }
    @Test fun doneDuringSwitchKeepsExistingAudioAndDoesNotOpenAutomatic() {
        var done = false
        val first = FakeInput(ArrayDeque(listOf(4)), true)
        val opened = mutableListOf<InputPreference?>()
        val data = captureRanked(listOf(earbuds, phone), { true }, { p, stopped ->
            opened.add(p)
            if (p == earbuds) first else { done = true; assertTrue(stopped()); throw RouteFailure("Stopped") }
        }, { done }, { false })
        assertEquals(4, data.size); assertEquals(listOf(earbuds, phone), opened); assertTrue(first.closed)
    }
    @Test fun cancellationDuringSwitchDiscardsAndNeverReopens() {
        var cancel = false
        val first = FakeInput(ArrayDeque(listOf(4)), true)
        val opened = mutableListOf<InputPreference?>()
        val data = captureRanked(listOf(earbuds, phone), { true }, { p, stopped ->
            opened.add(p)
            if (p == earbuds) first else { cancel = true; assertTrue(stopped()); throw RouteFailure("Cancelled") }
        }, { false }, { cancel })
        assertTrue(data.isEmpty()); assertEquals(listOf(earbuds, phone), opened); assertTrue(first.closed)
    }
    @Test fun finiteAttemptsAndStalledAutomaticPreserveEarlierAudio() {
        var clock = 0L
        val opened = mutableListOf<InputPreference?>()
        val first = FakeInput(ArrayDeque(listOf(4)), true)
        val last = FakeInput(ArrayDeque())
        val data = captureRanked(listOf(earbuds), { true }, { p, _ -> opened.add(p); if (p != null) first else last },
            { false }, { false }, now = { clock }, pause = { clock += it })
        assertEquals(listOf(earbuds, null), opened); assertEquals(4, data.size)
        assertEquals(2000L, clock); assertTrue(first.closed); assertTrue(last.closed)
    }
    @Test fun highestEligibleWinsAndReturningEarbudsWaitUntilNextDictation() {
        var earbudsAvailable = false
        val opened = mutableListOf<InputPreference?>()
        repeat(2) {
            var done = false
            val input = FakeInput(ArrayDeque(listOf(4)))
            captureRanked(listOf(earbuds, phone), { it != earbuds || earbudsAvailable },
                { p, _ -> opened.add(p); input }, { done }, { false },
                onAudio = { _, _ -> earbudsAvailable = true; done = true })
            assertTrue(input.closed)
        }
        assertEquals(listOf(phone, earbuds), opened)
    }
    @Test fun missingOrPermissionDeniedEarbudsGoDirectlyToDefault() {
        for (denied in listOf(false, true)) {
            val opened = mutableListOf<InputPreference?>()
            var done = false
            val input = FakeInput(ArrayDeque(listOf(4)))
            captureRanked(listOf(earbuds), { if (denied) throw SecurityException("Denied") else false },
                { p, _ -> opened.add(p); input }, { done }, { false }, onAudio = { _, _ -> done = true })
            assertEquals(listOf<InputPreference?>(null), opened)
            assertTrue(input.closed)
        }
    }
    @Test fun allRejectedAttemptsAreFiniteAndDeduplicated() {
        val opened = mutableListOf<InputPreference?>()
        try {
            captureRanked(listOf(earbuds, earbuds, phone), { true }, { p, _ ->
                opened.add(p); throw RouteFailure("Rejected")
            }, { false }, { false })
            fail("No microphone can capture")
        } catch (_: RouteFailure) { }
        assertEquals(listOf(earbuds, phone, null), opened)
    }
    @Test fun stopOrCancelAfterOpenClosesWithoutReadingOrOpeningAnotherInput() {
        for (cancel in listOf(false, true)) {
            var stop = false
            var closed = false
            var opens = 0
            val data = captureRanked(listOf(earbuds, phone), { true }, { _, _ ->
                opens++; stop = true
                object : CaptureInput {
                    override fun read(buffer: ByteArray): Int = error("Must not read after stop")
                    override fun close() { closed = true }
                }
            }, { stop && !cancel }, { stop && cancel })
            assertTrue(data.isEmpty()); assertTrue(closed); assertEquals(1, opens)
        }
    }
    @Test fun cancelDuringReadDoesNotRetainOrSubmitItsBuffer() {
        var cancel = false
        var closed = false
        val data = captureRanked(emptyList(), { true }, { _, _ ->
            object : CaptureInput {
                override fun read(buffer: ByteArray): Int { cancel = true; return 4 }
                override fun close() { closed = true }
            }
        }, { false }, { cancel })
        assertTrue(data.isEmpty()); assertTrue(closed)
    }
    @Test fun failedActivationReleasesLeaseBeforeAutomaticAndNetworkBoundary() {
        val events = mutableListOf<String>()
        val routing = object : CommunicationRouting {
            override var mode = 0
            override val deviceId: Int? = null
            override fun requirePermission() = Unit
            override fun request(id: Int): Boolean { events.add("request"); return true }
            override fun clear() { events.add("clear") }
        }
        val input = FakeInput(ArrayDeque(listOf(4)))
        var done = false
        captureRanked(listOf(earbuds), { true }, { pref, _ ->
            if (pref != null) {
                CommunicationLease(routing, 0, 3).use {
                    it.acquire(7)
                    throw RouteFailure("Actual route never arrived")
                }
            }
            assertEquals(0, routing.mode)
            assertEquals(listOf("request", "clear"), events)
            input
        }, { done }, { false }, onAudio = { _, _ -> done = true })
        // Returning PCM is the service's network boundary: hardware and mode are already released.
        assertTrue(input.closed); assertEquals(0, routing.mode)
    }
    @Test fun unsafeReadBufferIsNotAppendedButEarlierAudioSurvives() {
        var reads = 0
        var done = false
        var firstClosed = false
        val data = captureRanked(listOf(earbuds), { true }, { pref, _ ->
            if (pref == null) FakeInput(ArrayDeque(listOf(6))) else object : CaptureInput {
                override fun read(buffer: ByteArray): Int {
                    buffer.fill(3)
                    if (reads++ == 0) return 4
                    throw RouteFailure("Post-read actual route changed")
                }
                override fun close() { firstClosed = true }
            }
        }, { done }, { false }, onAudio = { _, n -> if (n == 6) done = true })
        assertTrue(firstClosed)
        assertArrayEquals(byteArrayOf(3, 3, 3, 3, 7, 7, 7, 7, 7, 7), data)
    }
    @Test fun stoppedBeforeStartDoesNotAcquire() {
        assertTrue(captureRanked(listOf(earbuds), { true }, { _, _ -> error("Must not open") }, { true }, { false }).isEmpty())
    }
}
