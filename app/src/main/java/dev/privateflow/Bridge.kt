package dev.privateflow

import android.content.Context
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import org.json.JSONObject

/** The computer answered, but not with a result. */
class BridgeError(val status: Int, message: String) : IllegalStateException(message)

object Bridge {
    private val directEndpoint = Regex("pear://[0-9a-f]{64}")

    fun isDirect(endpoint: String) = directEndpoint.matches(endpoint)

    fun displayHost(endpoint: String): String {
        val host = endpoint.substringAfter("://")
        return if (isDirect(endpoint)) "${host.take(8)}…${host.takeLast(8)}" else host
    }

    fun validateEndpoint(url:String) {
        if (url.startsWith("pear:", ignoreCase = true)) {
            require(isDirect(url)) { "Invalid Direct address. Scan the QR code shown on your computer." }
            return
        }
        val u=URI(url)
        require(u.rawUserInfo==null && u.rawQuery==null && u.rawFragment==null && (u.path.isNullOrEmpty() || u.path=="/")) { "Use only the computer address and port" }
        val h=u.host ?: error("Enter your computer's Tailscale address")
        // The cleartext exception is for literal IPv4, never DNS names that
        // contain numeric labels. Reject ambiguous leading-zero octets too.
        val parts=h.split('.')
        val literalIpv4=parts.size==4 && parts.all { it.matches(Regex("0|[1-9][0-9]{0,2}")) && it.toInt() in 0..255 }
        val tail=literalIpv4 && parts[0]=="100" && parts[1].toInt() in 64..127
        val loop=h=="127.0.0.1" || h=="localhost" || h=="10.0.2.2"
        require(u.scheme=="https" || (u.scheme=="http" && (tail || loop))) { "Use HTTPS or your encrypted Tailscale IP" }
    }
    fun request(context:Context,endpoint:String,path:String,body:ByteArray?,token:String?,contentType:String="audio/wav"):String {
        validateEndpoint(endpoint)
        if (isDirect(endpoint)) {
            require(path == "/pair" || path == "/health" || path == "/transcribe")
            return PearTransport.request(context, endpoint, path, body, token)
        }
        val c=URL(endpoint+path).openConnection() as HttpURLConnection
        try {
            c.connectTimeout=10000; c.readTimeout=120000; c.instanceFollowRedirects=false
            if(token!=null)c.setRequestProperty("Authorization","Bearer $token")
            if(body!=null) { c.requestMethod="POST"; c.doOutput=true; c.setRequestProperty("Content-Type",contentType); c.setFixedLengthStreamingMode(body.size); c.outputStream.use { it.write(body) } }
            return response(c)
        } finally { c.disconnect() }
    }
    private fun response(c: HttpURLConnection): String {
        val code=c.responseCode
        if(code !in 200..299) {
            val raw=c.errorStream?.bufferedReader()?.use { it.readText() } ?: "Connection failed ($code)"
            throw BridgeError(code, runCatching { JSONObject(raw).getString("error") }.getOrDefault("Connection failed ($code)"))
        }
        return c.inputStream.bufferedReader().use { it.readText() }
    }
    internal fun health(context: Context, computer: Connection) {
        learn(context, computer, JSONObject(request(context, computer.endpoint, "/health", null, computer.token)))
    }

    internal fun transcribe(context: Context, computer: Connection, wav: ByteArray): String =
        learn(context, computer, JSONObject(request(context, computer.endpoint, "/transcribe", wav, computer.token))).getString("text")

    // Whether each computer can decode compressed audio, from its last answer. Unknown or older: send PCM.
    private fun formats(context: Context) = context.getSharedPreferences("audio_formats", Context.MODE_PRIVATE)
    private fun learn(context: Context, computer: Connection, reply: JSONObject): JSONObject {
        val opus = reply.optBoolean("opus")
        val known = formats(context)
        if (known.getBoolean(computer.endpoint, false) != opus) known.edit().putBoolean(computer.endpoint, opus).apply()
        return reply
    }

    /** Connects now and sends the recording as it is made. */
    internal fun stream(context: Context, computer: Connection): StreamingUpload {
        validateEndpoint(computer.endpoint)
        val opus = formats(context).getBoolean(computer.endpoint, false)
        val learn = { reply: String -> learn(context, computer, JSONObject(reply)).getString("text") }
        return StreamingUpload(if (computer.direct) PearTransport.Stream(context, computer, opus, learn) else HttpStream(computer, opus, learn))
    }

    private class HttpStream(private val computer: Connection, private val opus: Boolean, private val text: (String) -> String) : AudioStream {
        @Volatile private var connection: HttpURLConnection? = null
        override fun send(next: () -> ByteArray?): String {
            val c = URL(computer.endpoint + "/transcribe-stream").openConnection() as HttpURLConnection
            connection = c
            try {
                c.connectTimeout = 10000; c.readTimeout = 120000; c.instanceFollowRedirects = false
                c.requestMethod = "POST"; c.doOutput = true; c.setChunkedStreamingMode(4096)
                c.setRequestProperty("Authorization", "Bearer ${computer.token}")
                c.setRequestProperty("Content-Type", if (opus) "audio/x-private-flow-opus" else "application/octet-stream")
                val out = c.outputStream
                EncodedAudio.use(opus, next) { chunk ->
                    while (true) { out.write(chunk() ?: break); out.flush() }
                }
                out.close() // Marks the recording complete. Never reached (so never sent) when cancelled.
                return text(response(c))
            } finally { c.disconnect() }
        }
        override fun cancel() { connection?.disconnect() }
    }
}
