package dev.privateflow

import android.content.Context
import android.media.*
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max

/** One attempt, including Automatic. The capture loop owns the PCM across attempts. */
internal class AndroidCaptureInput(
    private val context: Context,
    private val preference: InputPreference?,
    private val stopped: () -> Boolean,
    private val onActual: (RecordingInput?) -> Unit,
) : CaptureInput {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var mic: AudioRecord? = null
    private var selected: RecordingInput? = null
    private var communicationId: Int? = null
    private var lease: CommunicationLease? = null
    private val thread = HandlerThread("microphone-route")
    private var handler: Handler? = null
    private val routeVersion = AtomicInteger()
    private var consumedVersion = 0
    private val listener = AudioRouting.OnRoutingChangedListener { routeVersion.incrementAndGet() }
    private var registered = false
    private var closed = false
    private var lastActual: RecordingInput? = null

    fun open(): AndroidCaptureInput {
        try {
            val deadline = SystemClock.elapsedRealtime() + 3000
            fun remaining() = (deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            fun checkStopped() { if (stopped()) throw RouteFailure("Microphone acquisition stopped") }
            checkStopped()
            preference?.let { pref ->
                MicrophoneInputs.requireBluetoothIfNeeded(context, pref.identity.type)
                val choice = MicrophoneInputs.resolveSelectable(context, pref.identity)
                selected = if (choice.bluetooth) {
                    val communication = MicrophoneInputs.communicationDevices(context).singleOrNull {
                        InputPolicy.identity(MicrophoneInputs.describe(it)) == pref.identity
                    } ?: throw RouteFailure("Bluetooth communication route unavailable")
                    communicationId = communication.id
                    lease = CommunicationLease(object : CommunicationRouting {
                        override var mode: Int
                            get() = manager.mode
                            set(value) { manager.mode = value }
                        override val deviceId: Int? get() = manager.communicationDevice?.id
                        override fun requirePermission() = MicrophoneInputs.requireBluetoothIfNeeded(context, choice.type)
                        override fun request(id: Int) = manager.setCommunicationDevice(communication)
                        override fun clear() = manager.clearCommunicationDevice()
                    }, AudioManager.MODE_NORMAL, AudioManager.MODE_IN_COMMUNICATION,
                        stopped = stopped, now = SystemClock::elapsedRealtime)
                    acquireRecordingInput(pref.identity, { checkStopped(); lease!!.acquire(communication.id) },
                        { MicrophoneInputs.inputs(context) }, stopped, SystemClock::elapsedRealtime, Thread::sleep, remaining())
                } else InputPolicy.resolve(pref.identity, MicrophoneInputs.inputs(context))
            }
            checkStopped()
            val source = if (selected?.bluetooth == true) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                else MediaRecorder.AudioSource.VOICE_RECOGNITION
            val size = max(4096, AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT))
            if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED)
                throw RouteFailure("Microphone permission is required")
            val recorder = AudioRecord(source, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, size)
            mic = recorder
            if (recorder.state != AudioRecord.STATE_INITIALIZED) throw RouteFailure("Microphone unavailable")
            selected?.let { target ->
                val device = MicrophoneInputs.devices(context).singleOrNull { it.id == target.id }
                    ?: throw RouteFailure("Preferred microphone disconnected")
                if (!recorder.setPreferredDevice(device)) throw RouteFailure("Android rejected the preferred microphone")
            }
            thread.start(); handler = Handler(thread.looper)
            recorder.addOnRoutingChangedListener(listener, handler); registered = true
            checkStopped()
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) throw RouteFailure("Microphone did not start")
            val discard = ByteArray(size)
            awaitInputRoute(ready = {
                val ready = routeMatches()
                val drained = discardPendingInput({ recorder.read(discard, 0, discard.size, AudioRecord.READ_NON_BLOCKING) }, stopped)
                ready && routeMatches() && drained
            }, cancelled = stopped, now = SystemClock::elapsedRealtime, pause = Thread::sleep, timeoutMs = remaining())
            consumedVersion = routeVersion.get()
            checkStopped()
            reportActual()
            return this
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    private fun routeMatches(): Boolean {
        val actual = mic?.routedDevice ?: return false
        val target = selected ?: return true // Automatic follows Android without any mode/device writes.
        MicrophoneInputs.requireBluetoothIfNeeded(context, target.type)
        val resolved = InputPolicy.resolve(preference!!.identity, MicrophoneInputs.inputs(context))
        return resolved.id == target.id && actual.id == target.id &&
            (communicationId == null || (manager.communicationDevice?.id == communicationId && manager.mode == AudioManager.MODE_IN_COMMUNICATION))
    }
    private fun reportActual() {
        val observed = mic?.routedDevice?.let { MicrophoneInputs.describeSafely(context, it) }
        if (observed != lastActual) { lastActual = observed; onActual(observed) }
    }
    override fun read(buffer: ByteArray): Int {
        if (stopped()) return 0
        val recorder = mic ?: throw RouteFailure("Recorder unavailable")
        if (!routeMatches()) {
            if (selected != null) throw RouteFailure("Microphone route changed")
            // Android Automatic can briefly have no route while Android switches devices.
            // The outer two-second no-data deadline bounds this wait without reopening.
            routeVersion.incrementAndGet()
            reportActual()
            return 0
        }
        val beforeId = recorder.routedDevice?.id
        val version = routeVersion.get()
        if (version != consumedVersion) {
            // A redundant notification does not throw away the dictation. Drain transition audio.
            val drained = discardPendingInput({ recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING) }, stopped)
            if (!routeMatches()) {
                if (selected != null) throw RouteFailure("Microphone route changed")
                routeVersion.incrementAndGet()
                reportActual()
                return 0
            }
            if (drained) consumedVersion = version
            reportActual()
            return 0
        }
        val n = recorder.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
        if (!routeMatches()) {
            if (selected != null) throw RouteFailure("Microphone route changed")
            reportActual()
            routeVersion.incrementAndGet()
            return 0
        }
        reportActual()
        // Do not retain a buffer straddling an observed route change or delayed callback.
        if (beforeId != recorder.routedDevice?.id) routeVersion.incrementAndGet()
        return if (version != routeVersion.get()) 0 else n
    }
    override fun close() {
        if (closed) return
        closed = true
        // Cleanup actions are independent; a driver exception must not leave our routing pinned.
        runCatching { if (registered) mic?.removeOnRoutingChangedListener(listener) }
        runCatching { mic?.stop() }
        runCatching { mic?.release() }; mic = null
        try { lease?.close() } finally { if (handler != null) thread.quitSafely() }
    }
}
