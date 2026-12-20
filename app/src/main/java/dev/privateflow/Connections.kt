package dev.privateflow

import android.content.SharedPreferences

/** A snapshot; an in-flight recording must never change destinations after a switch. */
internal class Connection(val endpoint: String, val token: String) {
    val direct get() = Bridge.isDirect(endpoint)
}

/** The 0.8 url/token keys stay active. The other transport is only used on explicit selection. */
internal class Connections private constructor(val active: Connection?, val other: Connection?) {
    companion object {
        private fun validToken(endpoint: String, token: String) =
            if (Bridge.isDirect(endpoint)) PearTransport.deviceToken.matches(token) else token.isNotBlank()

        fun read(prefs: SharedPreferences): Connections {
            val snapshot = prefs.all
            fun slot(prefix: String): Connection? {
                val url = snapshot[prefix + "url"] as? String ?: return null
                val token = snapshot[prefix + "token"] as? String ?: return null
                if (!validToken(url, token) || runCatching { Bridge.validateEndpoint(url) }.isFailure) return null
                return Connection(url, token)
            }
            val active = slot("")
            val other = slot("other_")?.takeIf { active != null && it.direct != active.direct }
            return Connections(active, other)
        }

        // Pairing completes on a worker thread; switches run on the UI thread. Serialize
        // both operations and apply both host/token pairs in a single editor transaction.
        @Synchronized
        fun save(prefs: SharedPreferences, endpoint: String, token: String, beforePairing: Map<String, *>? = null) {
            // A user can switch or pair from another activity during the network exchange.
            check(beforePairing == null || prefs.all == beforePairing) { "Connection changed. Pair again to replace it." }
            Bridge.validateEndpoint(endpoint)
            require(validToken(endpoint, token)) { "Invalid device token" }
            val current = read(prefs)
            val next = Connection(endpoint, token)
            val keep = current.active?.takeIf { it.direct != next.direct } ?: current.other
            prefs.edit()
                .putString("url", next.endpoint).putString("token", next.token)
                .putString("other_url", keep?.endpoint).putString("other_token", keep?.token)
                .apply()
        }

        @Synchronized
        fun switchTo(prefs: SharedPreferences, expectedEndpoint: String): Boolean {
            val next = read(prefs).other ?: return false
            if (next.endpoint != expectedEndpoint) return false
            save(prefs, next.endpoint, next.token)
            return true
        }
    }
}
