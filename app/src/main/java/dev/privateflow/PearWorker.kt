package dev.privateflow

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import to.holepunch.bare.kit.BareKitException
import to.holepunch.bare.kit.Ipc
import to.holepunch.bare.kit.Worklet

private const val MAX_REQUEST = 16 * 1024 * 1024
private const val MAX_RESPONSE = 1024 * 1024

/** One length-prefixed reply. Bare.IPC may split the header or coalesce multiple writes. */
internal class PearFrame {
    private val bytes = ByteArrayOutputStream()

    fun append(chunk: ByteArray) {
        if (chunk.size > MAX_RESPONSE + 4 - bytes.size()) throw IOException("Direct reply too large")
        bytes.write(chunk)
    }

    fun finish(): ByteArray {
        val frame = ByteBuffer.wrap(bytes.toByteArray())
        if (frame.remaining() >= 4) {
            val length = frame.int
            if (length > 0 && length == frame.remaining()) return ByteArray(length).also { frame.get(it) }
        }
        throw IOException("Direct connection failed")
    }
}

/** Blocking; call on the same background thread as the HTTPS bridge, never on the UI thread. */
internal object PearWorker {
    /** With [next], [request] is a stream header and audio frames follow until it returns null. */
    fun exchange(context: Context, request: ByteArray, next: (() -> ByteArray?)? = null, job: Job = Job()): ByteArray {
        require(request.size in 1..MAX_REQUEST) { "Invalid Direct request size" }
        try {
            return runBlocking(job) {
                // A stream also covers the recording itself: five minutes, plus switching microphones.
                withTimeout(if (next == null) 140_000L else 480_000L) {
                    // One worker per exchange: no shared sessions, background listeners or idle
                    // connections. Closing the worklet also terminates it on cancellation/timeout.
                    Worklet(context).use { worker ->
                        Ipc(worker).use { ipc ->
                            worker.start("private-flow.bundle")
                            ipc.write(ByteBuffer.allocate(4).putInt(request.size).array())
                            ipc.write(request)
                            val audio = next?.let {
                                launch(Dispatchers.IO) {
                                    do {
                                        val chunk = runInterruptible { next() }
                                        ipc.write(ByteBuffer.allocate(4 + (chunk?.size ?: 0)).putInt(chunk?.size ?: 0).put(chunk ?: ByteArray(0)).array())
                                    } while (chunk != null)
                                    ipc.end()
                                }
                            }
                            if (audio == null) ipc.end()
                            val reply = PearFrame()
                            ipc.data.collect { reply.append(it) }
                            audio?.cancel() // The computer can answer (with an error) before the recording ends.
                            reply.finish()
                        }
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            throw IOException("Direct connection timed out", e)
        } catch (e: BareKitException) {
            throw IOException("Direct connection failed", e)
        } catch (e: LinkageError) {
            throw IOException("Direct is unavailable on this phone", e)
        }
    }
}
