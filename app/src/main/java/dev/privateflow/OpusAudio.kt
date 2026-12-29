package dev.privateflow

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import java.io.ByteArrayOutputStream

/** Turns recorded PCM16 into [length][packet] Opus as it is made. */
internal interface AudioEncoder : AutoCloseable {
    fun encode(pcm: ByteArray): ByteArray
    /** The rest of the recording. */
    fun finish(): ByteArray
}

/** Reads PCM from [next] and returns encoded chunks, then null. Any failure is thrown, so the caller
 * falls back to sending the whole uncompressed recording. */
internal class EncodedAudio(private val next: () -> ByteArray?, private val encoder: AudioEncoder) : AutoCloseable {
    private var finished = false
    fun next(): ByteArray? {
        while (!finished) {
            val pcm = next.invoke()
            finished = pcm == null
            val encoded = if (pcm == null) encoder.finish() else encoder.encode(pcm)
            if (encoded.isNotEmpty()) return encoded
        }
        return null
    }
    override fun close() = encoder.close()

    companion object {
        /** Runs [send] with audio in the format the computer understands. */
        fun <T> use(opus: Boolean, next: () -> ByteArray?, send: (() -> ByteArray?) -> T): T =
            if (opus) EncodedAudio(next, OpusEncoder()).use { send(it::next) } else send(next)
    }
}

/** Android's own encoder (required on every supported version): 16 kHz mono, 24 kbps, about a tenth of PCM. */
internal class OpusEncoder : AudioEncoder {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
    private val info = MediaCodec.BufferInfo()
    private var samples = 0L
    private var ended = false

    init {
        try {
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 16000, 1)
            format.setInteger(MediaFormat.KEY_BIT_RATE, 24000)
            format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: Exception) { codec.release(); throw e }
    }

    override fun encode(pcm: ByteArray) = run(pcm, false)
    override fun finish() = run(ByteArray(0), true)

    private fun run(pcm: ByteArray, last: Boolean): ByteArray {
        val out = ByteArrayOutputStream()
        val deadline = System.nanoTime() + 5_000_000_000
        var offset = 0
        var queuedEnd = false
        while (offset < pcm.size || (last && !ended)) {
            check(System.nanoTime() < deadline) { "Audio encoder stalled" }
            if (offset < pcm.size || (last && !queuedEnd)) {
                val index = codec.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    val buffer = checkNotNull(codec.getInputBuffer(index))
                    val count = minOf(buffer.remaining(), pcm.size - offset)
                    buffer.put(pcm, offset, count)
                    queuedEnd = last
                    codec.queueInputBuffer(index, 0, count, samples * 1_000_000 / 16000, if (last) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    offset += count; samples += count / 2
                }
            }
            drain(out, if (queuedEnd) 5_000 else 0)
        }
        drain(out, 0)
        return out.toByteArray()
    }

    private fun drain(out: ByteArrayOutputStream, waitUs: Long) {
        while (!ended) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue // format change
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val packet = ByteArray(info.size)
                checkNotNull(codec.getOutputBuffer(index)).apply { position(info.offset) }.get(packet)
                out.write(packet.size shr 8); out.write(packet.size); out.write(packet)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
            codec.releaseOutputBuffer(index, false)
        }
    }

    override fun close() { runCatching { codec.stop() }; codec.release() }
}
