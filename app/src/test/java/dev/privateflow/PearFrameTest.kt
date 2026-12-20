package dev.privateflow

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PearFrameTest {
    @Test fun fragmentedHeaderAndPayload() {
        val frame = PearFrame()
        listOf(0, 0, 0, 3, 0, 127, 255).forEach { frame.append(byteArrayOf(it.toByte())) }
        assertArrayEquals(byteArrayOf(0, 127, -1), frame.finish())
    }

    @Test fun rejectInvalidOrIncompleteFrames() {
        for (input in listOf(
            byteArrayOf(),
            byteArrayOf(0, 0, 2),
            byteArrayOf(0, 0, 0, 0), // worker failed
            byteArrayOf(-1, -1, -1, -1),
            byteArrayOf(0x7f, 0, 0, 0),
            byteArrayOf(0, 0, 0, 2, 1),
            byteArrayOf(0, 0, 0, 1, 1, 2)
        )) {
            assertThrows(IOException::class.java) {
                PearFrame().apply { append(input) }.finish()
            }
        }
    }
}
