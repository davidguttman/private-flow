package dev.privateflow

import android.content.Context
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import org.json.JSONObject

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
            val code=c.responseCode
            if(code !in 200..299) {
                val raw=c.errorStream?.bufferedReader()?.use { it.readText() } ?: "Connection failed ($code)"
                val message=runCatching { JSONObject(raw).getString("error") }.getOrDefault("Connection failed ($code)")
                error(message)
            }
            return c.inputStream.bufferedReader().use { it.readText() }
        } finally { c.disconnect() }
    }
    private fun pairedRequest(context: Context, path: String, body: ByteArray?): String {
        // Read a single snapshot so re-pairing cannot send an old token to a new host.
        val saved = context.getSharedPreferences("connection", Context.MODE_PRIVATE).all
        val endpoint = saved["url"] as? String ?: error("Pair your computer in Private Flow first")
        val token = saved["token"] as? String ?: error("Pair your computer in Private Flow first")
        return request(context, endpoint, path, body, token)
    }
    fun health(context: Context) { pairedRequest(context, "/health", null) }
    fun transcribe(context: Context, wav: ByteArray): String =
        JSONObject(pairedRequest(context, "/transcribe", wav)).getString("text")
}
