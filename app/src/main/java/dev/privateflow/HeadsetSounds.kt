package dev.privateflow

import android.content.Context
import android.media.*
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/** Synthesized sounds, so there are no assets to ship. The tone's two notes resolve upward into the chime. */
internal object HeadsetTones {
    const val RATE = 48000
    const val TONE_MS = 900
    const val CHIME_MS = 220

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
     * [block] starts immediately: a sound never delays recording. The headset may be silent during the switch itself.
     * A connecting headset moves from its music route to its call route, and each only carries its own kind of
     * audio. Loop one track for each and unmute whichever is really in the headset; the phone speaker stays silent. */
    fun <T> whileConnecting(stopped: () -> Boolean, block: () -> T): T {
        val done = java.util.concurrent.CountDownLatch(1)
        Thread {
            var music: AudioTrack? = null
            var call: AudioTrack? = null
            try {
                val pcm = HeadsetTones.connecting()
                val output = musicOutput()
                if (output != null) music = track(AudioAttributes.USAGE_MEDIA, pcm, output)
                call = track(AudioAttributes.USAGE_VOICE_COMMUNICATION, pcm)
                listOfNotNull(music, call).forEach { it.setLoopPoints(0, pcm.size, -1); it.play() }
                do {
                    val inCall = callRoute(call?.routedDevice)
                    call?.setVolume(if (inCall) 1f else 0f)
                    val inMusic = !inCall && music != null && music.routedDevice?.id == output?.id
                    music?.setVolume(if (inMusic) 1f else 0f)
                } while (!stopped() && !done.await(20, java.util.concurrent.TimeUnit.MILLISECONDS))
            } catch (e: Exception) {
                // Silent connection; the bubble still shows progress.
            } finally {
                listOfNotNull(music, call).forEach { runCatching { it.setVolume(0f) }; runCatching { it.release() } }
            }
        }.apply { name = "headset-tone"; isDaemon = true }.start()
        try { return block() } finally { done.countDown() } // Wakes the tone thread, which stops at once.
    }

    /** Chimes in the background once the headset microphone is live; recording has already started. */
    fun ready() {
        Thread {
            val chime = track(AudioAttributes.USAGE_VOICE_COMMUNICATION, HeadsetTones.ready()) ?: return@Thread
            try {
                val headset = manager.communicationDevice
                check(callRoute(headset))
                chime.setPreferredDevice(headset)
                chime.setVolume(1f); chime.play()
                Thread.sleep(HeadsetTones.CHIME_MS + 500L) // Let a slow headset finish before releasing.
            } catch (e: Exception) {
                // No chime; the bubble still turns green.
            } finally { runCatching { chime.release() } }
        }.apply { name = "headset-chime"; isDaemon = true }.start()
    }
}
