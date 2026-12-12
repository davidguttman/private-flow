package dev.privateflow

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.*
import android.os.*
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class CaptureService:Service() {
    companion object { var instance:CaptureService?=null }
    @Volatile private var active=false
    @Volatile private var recording=false
    @Volatile private var cancelled=false
    private var recorder:AudioRecord?=null
    private var generation=0
    override fun onBind(intent:Intent?)=null
    override fun onStartCommand(intent:Intent?, flags:Int, startId:Int):Int {
        if(active) { FlowAccessibilityService.instance?.let { it.failed("Previous recording is still finishing. Try again shortly.",it.currentGeneration()) };return START_NOT_STICKY };active=true
        instance=this;generation=FlowAccessibilityService.instance?.currentGeneration()?:0
        val manager=getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(NotificationChannel("dictation","Private dictation",NotificationManager.IMPORTANCE_LOW))
        val notification=Notification.Builder(this,"dictation").setContentTitle("Private Flow is listening").setContentText("Tap the bubble's checkmark to finish or X to cancel.").setSmallIcon(android.R.drawable.ic_btn_speak_now).build()
        startForeground(1,notification,ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        recording=true;cancelled=false
        Thread { capture() }.start()
        return START_NOT_STICKY
    }
    fun finish(cancel:Boolean) { if(cancel)cancelled=true;recording=false }
    private fun capture() {
        var inputRoute:AndroidInputRoute?=null
        try {
            if(checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)!=android.content.pm.PackageManager.PERMISSION_GRANTED)error("Microphone permission is required")
            val route=AndroidInputRoute(this);inputRoute=route
            val pcm=ByteArrayOutputStream()
            try {
                route.prepare { cancelled || !recording }
                val size=max(4096,AudioRecord.getMinBufferSize(16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT))
                val mic=AudioRecord(route.audioSource,16000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,size)
                recorder=mic
                require(mic.state==AudioRecord.STATE_INITIALIZED) { "Microphone unavailable" }
                val buffer=ByteArray(size)
                route.start(mic,{ cancelled || !recording },size)
                val limit=16000*2*300
                var lastRead=SystemClock.elapsedRealtime()
                while(recording && pcm.size()<limit) {
                    route.verifyActive()
                    // Nonblocking reads keep cancellation/route loss bounded even if the driver stalls.
                    val n=mic.read(buffer,0,buffer.size,AudioRecord.READ_NON_BLOCKING)
                    route.verifyActive()
                    if(n<0)error("Microphone read failed ($n)")
                    if(n>0) {
                        lastRead=SystemClock.elapsedRealtime()
                        pcm.write(buffer,0,n)
                        var energy=0.0
                        for(i in 0 until n-1 step 2) { val s=((buffer[i].toInt() and 255) or (buffer[i+1].toInt() shl 8)).toShort().toDouble();energy+=s*s }
                        FlowAccessibilityService.instance?.amplitude=(sqrt(energy/(n/2))/5000).toFloat()
                    } else {
                        if(SystemClock.elapsedRealtime()-lastRead>2000)error("Microphone stopped providing audio")
                        Thread.sleep(10)
                    }
                }
                if(!cancelled)route.seal()
            } finally {
                // Release hardware and our communication request BEFORE any network request,
                // including errors, cancellation, short recordings and failed route acquisition.
                try {
                    runCatching { recorder?.stop() }
                    // Remove listeners while AudioRecord is still initialized.
                    route.close()
                } finally {
                    try { recorder?.release() } finally { recorder=null }
                }
            }
            if(!cancelled) {
                route.verifyBeforeUpload()
                if(checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)==android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(1,
                        Notification.Builder(this,"dictation").setContentTitle("Transcribing on your computer")
                            .setContentText("Recording stopped. Waiting for your private transcript.")
                            .setSmallIcon(android.R.drawable.ic_btn_speak_now).build())
                }
                Handler(Looper.getMainLooper()).post { FlowAccessibilityService.instance?.finish() }
                val data=pcm.toByteArray()
                require(data.size>=3200) { "Recording too short — try again" }
                val header=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                header.put("RIFF".toByteArray()).putInt(36+data.size).put("WAVEfmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(16000).putInt(32000).putShort(2).putShort(16).put("data".toByteArray()).putInt(data.size)
                if(!cancelled) {
                    route.verifyBeforeUpload()
                    route.reportTranscribing()
                    val text=Bridge.transcribe(this,header.array()+data)
                    if(!cancelled)FlowAccessibilityService.instance?.captured(text,generation)
                }
                route.reportFinished()
            }
        } catch(e:Exception) {
            // RouteFailure text is our static diagnostic, never audio, device addresses, names,
            // transcript text, or bridge response bodies. Other exceptions log only their class.
            android.util.Log.w("PrivateFlowCapture", if(e is RouteFailure) "Route rejected: "+e.message else "Capture failed: "+e.javaClass.simpleName)
            inputRoute?.reportFailure(e.message?:"Dictation failed")
            if(!cancelled)FlowAccessibilityService.instance?.failed(e.message?:"Dictation failed",generation)
        } finally {
            runCatching { recorder?.stop() };runCatching { recorder?.release() };recorder=null
            runCatching { inputRoute?.close() };recording=false
            if(cancelled)MicrophoneInputs.report(InputCaptureStatus("cancelled"))
            Handler(Looper.getMainLooper()).post { stopForeground(STOP_FOREGROUND_REMOVE);stopSelf() }
        }
    }
    override fun onDestroy() { cancelled=true;recording=false;active=false;instance=null;super.onDestroy() }
}
