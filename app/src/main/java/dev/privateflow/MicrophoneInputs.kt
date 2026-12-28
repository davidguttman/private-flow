package dev.privateflow

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.media.*
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

data class InputCaptureStatus(val phase: String = "idle", val actual: RecordingInput? = null, val error: String? = null, val detail: String? = null)
data class InputSnapshot(
    val configured: List<InputPreference>,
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
    @Synchronized fun configured(context: Context): List<InputPreference> {
        val prefs = prefs(context)
        val legacy = if (prefs.getBoolean("explicit", false)) InputPreference(
            InputIdentity(prefs.getInt("type", -1), prefs.getString("address", "") ?: ""),
            prefs.getString("label", null) ?: "Remembered microphone",
        ) else null
        val values = PreferenceOrder.decode(prefs.getString("order_v1", null), legacy)
        if (!prefs.contains("order_v1")) save(context, values)
        return values
    }
    @Synchronized fun save(context: Context, preferences: List<InputPreference>) {
        // Preserve remembered disconnected entries; only adding a new entry needs live eligibility.
        prefs(context).edit().putString("order_v1", PreferenceOrder.encode(preferences))
            .remove("explicit").remove("type").remove("address").remove("label").apply()
    }
    @Synchronized fun add(context: Context, identity: InputIdentity) {
        requireBluetoothIfNeeded(context, identity.type)
        val choice = resolveSelectable(context, identity)
        save(context, PreferenceOrder.add(configured(context), InputPreference(identity, choice.baseName())))
    }
    private const val COVER_GAP = "cover_connect_gap"
    /** Record on the phone microphone while a Bluetooth preference connects. Off: wait for it instead. */
    fun coversConnectGap(context: Context) = prefs(context).getBoolean(COVER_GAP, true)
    fun setCoversConnectGap(context: Context, on: Boolean) = prefs(context).edit().putBoolean(COVER_GAP, on).apply()
    private const val HEADSET_SOUNDS = "headset_sounds"
    /** A tone while a Bluetooth preference connects, then a chime. They mean "wait", so they replace gap coverage. */
    fun playsHeadsetSounds(context: Context) = prefs(context).getBoolean(HEADSET_SOUNDS, false)
    fun setPlaysHeadsetSounds(context: Context, on: Boolean) = prefs(context).edit().putBoolean(HEADSET_SOUNDS, on).apply()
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
    private fun choices(context: Context, permissionNeeded: Boolean) = InputPolicy.choices(
        runCatching { inputs(context) }.getOrDefault(emptyList()),
        runCatching { communicationDevices(context).map { describeSafely(context, it) } }.getOrDefault(emptyList()),
        permissionNeeded,
    )
    internal fun resolveSelectable(context: Context, identity: InputIdentity): RecordingInput {
        val choices = choices(context, !hasBluetoothPermission(context))
        if (bluetooth(identity.type) && choices.none { it.identity == identity })
            throw RouteFailure("Selected Bluetooth microphone is not offered by Android. $bluetoothRoutingNotice")
        return InputPolicy.requireSelectable(identity, choices)
    }
    fun snapshot(context: Context): InputSnapshot {
        val permissionNeeded = !hasBluetoothPermission(context)
        return InputSnapshot(configured(context), choices(context, permissionNeeded), permissionNeeded, captureStatus)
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
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key != COVER_GAP && key != HEADSET_SOUNDS) refresh() // The switch already shows the change; rebuilding would cut the animation.
        }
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
