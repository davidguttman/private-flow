package dev.privateflow

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class StreamingUploadTest {
    private class Fake(val reply: Fake.() -> String) : AudioStream {
        val sent = ByteArrayOutputStream()
        val cancelled = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        @Volatile var completed = false
        override fun send(next: () -> ByteArray?): String = try {
            while (true) sent.write(next() ?: break)
            completed = true
            reply()
        } finally { stopped.countDown() }
        override fun cancel() = cancelled.countDown()
    }
    private val noWhole = { throw AssertionError("must not upload twice") }

    @Test fun sendsEveryByteInOrderAndReturnsTheTranscript() {
        val fake = Fake { "hello" }
        val upload = StreamingUpload(fake)
        val buffer = ByteArray(4)
        for (i in 1..3) { buffer.fill(i.toByte()); upload.append(buffer, i) } // the capture buffer is reused
        assertEquals("hello", upload.finish(6, { false }, noWhole))
        assertArrayEquals(byteArrayOf(1, 2, 2, 3, 3, 3), fake.sent.toByteArray())
    }

    @Test fun failedStreamFallsBackToOneUpload() {
        val upload = StreamingUpload(Fake { throw IOException("lost") })
        upload.append(ByteArray(8), 8)
        assertEquals("whole", upload.finish(8, { false }) { "whole" })
    }

    @Test fun mismatchedAudioIsNeverCompletedOnTheStream() {
        val fake = Fake { "wrong" }
        val upload = StreamingUpload(fake)
        upload.append(ByteArray(8), 8)
        assertEquals("whole", upload.finish(10, { false }) { "whole" })
        assertTrue(fake.stopped.await(2, TimeUnit.SECONDS)); assertFalse(fake.completed)
    }

    @Test fun abortedRecordingIsNeverCompleted() {
        val fake = Fake { "leaked" }
        val upload = StreamingUpload(fake)
        upload.append(ByteArray(8), 8)
        upload.abort(); upload.abort()
        assertTrue(fake.stopped.await(2, TimeUnit.SECONDS)); assertFalse(fake.completed)
        assertEquals(0, fake.cancelled.count)
    }

    @Test fun deadConnectionFallsBackButABusyComputerKeepsItsResult() {
        val dead = StreamingUpload(Fake { cancelled.await(5, TimeUnit.SECONDS); throw IOException("closed") }, stallMs = 50)
        dead.append(ByteArray(8), 8)
        assertEquals("whole", dead.finish(8, { false }) { "whole" })

        val tried = CountDownLatch(1)
        val slow = StreamingUpload(Fake { tried.await(5, TimeUnit.SECONDS); "slow result" }, stallMs = 50)
        slow.append(ByteArray(8), 8)
        assertEquals("slow result", slow.finish(8, { false }) { tried.countDown(); throw BridgeError(429, "busy") })
    }

    @Test fun cancelStopsWaiting() {
        val fake = Fake { cancelled.await(5, TimeUnit.SECONDS); "late" }
        val upload = StreamingUpload(fake)
        assertThrows(IOException::class.java) { upload.finish(0, { true }, noWhole) }
        assertEquals(0, fake.cancelled.count)
    }
}
