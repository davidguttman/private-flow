package dev.privateflow

import android.content.Context
import android.media.*
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Synthesized sounds, so there are no assets to ship. The tone's two notes resolve upward into the chime. */
internal object HeadsetTones {
    const val RATE = 48000
    const val TONE_MS = 900
    const val CHIME_MS = 220
    /** How long the tone plays before the headset leaves its music route: Bluetooth's start-up delay plus one note. */
    const val LEAD_MS = 600L
    /** Microphone audio to drop from the start of the chime: its length plus typical output delay. */
    const val QUIET_MS = 350L

    private fun DoubleArray.note(hz: Double, startMs: Int, level: Double, attack: Double, decay: Double) {
        val start = RATE * startMs / 1000
        for (i in start until size) {
            val t = (i - start) / RATE.toDouble()
            this[i] += level * min(1.0, t / attack) * exp(-t * decay) * (sin(2 * PI * hz * t) + .15 * sin(4 * PI * hz * t))
        }
    }
    /** Fades the last 30 ms to zero, so neither the end nor the loop point clicks. */
    private fun DoubleArray.pcm(): ShortArray {
        val fade = RATE * 30 / 1000.0
        return ShortArray(size) { i -> (this[i] * min(1.0, (size - 1 - i) / fade) * Short.MAX_VALUE).toInt().toShort() }
    }
    /** One loop of the quiet "working on it" pulse. */
    fun connecting() = DoubleArray(RATE * TONE_MS / 1000).apply {
        note(329.63, 0, .3, .015, 9.0); note(493.88, 450, .26, .015, 9.0) // E4, B4
    }.pcm()
    /** "You can talk now". */
    fun ready() = DoubleArray(RATE * CHIME_MS / 1000).apply {
        note(659.26, 0, .3, .006, 16.0); note(987.77, 80, .3, .006, 16.0) // E5, B5
    }.pcm()
}

/** Plays only in the Bluetooth headset [preference] names. A sound that can't play must never break a dictation. */
internal class HeadsetSounds(context: Context, private val preference: InputPreference) {
    private val manager = context.getSystemService(AudioManager::class.java)
    private fun callRoute(device: AudioDeviceInfo?) =
        device != null && MicrophoneInputs.bluetooth(device.type) && device.id == manager.communicationDevice?.id

    private fun track(usage: Int, pcm: ShortArray, output: AudioDeviceInfo? = null): AudioTrack? {
        var track: AudioTrack? = null
        return try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(HeadsetTones.RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2).build().also {
                    track = it
                    check(it.write(pcm, 0, pcm.size) == pcm.size)
                    it.setVolume(0f) // Silent until Android confirms it is routed to the headset.
                    if (output != null) check(it.setPreferredDevice(output))
                }
        } catch (e: Exception) { runCatching { track?.release() }; null }
    }

    /** The headset's music output. Some phones hide or change its address, so accept a single output with the same name. */
    private fun musicOutput(): AudioDeviceInfo? {
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
        fun matches(device: AudioDeviceInfo) = device.address.equals(preference.identity.address, ignoreCase = true)
        val name = manager.availableCommunicationDevices.firstOrNull { MicrophoneInputs.bluetooth(it.type) && matches(it) }?.productName?.toString()
        return outputs.firstOrNull(::matches) ?: outputs.singleOrNull { !name.isNullOrBlank() && it.productName.toString() == name }
    }

    /** Pulses until [block] returns or throws, or the dictation is stopped.
     * Asking for the call route silences the music route at once, and the call route carries nothing until it is
     * up. So if the headset has a music route, let the tone be heard there before [block] starts the switch.
     * A connecting headset moves from its music route to its call route, and each only carries its own kind of
     * audio. Loop one track for each and unmute whichever is really in the headset; the phone speaker stays silent. */
    fun <T> whileConnecting(stopped: () -> Boolean, block: () -> T): T {
        val done = java.util.concurrent.CountDownLatch(1)
        val led = java.util.concurrent.CountDownLatch(1)
        val worker = Thread {
            var music: AudioTrack? = null
            var call: AudioTrack? = null
            try {
                val pcm = HeadsetTones.connecting()
                val output = musicOutput()
                if (output != null) music = track(AudioAttributes.USAGE_MEDIA, pcm, output)
                call = track(AudioAttributes.USAGE_VOICE_COMMUNICATION, pcm)
                listOfNotNull(music, call).forEach { it.setLoopPoints(0, pcm.size, -1); it.play() }
                if (music == null) led.countDown()
                var heardAt = 0L
                do {
                    val inCall = callRoute(call?.routedDevice)
                    call?.setVolume(if (inCall) 1f else 0f)
                    val inMusic = !inCall && music != null && music.routedDevice?.id == output?.id
                    music?.setVolume(if (inMusic) 1f else 0f)
                    if (inMusic && heardAt == 0L) heardAt = SystemClock.elapsedRealtime()
                    if (heardAt != 0L && SystemClock.elapsedRealtime() - heardAt >= HeadsetTones.LEAD_MS) led.countDown()
                } while (!stopped() && !done.await(20, java.util.concurrent.TimeUnit.MILLISECONDS))
            } catch (e: Exception) {
                // Silent connection; the bubble still shows progress.
            } finally {
                led.countDown()
                listOfNotNull(music, call).forEach { runCatching { it.setVolume(0f) }; runCatching { it.release() } }
            }
        }.apply { name = "headset-tone"; isDaemon = true; start() }
        try {
            led.await(HeadsetTones.LEAD_MS + 300, java.util.concurrent.TimeUnit.MILLISECONDS) // Never hold up a dictation for a sound.
            return block()
        } finally {
            done.countDown()
            worker.join(200) // The tone ends before the chime starts.
        }
    }

    /** Call once the headset microphone is live. Returns how many ms of microphone audio to drop. */
    fun ready(): Long {
        val chime = track(AudioAttributes.USAGE_VOICE_COMMUNICATION, HeadsetTones.ready()) ?: return 0
        return try {
            check(callRoute(manager.communicationDevice))
            chime.setPreferredDevice(manager.communicationDevice)
            chime.setVolume(1f); chime.play()
            Thread {
                Thread.sleep(HeadsetTones.CHIME_MS + 500L) // Let a slow headset finish before releasing.
                runCatching { chime.release() }
            }.apply { name = "headset-chime"; isDaemon = true }.start()
            HeadsetTones.QUIET_MS
        } catch (e: Exception) { runCatching { chime.release() }; 0 }
    }
}
