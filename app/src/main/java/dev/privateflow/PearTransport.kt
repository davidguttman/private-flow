package dev.privateflow

import android.content.Context
import java.io.IOException
import org.json.JSONObject

/** One encrypted, public-key-pinned request. There is no auto-fallback to HTTP. */
object PearTransport {
    internal val deviceToken = Regex("[A-Za-z0-9_-]{43}")


    fun request(context: Context, endpoint: String, path: String, body: ByteArray?, token: String?): String {
        val key = endpoint.removePrefix("pear://")
        require(endpoint.startsWith("pear://") && key.matches(Regex("[a-f0-9]{64}")))
        val publicKey = ByteArray(32) { key.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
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
        val prefix = publicKey + op + credential.encodeToByteArray()
        val message = if (path == "/transcribe") prefix + requireNotNull(body) else prefix
        val reply = PearWorker.exchange(context, message).decodeToString()
        val status = reply.take(3).toIntOrNull() ?: throw IOException("Invalid Direct response")
        val json = reply.drop(3)
        if (status !in 200..299) {
            throw IllegalStateException(runCatching { JSONObject(json).getString("error") }
                .getOrDefault("Direct request failed ($status)"))
        }
        return json
    }
}
