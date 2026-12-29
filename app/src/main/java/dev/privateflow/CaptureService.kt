package dev.privateflow

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class CaptureService:Service() {
    companion object { var instance:CaptureService?=null }
    @Volatile private var active=false
    @Volatile private var recording=false
    @Volatile private var cancelled=false
    private var generation=0
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?, flags:Int, startId:Int):Int {
        if(active) { FlowAccessibilityService.instance?.let { it.failed("Previous recording is still finishing. Try again shortly.",it.currentGeneration()) };return START_NOT_STICKY };active=true
        instance=this;generation=FlowAccessibilityService.instance?.currentGeneration()?:0
        val manager=getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel("dictation","Private dictation",NotificationManager.IMPORTANCE_LOW))
        startForeground(1,notification("Preparing microphone", "Trying your preferences, then Android Automatic."),ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        recording=true;cancelled=false
        Thread { capture() }.start()
        return START_NOT_STICKY
    }
    private fun notification(title: String, detail: String) = Notification.Builder(this,"dictation")
        .setContentTitle(title).setContentText(detail).setStyle(Notification.BigTextStyle().bigText(detail))
        .setSmallIcon(android.R.drawable.ic_btn_speak_now)
        // Android otherwise holds this back for up to 10 s, longer than many dictations.
        .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build()
    private fun notifyStatus(title: String, detail: String) {
        if(checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED)
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(1, notification(title, detail))
    }
    fun finish(cancel:Boolean) { if(cancel)cancelled=true;recording=false }
    private fun capture() {
        var lastActual: RecordingInput? = null
        var upload: StreamingUpload? = null
        try {
            if(checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED)error("Microphone permission is required")
            val computer = Connections.read(getSharedPreferences("connection", MODE_PRIVATE)).active
                ?: error("Pair your computer in Private Flow first")
            val preferences = MicrophoneInputs.configured(this) // Changes apply to the next dictation.
            // Connect while the microphone starts. Falls back to one upload after Done.
            val live = Bridge.stream(this, computer); upload = live
            val sounds = MicrophoneInputs.playsHeadsetSounds(this)
            val coverGap = !sounds && MicrophoneInputs.coversConnectGap(this)
            var recorded = false
            fun headsetSounds(pref: InputPreference?) =
                if (sounds && !recorded && pref != null && MicrophoneInputs.bluetooth(pref.identity.type)) HeadsetSounds(this, pref) else null
            var fallback = false
            var current: InputPreference? = null
            fun indicate(status: String) { FlowAccessibilityService.instance?.micIndicator = if (preferences.isEmpty()) "" else status }
            val data = captureRanked(preferences,
                eligible = { pref ->
                    MicrophoneInputs.requireBluetoothIfNeeded(this, pref.identity.type)
                    MicrophoneInputs.resolveSelectable(this, pref.identity)
                    true
                },
                open = { pref, stopped ->
                    val input = AndroidCaptureInput(this, pref, stopped) { actual ->
                        lastActual = actual
                        if (actual != null) indicate(if (!fallback && current != null) "preferred" else "fallback")
                        val detail = (if (fallback) "Fallback · " else "") +
                            (actual?.let { "Using: " + it.displayName() } ?: "Waiting for Android to report the microphone")
                        MicrophoneInputs.report(InputCaptureStatus(if (actual == null) "acquiring" else "recording", actual, detail = detail))
                        notifyStatus("Private Flow is listening", detail + ". Tap ✓ to finish or X to cancel.")
                    }
                    headsetSounds(pref)?.whileConnecting(stopped) { input.open() } ?: input.open()
                }, stopped = { !recording }, cancelled = { cancelled },
                onAttempt = { pref, isFallback ->
                    fallback = isFallback; current = pref
                    indicate("connecting")
                    FlowAccessibilityService.instance?.amplitude = 0f
                    val detail = (if (isFallback) "Switching to next option: " else "Trying: ") +
                        (pref?.displayName() ?: "Android Automatic") + ". Earlier audio is kept."
                    MicrophoneInputs.report(InputCaptureStatus("acquiring", detail = detail))
                    notifyStatus("Preparing microphone", detail)
                },
                onAudio = { buffer, n ->
                    var energy=0.0
                    for(i in 0 until n-1 step 2) { val s=((buffer[i].toInt() and 255) or (buffer[i+1].toInt() shl 8)).toShort().toDouble();energy+=s*s }
                    if (n > 0) FlowAccessibilityService.instance?.amplitude=(sqrt(energy/(n/2))/5000).toFloat()
                }, now = SystemClock::elapsedRealtime,
                // Bluetooth headsets take ~0.5–3 s to switch into call mode before their mic delivers audio.
                // Unless turned off, record from the phone mic meanwhile so the first words aren't lost.
                needsBridge = { pref -> coverGap && MicrophoneInputs.bluetooth(pref.identity.type) },
                openBridge = { stopped -> AndroidCaptureInput(this, null, stopped) { }.open() },
                onBridge = { covering ->
                    if (covering) {
                        indicate("covering")
                        val name = current?.displayName() ?: "your microphone"
                        MicrophoneInputs.report(InputCaptureStatus("acquiring", detail = "Recording on the phone microphone while $name connects"))
                        notifyStatus("Private Flow is listening", "Recording on the phone microphone while $name connects. Your first words are kept.")
                    }
                },
                onPcm = live::append,
                onReady = { pref, first ->
                    recorded = !first
                    headsetSounds(pref)?.ready()
                    recorded = true // Switching microphones mid-dictation stays quiet.
                },
            )
            // All recorder/communication leases are closed before any network request.
            recording = false
            val done = SystemClock.elapsedRealtime()
            if(!cancelled) {
                require(data.size>=3200) { "Recording too short — try again" }
                notifyStatus("Transcribing on your computer", "Recording stopped. Waiting for your private transcript.")
                Handler(Looper.getMainLooper()).post { if (!cancelled) FlowAccessibilityService.instance?.finish() }
                val header=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray()).putInt(36+data.size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16).put("data".toByteArray()).putInt(data.size)
                if(!cancelled) {
                    MicrophoneInputs.report(InputCaptureStatus("transcribing", lastActual))
                    val removeFillers=getSharedPreferences("transcript",MODE_PRIVATE).getBoolean("remove_fillers",true)
                    val text=TranscriptCleanup.clean(live.finish(data.size, { cancelled }) { Bridge.transcribe(this,computer,header.array()+data) },removeFillers)
                    // Durations only.
                    android.util.Log.i("PrivateFlowCapture", "Transcript ${SystemClock.elapsedRealtime()-done} ms after Done for ${data.size/32} ms of audio")
                    if(!cancelled)FlowAccessibilityService.instance?.captured(text,generation)
                }
                MicrophoneInputs.report(InputCaptureStatus("finished", lastActual))
            }
        } catch(e:Exception) {
            // Never log names, addresses, audio, transcripts, or bridge response bodies.
            android.util.Log.w("PrivateFlowCapture", "Capture failed: "+e.javaClass.simpleName)
            MicrophoneInputs.report(InputCaptureStatus("failed", lastActual, e.message?:"Dictation failed"))
            if(!cancelled)FlowAccessibilityService.instance?.failed(e.message?:"Dictation failed",generation)
        } finally {
            upload?.abort()
            recording=false
            if(cancelled)MicrophoneInputs.report(InputCaptureStatus("cancelled"))
            Handler(Looper.getMainLooper()).post { stopForeground(STOP_FOREGROUND_REMOVE);stopSelf() }
        }
    }
    override fun onDestroy() { cancelled=true;recording=false;active=false;instance=null;super.onDestroy() }
}
