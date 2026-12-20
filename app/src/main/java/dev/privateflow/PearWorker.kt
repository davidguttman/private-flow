package dev.privateflow

import android.content.Context
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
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
    fun exchange(context: Context, request: ByteArray): ByteArray {
        require(request.size in 1..MAX_REQUEST) { "Invalid Direct request size" }
        try {
            return runBlocking {
                withTimeout(140_000L) {
                    // One worker per exchange: no shared sessions, background listeners or idle
                    // connections. Closing the worklet also terminates it on cancellation/timeout.
                    Worklet(context).use { worker ->
                        Ipc(worker).use { ipc ->
                            worker.start("private-flow.bundle")
                            ipc.write(ByteBuffer.allocate(4).putInt(request.size).array())
                            ipc.write(request)
                            ipc.end()
                            val reply = PearFrame()
                            ipc.data.collect { reply.append(it) }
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
