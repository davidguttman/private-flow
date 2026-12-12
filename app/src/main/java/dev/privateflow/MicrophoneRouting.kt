package dev.privateflow

/** Persist this identity, never AudioDeviceInfo.id (which changes on reconnect). */
data class InputIdentity(val type: Int, val address: String)
data class RecordingInput(
    val id: Int,
    val type: Int,
    val address: String,
    val label: String,
    val builtIn: Boolean,
    val bluetooth: Boolean,
)
sealed interface InputSelection {
    data object Automatic : InputSelection
    data class Explicit(val identity: InputIdentity) : InputSelection
}
class RouteFailure(message: String) : IllegalStateException(message)

/** A disabled choice is still visible: never substitute an address-less device by its name. */
data class InputChoice(val input: RecordingInput, val identity: InputIdentity?, val unavailableReason: String?)
object InputPolicy {
    fun choices(inputs: List<RecordingInput>, communication: List<RecordingInput>, permissionNeeded: Boolean): List<InputChoice> {
        val merged = selectable(inputs, communication)
        val counts = merged.groupingBy { identity(it) }.eachCount()
        val offered = communication.filter { it.bluetooth }.mapNotNull { identity(it) }.toSet()
        return merged.map { input ->
            val key = identity(input)
            val reason = when {
                input.bluetooth && permissionNeeded -> "Nearby devices permission required"
                key == null -> "Android does not expose a stable identity for this input"
                counts[key] != 1 -> "Ambiguous device identity"
                input.bluetooth && key !in offered -> "Android does not offer this Bluetooth communication route"
                else -> null
            }
            InputChoice(input, key, reason)
        }
    }

    fun requireSelectable(key: InputIdentity, choices: List<InputChoice>): RecordingInput {
        val matches = choices.filter { it.identity == key }
        val choice = matches.firstOrNull() ?: throw RouteFailure("Selected microphone unavailable. Reconnect it or choose Automatic.")
        choice.unavailableReason?.let { throw RouteFailure(it) }
        if (matches.size != 1) throw RouteFailure("Ambiguous device identity")
        return choice.input
    }

    /** Selectable endpoints are distinct from currently published recording sources. */
    fun selectable(inputs: List<RecordingInput>, communication: List<RecordingInput>): List<RecordingInput> {
        val merged = inputs.toMutableList()
        // One source + one communication endpoint is one choice. Duplicates within either
        // namespace stay ambiguous; an output ID or product name is never an input identity.
        for ((key, endpoints) in communication.filter { it.bluetooth }.groupBy { identity(it) }) {
            if (key == null || endpoints.size != 1 || inputs.none { identity(it) == key }) {
                merged.addAll(endpoints)
            }
        }
        return merged
    }

    fun identity(input: RecordingInput): InputIdentity? {
        val address = input.address.trim()
        if (input.builtIn) return InputIdentity(input.type, "")
        if (address.isBlank() || address.lowercase() in setOf("unknown", "null", "0")) return null
        if (input.bluetooth) {
            if (!address.matches(Regex("(?i)[0-9a-f]{2}(:[0-9a-f]{2}){5}"))) return null
            if (address.uppercase() in setOf("02:00:00:00:00:00", "00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF")) return null
            return InputIdentity(input.type, address.uppercase())
        }
        // Wired/USB addresses can be reusable ALSA ports, not accessory identities.
        // Enumerate them, but do not promise a persistent explicit selection.
        return null
    }

    fun resolve(identity: InputIdentity, inputs: List<RecordingInput>): RecordingInput {
        val matches = inputs.filter { identity(it) == identity }
        if (matches.size != 1) throw RouteFailure(
            if (matches.isEmpty()) "Selected microphone unavailable. Reconnect it or choose Automatic."
            else "Selected microphone identity is ambiguous. Choose a uniquely identifiable input."
        )
        return matches.single()
    }
}

/** A single capture may NOT reconnect/fall back, even to the same saved identity. */
class ExplicitRouteGuard(private val selected: RecordingInput) {
    @Volatile private var failure: String? = null
    private var sealedActualId: Int? = null
    @Synchronized fun invalidate(reason: String) {
        // No more audio is retained after seal. Route changes caused by stop/clear are teardown,
        // not evidence that the already-verified capture used the wrong microphone.
        if (sealedActualId == null && failure == null) failure = reason
    }
    fun onRoutingChanged() = invalidate("Microphone routing changed. Audio was discarded; try again.")
    @Synchronized fun seal(inputs: List<RecordingInput>, actualId: Int?) {
        check(inputs, actualId)
        sealedActualId = actualId
    }
    @Synchronized fun verifySealed() {
        failure?.let { throw RouteFailure(it) }
        if (sealedActualId != selected.id) throw RouteFailure("Microphone capture was not verified")
    }
    @Synchronized fun check(inputs: List<RecordingInput>, actualId: Int?) {
        if (sealedActualId != null) throw RouteFailure("Microphone capture is already sealed")
        failure?.let { throw RouteFailure(it) }
        val identity = InputPolicy.identity(selected)
        val resolved = identity?.let { runCatching { InputPolicy.resolve(it, inputs) }.getOrNull() }
        if (resolved?.id != selected.id || actualId != selected.id) {
            invalidate("Selected microphone route was lost. Audio was discarded; reconnect and try again.")
        }
        failure?.let { throw RouteFailure(it) }
    }
}

/** Android's clearCommunicationDevice releases this app's request, not a global default. */
interface CommunicationRouting {
    var mode: Int
    val deviceId: Int?
    fun requirePermission()
    fun request(id: Int): Boolean
    fun clear()
}

class CommunicationLease(
    private val routing: CommunicationRouting,
    private val normalMode: Int,
    private val communicationMode: Int,
) : AutoCloseable {
    private var ownsMode = false
    private var ownsRequest = false
    private var used = false

    fun acquire(id: Int) {
        check(!used); used = true
        routing.requirePermission()
        // Do not take routing away from a phone/VoIP call or another communication session.
        if (routing.mode != normalMode) throw RouteFailure("Audio is in use by a call or communication app. Try again after it ends.")
        try {
            routing.mode = communicationMode
            ownsMode = true
            if (!routing.request(id)) throw RouteFailure("Android could not select this Bluetooth microphone.")
            ownsRequest = true
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    override fun close() {
        try {
            if (ownsRequest) {
                ownsRequest = false
                routing.clear()
            }
        } finally {
            if (ownsMode) {
                ownsMode = false
                // MODE_NORMAL removes OUR PID's mode request, even if a call currently wins
                // or our asynchronous communication mode has not become effective yet.
                routing.mode = normalMode
            }
        }
    }
}

/** Drain without sleeping, otherwise continuous input may never produce a zero-length read.
 * Bound each attempt so a pathological driver cannot bypass acquisition's deadline/cancellation. */
fun discardPendingInput(read: () -> Int, cancelled: () -> Boolean): Boolean {
    repeat(8) {
        if (cancelled()) throw RouteFailure("Microphone acquisition cancelled")
        val n = read()
        if (n < 0) throw RouteFailure("Microphone acquisition read failed ($n)")
        if (n == 0) return true
    }
    return false
}

/** Activate the communication target before requiring its asynchronously published source. */
fun acquireRecordingInput(
    identity: InputIdentity,
    activate: () -> Unit,
    inputs: () -> List<RecordingInput>,
    cancelled: () -> Boolean,
    now: () -> Long,
    pause: (Long) -> Unit,
    timeoutMs: Long = 3000,
): RecordingInput {
    val deadline = now() + timeoutMs
    if (cancelled()) throw RouteFailure("Microphone acquisition cancelled")
    if (now() >= deadline) throw RouteFailure("Selected microphone did not become active. Audio was discarded.")
    activate()
    var input: RecordingInput? = null
    awaitInputRoute(ready = {
        val matches = inputs().filter { InputPolicy.identity(it) == identity }
        if (matches.isEmpty()) false else {
            input = InputPolicy.resolve(identity, matches) // Ambiguity is fatal, not a settling route.
            true
        }
    }, cancelled = cancelled, now = now, pause = pause, timeoutMs = (deadline - now()).coerceAtLeast(0))
    return input!!
}

fun awaitInputRoute(
    ready: () -> Boolean,
    cancelled: () -> Boolean,
    now: () -> Long,
    pause: (Long) -> Unit,
    timeoutMs: Long = 3000,
) {
    val deadline = now() + timeoutMs
    while (true) {
        if (cancelled()) throw RouteFailure("Microphone acquisition cancelled")
        if (now() >= deadline) throw RouteFailure("Selected microphone did not become active. Audio was discarded.")
        if (ready()) {
            if (cancelled()) throw RouteFailure("Microphone acquisition cancelled")
            if (now() >= deadline) throw RouteFailure("Selected microphone did not become active. Audio was discarded.")
            return
        }
        pause(minOf(10L, (deadline - now()).coerceAtLeast(1)))
    }
}

internal fun RecordingInput.baseName() = if (builtIn) "Phone microphone" else label.ifBlank { "External microphone" }

private val displayedMac = Regex("(?i)(?:[0-9a-f]{2}[:-]){5}[0-9a-f]{2}")

/** The same identity gets the same device code even when its namesake is disconnected. */
internal fun inputDisplayName(name: String, identity: InputIdentity?): String {
    // Framework product names can themselves contain an address, even without a usable identity.
    val safeName = displayedMac.replace(name, "Bluetooth microphone")
    if (identity == null || identity.address.isEmpty()) return safeName
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest("${identity.type}:${identity.address}".toByteArray())
    val code = digest.take(5).joinToString("") { "%02X".format(it) }.chunked(5).joinToString("-")
    return "$safeName · $code"
}

internal fun RecordingInput.displayName() = inputDisplayName(baseName(), InputPolicy.identity(this))
