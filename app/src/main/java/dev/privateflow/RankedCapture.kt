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
    /** True for candidates that take a while to become usable (Bluetooth headsets). */
    needsBridge: (InputPreference) -> Boolean = { false },
    /** Opens a quick stand-in recorder (the phone mic) used only while such a candidate connects. */
    openBridge: ((stopped: () -> Boolean) -> CaptureInput)? = null,
    /** true when gap coverage starts, false when it ends (candidate ready, failed, or dictation stopped). */
    onBridge: (Boolean) -> Unit = {},
    /** Called each time a recorder is live; [first] if nothing was recorded yet. Must not block. */
    onReady: (InputPreference?, first: Boolean) -> Unit = { _, _ -> },
    /** Exactly the bytes of the returned recording, in order, as they are accepted. Must not block. */
    onPcm: (ByteArray, Int) -> Unit = { _, _ -> },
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
            val input = if (candidate != null && openBridge != null && runCatching { needsBridge(candidate) }.getOrDefault(false))
                openCoveringGap(candidate, open, openBridge, stop, cancelled, pcm, limit, onAudio, onBridge, onPcm)
            else open(candidate, stop)
            input.use { input ->
                if (!stop()) onReady(candidate, pcm.size() == 0)
                var lastRead = now()
                while (!stop() && pcm.size() < limit) {
                    val n = input.read(buffer)
                    if (n < 0) throw RouteFailure("Microphone stopped providing audio")
                    if (cancelled()) break
                    if (n > 0) {
                        val count = minOf(n, limit - pcm.size()) and -2
                        pcm.write(buffer, 0, count)
                        onPcm(buffer, count)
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

/** Records from the stand-in while [candidate] connects so the first words aren't lost, then hands over.
 * The stand-in is released before the candidate's first read, so the two never overlap in the dictation:
 * the candidate's own open() already discards its settling buffers. Stand-in audio is kept even if the
 * candidate then fails; if the stand-in itself can't open, this behaves exactly like a plain open(). */
private fun openCoveringGap(
    candidate: InputPreference,
    open: (InputPreference?, () -> Boolean) -> CaptureInput,
    openBridge: (() -> Boolean) -> CaptureInput,
    stop: () -> Boolean,
    cancelled: () -> Boolean,
    pcm: java.io.ByteArrayOutputStream,
    limit: Int,
    onAudio: (ByteArray, Int) -> Unit,
    onBridge: (Boolean) -> Unit,
    onPcm: (ByteArray, Int) -> Unit,
): CaptureInput {
    val handedOver = java.util.concurrent.atomic.AtomicBoolean(false)
    val gap = java.io.ByteArrayOutputStream()
    val bridgeStopped = { handedOver.get() || stop() }
    val worker = Thread {
        val bridge = try { openBridge(bridgeStopped) } catch (e: Exception) { null } ?: return@Thread
        bridge.use {
            if (bridgeStopped()) return@use
            onBridge(true)
            val buffer = ByteArray(4096)
            while (!bridgeStopped() && pcm.size() + gap.size() < limit) {
                val n = try { it.read(buffer) } catch (e: Exception) { break }
                if (n < 0) break
                if (n > 0 && !bridgeStopped()) {
                    val count = minOf(n, limit - pcm.size() - gap.size()) and -2
                    synchronized(gap) { gap.write(buffer, 0, count) }
                    onAudio(buffer, count)
                } else if (n == 0) Thread.sleep(10)
            }
        }
    }.apply { name = "microphone-gap"; isDaemon = true; start() }
    fun handOver() {
        handedOver.set(true)
        worker.join(2000) // the stand-in is closed (use{}) when the worker exits
        onBridge(false)
        if (!cancelled()) synchronized(gap) { gap.toByteArray().let { pcm.write(it); onPcm(it, it.size) } }
    }
    val input = try { open(candidate, stop) } catch (e: Exception) { handOver(); throw e }
    handOver()
    return input
}
