package dev.privateflow

import android.app.Activity
import android.content.Context
import java.io.IOException
import java.net.URI
import java.net.URLDecoder
import org.json.JSONObject

/** A `privateflow://pair?url=…&code=…` link, as shown in the bridge's QR code. */
data class PairingLink(val endpoint: String, val code: String) {
    val host: String get() = Bridge.displayHost(endpoint)
    val direct: Boolean get() = Bridge.isDirect(endpoint)

    companion object {
        const val NOT_OURS = "That isn't a Private Flow pairing code. Scan the QR code shown by the bridge on your computer."
        const val DIRECT_CONFIRM = "Check that this fingerprint matches the one on your computer. Your voice will be sent there for transcription."
        private val codePattern = Regex("[A-Za-z0-9]{4,64}")
        private val directCode = Regex("[0-9a-fA-F]{32}")

        fun fromInput(rawEndpoint: String, rawCode: String): PairingLink {
            val address = rawEndpoint.trim()
            val endpoint = if (address.startsWith("pear:", ignoreCase = true)) address else address.trimEnd('/')
            val code = rawCode.trim()
            require(code.isNotEmpty()) { "Enter the pairing code shown on your computer" }
            Bridge.validateEndpoint(endpoint)
            if (Bridge.isDirect(endpoint)) {
                require(directCode.matches(code)) { "Enter the 32-character Direct code shown on your computer." }
            }
            return PairingLink(endpoint, code)
        }

        fun parse(raw: String): PairingLink {
            val uri = runCatching { URI(raw.trim()) }.getOrNull() ?: throw IllegalArgumentException(NOT_OURS)
            require(uri.scheme.equals("privateflow", true) && uri.host.equals("pair", true)) { NOT_OURS }
            val query = (uri.rawQuery ?: "").split('&').filter { it.isNotEmpty() }.associate { part ->
                val i = part.indexOf('=')
                decode(if (i < 0) part else part.substring(0, i)) to decode(if (i < 0) "" else part.substring(i + 1))
            }
            val endpoint = query["url"].orEmpty().trim()
            val code = query["code"].orEmpty().trim()
            require(endpoint.isNotEmpty() && codePattern.matches(code)) { "This code is missing the address or pairing code. Ask the bridge for a new code." }
            return fromInput(endpoint, code)
        }
        private fun decode(s: String) = URLDecoder.decode(s, "UTF-8")
    }
}

object Pairing {
    /** Blocking. Exchanges a one-time code for a device token and saves the connection. */
    fun pair(context: Context, endpoint: String, code: String) {
        val link = PairingLink.fromInput(endpoint, code)
        val prefs = context.getSharedPreferences("connection", Context.MODE_PRIVATE)
        val beforePairing = prefs.all
        val result = try {
            Bridge.request(context, link.endpoint, "/pair", JSONObject().put("code", link.code).toString().toByteArray(), null, "application/json")
        } catch (e: IOException) {
            val advice = if (link.direct) "Check that the Direct bridge is running and both devices are online."
                else "Make sure the bridge is running and both devices are on Tailscale."
            throw IllegalStateException("Couldn't reach ${link.host}. $advice", e)
        }
        val token = JSONObject(result).opt("token") as? String ?: error("Missing device token")
        Connections.save(prefs, link.endpoint, token, beforePairing)
    }

    /**
     * Google's code scanner: Play services draws the camera UI, so the app needs no camera permission.
     * On first use Play services may need to download the scanner, so install it explicitly
     * (`preparing` is called while that happens) instead of failing the first scan.
     */
    fun scan(activity: Activity, found: (PairingLink) -> Unit, failed: (String) -> Unit, preparing: () -> Unit = {}) {
        // AGPL-3.0-only; see app/SCANNER-EXCEPTION.md for the section 7 QR scanner permission.
        val options = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
            .enableAutoZoom().build()
        val scanner = com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(activity, options)
        val unavailable = "The QR scanner isn't available on this phone. Enter the address and code instead."
        fun start() = scanner.startScan()
            .addOnSuccessListener { barcode ->
                try { found(PairingLink.parse(barcode.rawValue.orEmpty())) } catch (e: Exception) { failed(e.message ?: PairingLink.NOT_OURS) }
            }
            .addOnFailureListener { e -> android.util.Log.w("PrivateFlow", "QR scan failed", e); failed(unavailable) }
        val modules = com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(activity)
        modules.areModulesAvailable(scanner)
            .addOnSuccessListener { result ->
                if (result.areModulesAvailable()) start() else {
                    preparing()
                    modules.installModules(com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder().addApi(scanner).build())
                        .addOnSuccessListener { start() }
                        .addOnFailureListener { e -> android.util.Log.w("PrivateFlow", "Scanner download failed", e); failed("Couldn't download the QR scanner. Check your connection and try again, or enter the code by hand.") }
                }
            }
            .addOnFailureListener { e -> android.util.Log.w("PrivateFlow", "Scanner check failed", e); failed(unavailable) }
    }
}
