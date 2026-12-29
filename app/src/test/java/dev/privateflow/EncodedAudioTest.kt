package dev.privateflow

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class EncodedAudioTest {
    private class Fake : AudioEncoder {
        var closed = false
        private var held = 0
        override fun encode(pcm: ByteArray): ByteArray { held += pcm.size; if (held < 4) return ByteArray(0); return byteArrayOf(held.toByte()).also { held = 0 } }
        override fun finish() = if (held > 0) byteArrayOf(99) else ByteArray(0)
        override fun close() { closed = true }
    }
    private fun source(vararg sizes: Int): () -> ByteArray? { val left = ArrayDeque(sizes.toList()); return { left.removeFirstOrNull()?.let(::ByteArray) } }

    @Test fun skipsEmptyOutputAndSendsTheTailBeforeEnding() {
        val audio = EncodedAudio(source(2, 2, 3), Fake())
        assertArrayEquals(byteArrayOf(4), audio.next())
        assertArrayEquals(byteArrayOf(99), audio.next())
        assertNull(audio.next()); assertNull(audio.next())
        val exact = EncodedAudio(source(4), Fake())
        assertArrayEquals(byteArrayOf(4), exact.next()); assertNull(exact.next())
    }

    @Test fun cancellationIsNotAnEnding() {
        val fake = Fake()
        assertThrows(IOException::class.java) { EncodedAudio({ throw IOException("cancelled") }, fake).use { it.next() } }
        assertTrue(fake.closed)
    }
}
