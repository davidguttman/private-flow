package dev.privateflow

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** One recording sent over a live connection. */
internal interface AudioStream {
    /** Blocks. Sends every chunk from [next] until it returns null, then returns the transcript.
     * If [next] throws, the computer must see an incomplete recording, never a finished one. */
    fun send(next: () -> ByteArray?): String
    fun cancel()
}

/** Uploads a recording while it is being made, so little is left to send when the user taps Done.
 * Purely an optimization: the caller keeps the whole recording, and any problem (an older bridge, a lost
 * connection, a mismatch) falls back to sending it in one piece. */
internal class StreamingUpload(
    private val stream: AudioStream,
    private val stallMs: Long = 8000,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val end = ByteArray(0)
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val result = CompletableFuture<String>()
    private var size = 0
    @Volatile private var aborted = false
    @Volatile private var progress = now()

    init {
        Thread {
            try { result.complete(stream.send(::next)) } catch (e: Throwable) { result.completeExceptionally(e) }
            queue.clear()
        }.apply { name = "audio-upload"; isDaemon = true }.start()
    }

    private fun next(): ByteArray? {
        progress = now() // The previous chunk has been handed to the network.
        val chunk = queue.take()
        if (aborted) throw IOException("Upload cancelled")
        return chunk.takeIf { it !== end }
    }

    fun append(buffer: ByteArray, count: Int) {
        size += count
        if (count > 0 && !result.isDone) queue.add(buffer.copyOf(count))
    }

    /** [total] is the size of the finished recording; [whole] sends all of it in one request. */
    fun finish(total: Int, cancelled: () -> Boolean, whole: () -> String): String {
        try {
            if (total != size) { abort(); return whole() }
            queue.add(end)
            val done = now()
            var retried = false
            while (true) {
                try { return result.get(20, TimeUnit.MILLISECONDS) }
                catch (e: TimeoutException) { /* still working */ }
                catch (e: ExecutionException) { return whole() }
                if (cancelled()) throw IOException("Dictation cancelled")
                if (!retried && now() - maxOf(done, progress) >= stallMs) {
                    // A dead connection or a slow computer? If it is busy, it has our recording: keep waiting.
                    retried = true
                    try { return whole() } catch (e: BridgeError) { if (e.status != 429) throw e }
                }
            }
        } finally { abort() }
    }

    /** Safe to call at any time, more than once. */
    fun abort() {
        aborted = true
        queue.add(end)
        if (!result.isDone) runCatching { stream.cancel() }
    }
}
