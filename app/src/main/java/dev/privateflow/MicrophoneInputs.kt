package dev.privateflow

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.*
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A disabled choice is still visible: never substitute an address-less device by its name. */
data class InputChoice(val input: RecordingInput, val identity: InputIdentity?, val unavailableReason: String?)
data class InputCaptureStatus(val phase: String = "idle", val actual: RecordingInput? = null, val error: String? = null)
data class InputSnapshot(
    val configured: InputSelection,
    val choices: List<InputChoice>,
    val bluetoothPermissionNeeded: Boolean,
    val capture: InputCaptureStatus,
    val bluetoothRoutingNotice: String = MicrophoneInputs.bluetoothRoutingNotice,
)

/** UI seam. Call save from a picker; request bluetoothPermission from an Activity, never a service. */
object MicrophoneInputs {
    const val bluetoothPermission = Manifest.permission.BLUETOOTH_CONNECT
    const val bluetoothRoutingNotice = "Android only offers some Bluetooth communication devices, not every connected headset. If earbuds are missing, select them in Android Bluetooth settings or disconnect the car, then refresh. Bluetooth microphone selection may also move playback."
    private val observers = CopyOnWriteArraySet<() -> Unit>()
    @Volatile private var captureStatus = InputCaptureStatus()
    private fun prefs(context: Context) = context.getSharedPreferences("microphone_input", Context.MODE_PRIVATE)
    fun hasBluetoothPermission(context: Context) = context.checkSelfPermission(bluetoothPermission) == PackageManager.PERMISSION_GRANTED
    fun configured(context: Context): InputSelection {
        val prefs = prefs(context)
        if (!prefs.getBoolean("explicit", false)) return InputSelection.Automatic
        // A damaged saved selection must fail closed, never turn into Automatic.
        return InputSelection.Explicit(InputIdentity(prefs.getInt("type", -1), prefs.getString("address", "") ?: ""))
    }
    fun save(context: Context, selection: InputSelection) {
        val choice = if (selection is InputSelection.Explicit) {
            requireBluetoothIfNeeded(context, selection.identity.type)
            resolveSelectable(context, selection.identity)
        } else null
        val edit = prefs(context).edit()
        when (selection) {
            InputSelection.Automatic -> edit.clear()
            is InputSelection.Explicit -> edit.putBoolean("explicit", true).putString("label", choice?.displayName()).putInt("type", selection.identity.type).putString("address", selection.identity.address)
        }
        // Immediate memory update; the selection is snapshotted when a capture starts.
        edit.apply()
    }
    fun savedName(context: Context) = prefs(context).getString("label", null) ?: "Selected microphone"
    internal fun bluetooth(type: Int) = type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || type == AudioDeviceInfo.TYPE_BLE_HEADSET
    internal fun requireBluetoothIfNeeded(context: Context, type: Int) {
        if (bluetooth(type) && !hasBluetoothPermission(context)) throw RouteFailure("Nearby devices permission is required for the selected Bluetooth microphone. Open Private Flow to grant it.")
    }
    internal fun devices(context: Context): List<AudioDeviceInfo> = context.getSystemService(AudioManager::class.java)
        .getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            it.isSource && it.type in setOf(
                AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY,
                AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
            )
        }
    internal fun describe(device: AudioDeviceInfo) = RecordingInput(
        device.id, device.type, device.address, device.productName.toString(),
        device.type == AudioDeviceInfo.TYPE_BUILTIN_MIC, bluetooth(device.type),
    )
    internal fun describeSafely(context: Context, device: AudioDeviceInfo): RecordingInput =
        if (bluetooth(device.type) && !hasBluetoothPermission(context))
            RecordingInput(device.id, device.type, "", "Bluetooth microphone", false, true)
        else describe(device)
    /** Real recording sources only. Do not use communication output IDs with AudioRecord. */
    fun inputs(context: Context): List<RecordingInput> = devices(context).map { describeSafely(context, it) }
    internal fun communicationDevices(context: Context): List<AudioDeviceInfo> =
        if (!hasBluetoothPermission(context)) emptyList() else
            context.getSystemService(AudioManager::class.java).availableCommunicationDevices.filter { bluetooth(it.type) }
    private fun selectable(context: Context) = InputPolicy.selectable(
        inputs(context), communicationDevices(context).map { describeSafely(context, it) },
    )
    internal fun resolveSelectable(context: Context, identity: InputIdentity): RecordingInput {
        val choices = selectable(context)
        if (bluetooth(identity.type) && choices.none { InputPolicy.identity(it) == identity })
            throw RouteFailure("Selected Bluetooth microphone is not offered by Android. $bluetoothRoutingNotice")
        return InputPolicy.resolve(identity, choices)
    }
    fun snapshot(context: Context): InputSnapshot {
        val inputs = selectable(context)
        val permissionNeeded = !hasBluetoothPermission(context)
        return InputSnapshot(configured(context), inputs.map { input ->
            val identity = InputPolicy.identity(input)
            val reason = when {
                input.bluetooth && permissionNeeded -> "Nearby devices permission required"
                identity == null -> "Android does not expose a stable identity for this input"
                inputs.count { InputPolicy.identity(it) == identity } != 1 -> "Ambiguous device identity"
                else -> null
            }
            InputChoice(input, identity, reason)
        }, permissionNeeded, captureStatus)
    }
    /** Initial + device/preference/capture updates on main. Refresh snapshot after a permission result. */
    fun observe(context: Context, changed: (InputSnapshot) -> Unit): AutoCloseable {
        val app = context.applicationContext
        val handler = Handler(Looper.getMainLooper())
        val closed = AtomicBoolean(false)
        val refresh: () -> Unit = { handler.post { if (!closed.get()) changed(snapshot(app)) }; Unit }
        val manager = app.getSystemService(AudioManager::class.java)
        val callback = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = refresh()
            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = refresh()
        }
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }
        manager.registerAudioDeviceCallback(callback, handler)
        prefs(app).registerOnSharedPreferenceChangeListener(listener)
        observers.add(refresh); refresh()
        return AutoCloseable {
            closed.set(true)
            observers.remove(refresh)
            manager.unregisterAudioDeviceCallback(callback)
            prefs(app).unregisterOnSharedPreferenceChangeListener(listener)
        }
    }
    internal fun report(status: InputCaptureStatus) {
        captureStatus = status
        observers.forEach { it() }
    }
}

/** One capture owns this adapter. Automatic never changes communication routing or mode. */
internal class AndroidInputRoute(private val context: Context) : AutoCloseable {
    private val manager = context.getSystemService(AudioManager::class.java)
    val selection = MicrophoneInputs.configured(context)
    private var selected: RecordingInput? = null
    private var guard: ExplicitRouteGuard? = null
    private var mic: AudioRecord? = null
    private var lease: CommunicationLease? = null
    private var communicationId: Int? = null
    private var acquisitionDeadline = 0L
    private val thread = HandlerThread("microphone-route")
    private var handler: Handler? = null
    @Volatile private var armed = false
    private var closed = false
    private var verified = false
    private var capturing = false
    private var lastActual: RecordingInput? = null
    private var registeredDevices = false
    private var registeredRoute = false
    private var registeredCommunication = false
    private val devicesCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.id == selected?.id || it.id == communicationId })
                guard?.invalidate("Selected microphone disconnected. Audio was discarded.")
        }
    }
    private val routingListener = AudioRouting.OnRoutingChangedListener {
        // The event doesn't carry the historical route: a switch away and back is ambiguous.
        if (armed) guard?.onRoutingChanged()
    }
    private val communicationListener = AudioManager.OnCommunicationDeviceChangedListener {
        if (armed && it?.id != communicationId) guard?.invalidate("Bluetooth communication route changed. Audio was discarded.")
    }
    val audioSource: Int get() = if ((selection as? InputSelection.Explicit)?.identity?.type?.let { MicrophoneInputs.bluetooth(it) } == true)
        MediaRecorder.AudioSource.VOICE_COMMUNICATION else MediaRecorder.AudioSource.VOICE_RECOGNITION

    fun prepare(cancelled: () -> Boolean) {
        MicrophoneInputs.report(InputCaptureStatus("acquiring"))
        if (cancelled()) throw RouteFailure("Microphone acquisition cancelled")
        val explicit = selection as? InputSelection.Explicit ?: return
        acquisitionDeadline = SystemClock.elapsedRealtime() + 3000
        MicrophoneInputs.requireBluetoothIfNeeded(context, explicit.identity.type)
        val choice = MicrophoneInputs.resolveSelectable(context, explicit.identity)
        thread.start(); handler = Handler(thread.looper)
        manager.registerAudioDeviceCallback(devicesCallback, handler); registeredDevices = true
        val target = if (choice.bluetooth) {
            // Available communication endpoints need not already have a recording source.
            // AOSP may expose only the active HFP device, not every connected headset.
            val candidates = MicrophoneInputs.communicationDevices(context).filter {
                InputPolicy.identity(MicrophoneInputs.describe(it)) == explicit.identity
            }
            if (candidates.size != 1) throw RouteFailure(
                "No unique Bluetooth communication route is available. " + MicrophoneInputs.bluetoothRoutingNotice,
            )
            val communication = candidates.single()
            communicationId = communication.id
            val routing = object : CommunicationRouting {
                override var mode: Int
                    get() = manager.mode
                    set(value) { manager.mode = value }
                override val deviceId: Int? get() = manager.communicationDevice?.id
                override fun requirePermission() = MicrophoneInputs.requireBluetoothIfNeeded(context, choice.type)
                override fun request(id: Int) = manager.setCommunicationDevice(communication)
                override fun clear() = manager.clearCommunicationDevice()
            }
            lease = CommunicationLease(routing, AudioManager.MODE_NORMAL, AudioManager.MODE_IN_COMMUNICATION)
            manager.addOnCommunicationDeviceChangedListener({ task -> handler!!.post(task) }, communicationListener)
            registeredCommunication = true
            acquireRecordingInput(explicit.identity, activate = { lease!!.acquire(communication.id) }, inputs = {
                MicrophoneInputs.requireBluetoothIfNeeded(context, choice.type)
                MicrophoneInputs.inputs(context)
            }, cancelled = cancelled, now = SystemClock::elapsedRealtime, pause = Thread::sleep,
                timeoutMs = acquisitionTimeRemaining())
        } else {
            InputPolicy.resolve(explicit.identity, MicrophoneInputs.inputs(context))
        }
        selected = target; guard = ExplicitRouteGuard(target)
    }
    private fun acquisitionTimeRemaining() = (acquisitionDeadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)

    fun start(recorder: AudioRecord, cancelled: () -> Boolean, bufferSize: Int) {
        mic = recorder
        selected?.let { target ->
            val device = MicrophoneInputs.devices(context).singleOrNull { it.id == target.id }
                ?: throw RouteFailure("Selected microphone disconnected before recording.")
            if (!recorder.setPreferredDevice(device)) throw RouteFailure("Android rejected the preferred microphone.")
            recorder.addOnRoutingChangedListener(routingListener, handler); registeredRoute = true
        }
        if (cancelled()) throw RouteFailure("Microphone acquisition cancelled")
        recorder.startRecording()
        if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw RouteFailure("Microphone did not start recording")
        if (selected != null) {
            val discard = ByteArray(bufferSize)
            awaitInputRoute(ready = {
                MicrophoneInputs.requireBluetoothIfNeeded(context, selected!!.type)
                // Throw on removal/ambiguity immediately; only initial route mismatch may settle.
                guard!!.check(MicrophoneInputs.inputs(context), selected!!.id)
                val routeWasReady = recorder.routedDevice?.id == selected!!.id && communicationReady()
                val drained = discardPendingInput(
                    { recorder.read(discard, 0, discard.size, AudioRecord.READ_NON_BLOCKING) }, cancelled,
                )
                routeWasReady && recorder.routedDevice?.id == selected!!.id && communicationReady() && drained
            }, cancelled = cancelled, now = SystemClock::elapsedRealtime, pause = Thread::sleep, timeoutMs = acquisitionTimeRemaining())
            drainCallbacks()
            verifyActive()
            armed = true
            verifyActive()
            // Discard anything buffered before monitoring was armed, including callback-drain time.
            if (!discardPendingInput({ recorder.read(discard, 0, discard.size, AudioRecord.READ_NON_BLOCKING) }, cancelled))
                throw RouteFailure("Could not drain startup audio safely. Audio was discarded.")
            verifyActive()
        } else {
            lastActual = recorder.routedDevice?.let { MicrophoneInputs.describeSafely(context, it) }
        }
        capturing = true
        MicrophoneInputs.report(InputCaptureStatus("recording", lastActual))
    }
    private fun communicationReady() = communicationId == null ||
        (manager.communicationDevice?.id == communicationId && manager.mode == AudioManager.MODE_IN_COMMUNICATION)

    /** Call both before and after EVERY read; a failed post-read check discards the entire capture. */
    fun verifyActive() {
        val recorder = mic ?: throw RouteFailure("Recorder unavailable")
        val actual = recorder.routedDevice
        selected?.let {
            MicrophoneInputs.requireBluetoothIfNeeded(context, it.type)
            if (!communicationReady()) guard!!.invalidate("Bluetooth route or audio mode changed. Audio was discarded.")
            guard!!.check(MicrophoneInputs.inputs(context), actual?.id)
        }
        val observed = actual?.let { MicrophoneInputs.describeSafely(context, it) }
        if (capturing && observed != lastActual) MicrophoneInputs.report(InputCaptureStatus("recording", observed))
        lastActual = observed
    }
    private fun drainCallbacks() {
        val callbackHandler = handler ?: return
        val latch = CountDownLatch(1)
        if (!callbackHandler.post { latch.countDown() } || !latch.await(500, TimeUnit.MILLISECONDS))
            throw RouteFailure("Could not verify microphone route events. Audio was discarded.")
    }
    /** Seal while still recording, then close BEFORE networking. */
    fun seal() {
        verifyActive(); drainCallbacks(); verifyActive()
        guard?.seal(MicrophoneInputs.inputs(context), mic?.routedDevice?.id)
        verified = true
        armed = false
    }
    /** After stop/release we validate the sealed actual route, not a fictional live recorder route. */
    fun verifyBeforeUpload() {
        if (!verified) throw RouteFailure("Microphone capture was not verified")
        selected?.let {
            MicrophoneInputs.requireBluetoothIfNeeded(context, it.type)
            // clearCommunicationDevice may legitimately remove the SCO source. Do not require
            // current availability after teardown; validate the sealed capture, not a new route.
            guard!!.verifySealed()
        }
    }
    fun reportTranscribing() = MicrophoneInputs.report(InputCaptureStatus("transcribing", lastActual))
    fun reportFinished() = MicrophoneInputs.report(InputCaptureStatus("finished", lastActual))
    fun reportFailure(message: String) = MicrophoneInputs.report(InputCaptureStatus("failed", lastActual, message))
    override fun close() {
        if (closed) return
        closed = true; armed = false; capturing = false
        // Each cleanup is independent: one framework exception must not skip routing release.
        try {
            if (registeredRoute) mic?.removeOnRoutingChangedListener(routingListener)
        } finally {
            try {
                if (registeredDevices) manager.unregisterAudioDeviceCallback(devicesCallback)
            } finally {
                try {
                    if (registeredCommunication) manager.removeOnCommunicationDeviceChangedListener(communicationListener)
                } finally {
                    try { lease?.close() } finally { if (handler != null) thread.quitSafely() }
                }
            }
        }
    }
}
