package dev.privateflow

import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.net.URLEncoder

data class InputPreference(val identity: InputIdentity, val label: String) {
    fun displayName() = inputDisplayName(label, identity)
}

/** Empty means Android Automatic. Names are display-only, never matching keys. */
object PreferenceOrder {
    fun encode(values: List<InputPreference>): String = values.distinctBy { it.identity }.joinToString("\n") {
        listOf(it.identity.type.toString(), it.identity.address, it.label).joinToString("|") { field ->
            URLEncoder.encode(field, "UTF-8")
        }
    }
    fun decode(value: String?, legacy: InputPreference? = null): List<InputPreference> {
        if (value == null) return listOfNotNull(legacy)
        return value.lineSequence().mapNotNull { line -> runCatching {
            val fields = line.split('|').map { URLDecoder.decode(it, "UTF-8") }
            require(fields.size == 3)
            InputPreference(InputIdentity(fields[0].toInt(), fields[1]), fields[2])
        }.getOrNull() }.distinctBy { it.identity }.toList()
    }
    fun add(values: List<InputPreference>, value: InputPreference) = (values + value).distinctBy { it.identity }
    fun remove(values: List<InputPreference>, identity: InputIdentity) = values.filterNot { it.identity == identity }
    fun move(values: List<InputPreference>, index: Int, delta: Int): List<InputPreference> {
        val target = index + delta
        if (index !in values.indices || target !in values.indices) return values
        return values.toMutableList().apply { add(target, removeAt(index)) }
    }
}

/** One acquired recorder. read must not return an unsafe transition buffer; close releases routing. */
interface CaptureInput : AutoCloseable {
    fun read(buffer: ByteArray): Int
}

/** A single forward pass: never retry/upgrade during a dictation, Automatic exactly once at the end.
 * open owns cleanup if acquisition throws and must check stopped throughout its bounded acquisition.
 * Already accepted PCM belongs to the dictation, not to a particular recorder/route. */
fun captureRanked(
    preferences: List<InputPreference>,
    eligible: (InputPreference) -> Boolean,
    open: (InputPreference?, stopped: () -> Boolean) -> CaptureInput,
    stopped: () -> Boolean,
    cancelled: () -> Boolean,
    onAudio: (ByteArray, Int) -> Unit = { _, _ -> },
    onAttempt: (InputPreference?, Boolean) -> Unit = { _, _ -> },
    now: () -> Long = { System.nanoTime() / 1_000_000 },
    pause: (Long) -> Unit = Thread::sleep,
): ByteArray {
    val pcm = ByteArrayOutputStream()
    val buffer = ByteArray(4096)
    val limit = 16000 * 2 * 300
    val stop = { stopped() || cancelled() }
    var lastFailure: Exception? = null
    val candidates: List<InputPreference?> = preferences.distinctBy { it.identity } + listOf(null)
    for ((index, candidate) in candidates.withIndex()) {
        if (stop() || pcm.size() >= limit) break
        if (candidate != null && !runCatching { eligible(candidate) }.getOrDefault(false)) continue
        try {
            onAttempt(candidate, index > 0)
            if (stop()) break
            open(candidate, stop).use { input ->
                var lastRead = now()
                while (!stop() && pcm.size() < limit) {
                    val n = input.read(buffer)
                    if (n < 0) throw RouteFailure("Microphone stopped providing audio")
                    if (cancelled()) break
                    if (n > 0) {
                        val count = minOf(n, limit - pcm.size()) and -2
                        pcm.write(buffer, 0, count)
                        lastRead = now()
                        onAudio(buffer, count)
                    } else {
                        if (now() - lastRead >= 2000) throw RouteFailure("Microphone stopped providing audio")
                        pause(10)
                    }
                }
            }
        } catch (e: Exception) {
            lastFailure = e
            // use/failed-open cleanup has completed before trying the next candidate.
        }
    }
    if (cancelled()) return byteArrayOf()
    if (pcm.size() == 0 && !stopped()) throw lastFailure ?: RouteFailure("No microphone could record audio")
    return pcm.toByteArray()
}
