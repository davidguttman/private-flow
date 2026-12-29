package dev.privateflow

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Phone-mic stand-in while a Bluetooth headset connects (captureRanked's gap coverage). */
class GapCoverageTest {
    private val headset = InputPreference(InputIdentity(7, "AA:BB:CC:DD:EE:01"), "Headset")
    private val phone = InputPreference(InputIdentity(15, ""), "Phone microphone")

    /** Emits [chunks] bytes of [fill] per read, then zeros. */
    private class Source(val fill: Byte, chunks: List<Int>, val onRead: () -> Unit = {}) : CaptureInput {
        private val reads = ArrayDeque(chunks)
        val closed = AtomicBoolean(false)
        override fun read(buffer: ByteArray): Int {
            assertFalse("read after close", closed.get())
            onRead()
            val n = reads.removeFirstOrNull() ?: 0
            buffer.fill(fill, 0, n); return n
        }
        override fun close() { assertTrue("closed twice", closed.compareAndSet(false, true)) }
    }

    @Test fun gapAudioComesFirstThenHeadsetWithNoOverlap() {
        val gapRecorded = CountDownLatch(1)
        val bridge = Source(3, listOf(100, 100)) { }
        lateinit var headsetInput: Source
        headsetInput = Source(7, listOf(50)) { assertTrue("stand-in must be released before the headset's first read", bridge.closed.get()) }
        var done = false
        val streamed = java.io.ByteArrayOutputStream()
        val events = mutableListOf<Boolean>()
        val data = captureRanked(listOf(headset), { true },
            open = { p, _ ->
                assertEquals(headset, p)
                assertTrue("headset connect should overlap stand-in recording", gapRecorded.await(2, TimeUnit.SECONDS))
                headsetInput
            },
            stopped = { done }, cancelled = { false },
            onAudio = { b, n -> if (n > 0 && b[0] == 3.toByte()) gapRecorded.countDown(); if (n > 0 && b[0] == 7.toByte()) done = true },
            needsBridge = { it == headset }, openBridge = { bridge }, onBridge = { synchronized(events) { events.add(it) } },
            onPcm = { b, n -> streamed.write(b, 0, n) })
        assertArrayEquals("the streamed copy must equal the recording", data, streamed.toByteArray())
        val firstHeadset = data.indexOfFirst { it == 7.toByte() }
        assertTrue(firstHeadset > 0)
        assertTrue("all stand-in audio precedes headset audio", data.take(firstHeadset).all { it == 3.toByte() })
        assertTrue(data.drop(firstHeadset).all { it == 7.toByte() })
        assertEquals(50, data.size - firstHeadset)
        assertEquals(listOf(true, false), events)
        assertTrue(bridge.closed.get() && headsetInput.closed.get())
    }

    @Test fun coverageOffWaitsAndRecordsOnlyTheHeadset() {
        val headsetInput = Source(7, listOf(50))
        var done = false
        var bridgeOpened = false
        val data = captureRanked(listOf(headset, phone), { true },
            open = { p, _ -> assertEquals(headset, p); Thread.sleep(100); headsetInput },
            stopped = { done }, cancelled = { false }, onAudio = { _, n -> if (n > 0) done = true },
            needsBridge = { false }, openBridge = { bridgeOpened = true; Source(3, listOf(10)) })
        assertFalse(bridgeOpened)
        assertEquals(50, data.size); assertTrue(data.all { it == 7.toByte() })
    }

    @Test fun readyWaitsForTheHeadsetAndKeepsAllItsAudio() {
        var done = false
        var opened = false
        val ready = mutableListOf<Pair<InputPreference?, Boolean>>()
        var reads = 0
        val data = captureRanked(listOf(headset), { true }, open = { _, _ -> opened = true; Source(7, List(6) { 10 }) },
            stopped = { done }, cancelled = { false }, onAudio = { _, _ -> if (++reads == 6) done = true },
            onReady = { p, first -> assertTrue("must not chime before the microphone is live", opened); ready.add(p to first) })
        assertEquals(listOf<Pair<InputPreference?, Boolean>>(headset to true), ready)
        assertEquals("the chime must not cost any speech", 60, data.size)
    }

    @Test fun readySkipsFailedMicrophonesAndMarksLaterSwitches() {
        var done = false
        val ready = mutableListOf<Pair<InputPreference?, Boolean>>()
        captureRanked(listOf(headset, phone), { true },
            open = { p, _ -> when (p) {
                headset -> throw RouteFailure("Not ready")
                phone -> { var reads = 0; Source(7, listOf(20)) { if (++reads > 1) throw RouteFailure("Lost") } }
                else -> Source(5, listOf(20))
            } },
            stopped = { done }, cancelled = { false }, onAudio = { b, _ -> if (b[0] == 5.toByte()) done = true },
            onReady = { p, first -> ready.add(p to first) })
        assertEquals(listOf(phone to true, null to false), ready)
    }

    @Test fun soundsAreUnclippedAndLoopWithoutClicks() {
        for ((pcm, range) in listOf(HeadsetTones.connecting() to 5000..20000, HeadsetTones.ready() to 5000..20000)) {
            val peak = pcm.maxOf { kotlin.math.abs(it.toInt()) }
            assertTrue("peak $peak", peak in range)
            assertEquals(0, pcm.first().toInt()); assertEquals(0, pcm.last().toInt())
        }
    }

    @Test fun headsetFailureKeepsGapAudioAndFallsBack() {
        val gapRecorded = CountDownLatch(1)
        val bridge = Source(3, listOf(80))
        val phoneInput = Source(7, listOf(20))
        var done = false
        val opened = mutableListOf<InputPreference?>()
        val data = captureRanked(listOf(headset, phone), { true },
            open = { p, _ -> opened.add(p)
                if (p == headset) { gapRecorded.await(2, TimeUnit.SECONDS); throw RouteFailure("Preferred microphone did not become active.") }
                assertTrue(bridge.closed.get()); phoneInput },
            stopped = { done }, cancelled = { false },
            onAudio = { b, n -> if (n > 0 && b[0] == 3.toByte()) gapRecorded.countDown(); if (n > 0 && b[0] == 7.toByte()) done = true },
            needsBridge = { it == headset }, openBridge = { bridge })
        assertEquals(listOf(headset, phone), opened)
        assertEquals(100, data.size)
        assertTrue(data.take(80).all { it == 3.toByte() } && data.drop(80).all { it == 7.toByte() })
    }

    @Test fun doneWhileConnectingKeepsGapAudio() {
        val bridge = Source(3, listOf(60))
        var done = false
        val data = captureRanked(listOf(headset), { true },
            open = { _, stopped ->
                val deadline = System.currentTimeMillis() + 2000
                while (!stopped() && System.currentTimeMillis() < deadline) Thread.sleep(5)
                throw RouteFailure("Microphone acquisition stopped")
            },
            stopped = { done }, cancelled = { false },
            onAudio = { b, n -> if (n > 0 && b[0] == 3.toByte()) done = true },
            needsBridge = { true }, openBridge = { bridge })
        assertEquals(60, data.size); assertTrue(data.all { it == 3.toByte() }); assertTrue(bridge.closed.get())
    }

    @Test fun cancelWhileConnectingDiscardsEverything() {
        val bridge = Source(3, listOf(60))
        var cancel = false
        val data = captureRanked(listOf(headset), { true },
            open = { _, stopped ->
                val deadline = System.currentTimeMillis() + 2000
                while (!stopped() && System.currentTimeMillis() < deadline) Thread.sleep(5)
                throw RouteFailure("Microphone acquisition cancelled")
            },
            stopped = { false }, cancelled = { cancel },
            onAudio = { _, n -> if (n > 0) cancel = true },
            needsBridge = { true }, openBridge = { bridge })
        assertTrue(data.isEmpty()); assertTrue(bridge.closed.get())
    }

    @Test fun standInThatCannotOpenBehavesLikeBefore() {
        val headsetInput = Source(7, listOf(40))
        var done = false
        val events = mutableListOf<Boolean>()
        val data = captureRanked(listOf(headset), { true }, open = { _, _ -> headsetInput },
            stopped = { done }, cancelled = { false }, onAudio = { _, n -> if (n > 0) done = true },
            needsBridge = { true }, openBridge = { throw RouteFailure("Microphone unavailable") }, onBridge = { events.add(it) })
        assertEquals(40, data.size); assertEquals(listOf(false), events) // never started, still reports the end
    }

    @Test fun instantMicrophonesDontUseAStandIn() {
        val phoneInput = Source(7, listOf(30))
        var done = false
        var bridgeOpened = false
        val data = captureRanked(listOf(phone), { true }, open = { _, _ -> phoneInput },
            stopped = { done }, cancelled = { false }, onAudio = { _, n -> if (n > 0) done = true },
            needsBridge = { it == headset }, openBridge = { bridgeOpened = true; Source(3, listOf(10)) })
        assertEquals(30, data.size); assertFalse(bridgeOpened)
        // Automatic (null candidate) never needs a stand-in either.
        done = false
        val auto = Source(7, listOf(30))
        captureRanked(emptyList(), { true }, open = { _, _ -> auto }, stopped = { done }, cancelled = { false },
            onAudio = { _, n -> if (n > 0) done = true }, needsBridge = { true }, openBridge = { bridgeOpened = true; Source(3, listOf(10)) })
        assertFalse(bridgeOpened)
    }
}
