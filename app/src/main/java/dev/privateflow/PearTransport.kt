package dev.privateflow

import android.content.Context
import java.io.IOException
import org.json.JSONObject

/** One encrypted, public-key-pinned request. There is no auto-fallback to HTTP. */
object PearTransport {
    internal val deviceToken = Regex("[A-Za-z0-9_-]{43}")


    fun request(context: Context, endpoint: String, path: String, body: ByteArray?, token: String?): String {
        val op: Byte = when (path) {
            "/pair" -> 1
            "/health" -> 2
            "/transcribe" -> 3
            else -> throw IllegalArgumentException("Unknown Direct operation")
        }
        val credential = if (path == "/pair") {
            JSONObject(requireNotNull(body).decodeToString()).getString("code").lowercase()
                .also { require(it.matches(Regex("[0-9a-f]{32}"))) }
        } else {
            requireNotNull(token).also { require(deviceToken.matches(it)) }
        }
        val prefix = key(endpoint) + op + credential.encodeToByteArray()
        val message = if (path == "/transcribe") prefix + requireNotNull(body) else prefix
        return response(PearWorker.exchange(context, message))
    }

    private fun key(endpoint: String): ByteArray {
        val key = endpoint.removePrefix("pear://")
        require(endpoint.startsWith("pear://") && key.matches(Regex("[a-f0-9]{64}")))
        return ByteArray(32) { key.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun response(bytes: ByteArray): String {
        val reply = bytes.decodeToString()
        val status = reply.take(3).toIntOrNull() ?: throw IOException("Invalid Direct response")
        val json = reply.drop(3)
        if (status !in 200..299) {
            throw BridgeError(status, runCatching { JSONObject(json).getString("error") }
                .getOrDefault("Direct request failed ($status)"))
        }
        return json
    }

    internal class Stream(private val context: Context, private val computer: Connection, private val opus: Boolean,
                          private val text: (String) -> String) : AudioStream {
        private val job = kotlinx.coroutines.Job()
        override fun send(next: () -> ByteArray?): String {
            require(deviceToken.matches(computer.token))
            val header = key(computer.endpoint) + (if (opus) 5 else 4) + computer.token.encodeToByteArray()
            return EncodedAudio.use(opus, next) { chunk -> text(response(PearWorker.exchange(context, header, chunk, job))) }
        }
        override fun cancel() = job.cancel()
    }
}
