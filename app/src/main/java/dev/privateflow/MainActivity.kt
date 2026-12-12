package dev.privateflow

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.*
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var micButton: Button
    private var micDialog: android.app.AlertDialog? = null
    private var micRows: LinearLayout? = null
    private var micObserver: AutoCloseable? = null

    private fun renderMicrophones(snapshot: InputSnapshot) {
        val preferences = snapshot.configured
        val name = preferences.firstOrNull()?.displayName() ?: "Android Automatic"
        micButton.text = "Microphone preference: $name" + if (preferences.isNotEmpty()) " → fallback" else ""
        val rows = micRows ?: return
        rows.removeAllViews()
        fun label(title: String) { rows.addView(TextView(this).apply { text = title; setPadding(0, 12, 0, 12) }) }
        fun row(title: String, enabled: Boolean = true, action: () -> Unit) {
            rows.addView(Button(this).apply { text = title; isAllCaps = false; isEnabled = enabled; setOnClickListener { action() } })
        }
        fun save(values: List<InputPreference>) { MicrophoneInputs.save(this, values) }
        val capture = snapshot.capture
        label(capture.detail ?: when (capture.phase) {
            "idle" -> "Not recording. Preferences apply to the next dictation."
            "failed" -> capture.error ?: "Recording unavailable"
            "cancelled" -> "Recording cancelled"
            else -> capture.phase.replaceFirstChar { it.uppercase() } +
                (capture.actual?.let { " · Last used: " + it.displayName() } ?: "")
        })
        label("Preference order — first usable microphone wins")
        preferences.forEachIndexed { index, pref ->
            val matches = snapshot.choices.filter { it.identity == pref.identity }
            val reason = when {
                MicrophoneInputs.bluetooth(pref.identity.type) && snapshot.bluetoothPermissionNeeded -> "Nearby devices permission needed; skipped for now"
                matches.isEmpty() -> "Disconnected or not offered by Android; remembered"
                matches.size != 1 -> "Ambiguous identity; skipped for now"
                else -> matches.single().unavailableReason ?: "Available"
            }
            label("${index + 1}. ${pref.displayName()} · $reason")
            val controls = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            fun control(title: String, enabled: Boolean = true, action: () -> Unit) {
                controls.addView(Button(this).apply {
                    text = title; isAllCaps = false; isEnabled = enabled
                    contentDescription = "$title ${pref.displayName()}"
                    setOnClickListener { action() }
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            control("Move up", index > 0) { save(PreferenceOrder.move(preferences, index, -1)) }
            control("Move down", index < preferences.lastIndex) { save(PreferenceOrder.move(preferences, index, 1)) }
            control("Remove") { save(PreferenceOrder.remove(preferences, pref.identity)) }
            rows.addView(controls)
        }
        label("${preferences.size + 1}. Android Automatic — always the final fallback. Android chooses the input.")
        if (preferences.isNotEmpty()) row("Use only Automatic (clear preferences)") { save(emptyList()) }
        label("Add a microphone preference")
        for (choice in snapshot.choices.sortedByDescending { it.input.builtIn }) {
            val id = choice.identity
            if (preferences.any { it.identity == id }) continue
            row("Add: " + choice.input.displayName() + (choice.unavailableReason?.let { " · $it" } ?: ""), id != null && choice.unavailableReason == null) {
                try { if (id != null) MicrophoneInputs.add(this, id) }
                catch (e: RouteFailure) { toast(e.message ?: "Microphone unavailable") }
            }
        }
        if (snapshot.bluetoothPermissionNeeded) row("Allow nearby devices to see Bluetooth microphones") {
            requestPermissions(arrayOf(MicrophoneInputs.bluetoothPermission), 42)
        }
        label(snapshot.bluetoothRoutingNotice)
        row("Refresh microphones") { renderMicrophones(MicrophoneInputs.snapshot(this)) }
        row("Bluetooth settings") { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
    }

    private fun pickMicrophone() {
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32,12,32,12) }
        micRows = rows
        renderMicrophones(MicrophoneInputs.snapshot(this))
        micDialog = android.app.AlertDialog.Builder(this).setTitle("Microphone")
            .setMessage("Try microphones from top to bottom, then Android Automatic. Missing or unusable devices are skipped. If a microphone disconnects, earlier audio is kept while the next option starts. Changes apply next time.")
            .setView(ScrollView(this).apply { addView(rows) }).setNegativeButton("Close", null).create()
        micDialog?.setOnDismissListener { micRows = null; micDialog = null }
        micDialog?.show()
    }
    override fun onStart() {
        super.onStart()
        micObserver = MicrophoneInputs.observe(this, ::renderMicrophones)
    }
    override fun onStop() { micObserver?.close(); micObserver = null; super.onStop() }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 42) renderMicrophones(MicrophoneInputs.snapshot(this))
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        window.statusBarColor = Color.rgb(250,249,239)
        window.navigationBarColor = Color.rgb(250,249,239)
        val prefs = getSharedPreferences("connection", MODE_PRIVATE)
        val body = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(28,64,28,30); setBackgroundColor(Color.rgb(250,249,239)) }
        val scroll=ScrollView(this).apply { addView(body) }; setContentView(scroll)
        body.setOnApplyWindowInsetsListener { v,insets -> val bars=insets.getInsets(WindowInsets.Type.systemBars());v.setPadding(28,bars.top+40,28,bars.bottom+30);insets }
        fun label(text:String, size:Float=16f)=TextView(this).apply { this.text=text; textSize=size; setTextColor(Color.rgb(25,25,25)); setPadding(0,12,0,12); body.addView(this) }
        label("Private Flow",36f).setTypeface(null,Typeface.BOLD)
        label("Your voice. Your machine.",20f)
        label("Keep your keyboard. Tap the floating bubble, speak, then tap ✓ to insert your words.")
        status=label("",14f)
        fun button(text:String, action:()->Unit) { body.addView(Button(this).apply { this.text=text; isAllCaps=false; setOnClickListener { action() } }) }
        button("1 · Allow microphone") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.POST_NOTIFICATIONS),1) }
        button("2 · Allow floating bubble") { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:$packageName"))) }
        button("3 · Enable Private Flow accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        micButton = Button(this).apply { isAllCaps = false; text = "Microphone"; setOnClickListener { pickMicrophone() } }
        body.addView(micButton)
        label("Bubble appearance",22f)
        val appearance=getSharedPreferences("appearance",MODE_PRIVATE)
        val preview=object:View(this) {
            private val paint=Paint(Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas:Canvas) {
                val scale=floatArrayOf(.7f,.85f,1f,1.15f)[appearance.getInt("size",1).coerceIn(0,3)]
                val d=resources.displayMetrics.density*scale
                canvas.save();canvas.translate(width/2f-26*d,height/2f-26*d);canvas.scale(d,d)
                paint.color=Color.rgb(234,205,246);paint.alpha=appearance.getInt("opacity",100).coerceIn(20,100)*255/100
                canvas.drawRoundRect(2f,2f,50f,50f,17f,17f,paint)
                paint.color=Color.rgb(28,22,31);paint.alpha=appearance.getInt("opacity",100).coerceIn(20,100)*255/100;paint.strokeWidth=2f;paint.strokeCap=Paint.Cap.ROUND
                floatArrayOf(9f,17f,12f,7f,20f).forEachIndexed { i,h -> canvas.drawLine(18f+i*4,26f-h/2,18f+i*4,26f+h/2,paint) }
                canvas.restore()
            }
        }
        body.addView(preview,LinearLayout.LayoutParams(-1,(84*resources.displayMetrics.density).toInt()))
        fun updateAppearance() { preview.invalidate();FlowAccessibilityService.instance?.refreshAppearance() }
        val sizes=intArrayOf(70,85,100,115)
        val sizeLabel=label("Bubble size: ${sizes[appearance.getInt("size",1).coerceIn(0,3)]}%")
        body.addView(SeekBar(this).apply {
            contentDescription="Bubble size";max=3;progress=appearance.getInt("size",1).coerceIn(0,3)
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar:SeekBar?,value:Int,fromUser:Boolean) { appearance.edit().putInt("size",value).apply();sizeLabel.text="Bubble size: ${sizes[value]}%";updateAppearance() }
                override fun onStartTrackingTouch(bar:SeekBar?) {}
                override fun onStopTrackingTouch(bar:SeekBar?) {}
            })
        })
        val opacityLabel=label("Opacity: ${appearance.getInt("opacity",100)}%")
        body.addView(SeekBar(this).apply {
            contentDescription="Bubble opacity";min=20;max=100;progress=appearance.getInt("opacity",100).coerceIn(20,100)
            setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar:SeekBar?,value:Int,fromUser:Boolean) { appearance.edit().putInt("opacity",value).apply();opacityLabel.text="Opacity: $value%";updateAppearance() }
                override fun onStartTrackingTouch(bar:SeekBar?) {}
                override fun onStopTrackingTouch(bar:SeekBar?) {}
            })
        })
        body.addView(Switch(this).apply {
            text="Shrink to a dot after 5 seconds";isChecked=appearance.getBoolean("shrink",true)
            setOnCheckedChangeListener { _,enabled -> appearance.edit().putBoolean("shrink",enabled).apply();updateAppearance() }
        })
        label("Changes save automatically and apply to the floating bubble immediately.",14f)
        label("Connect your computer",22f)
        val url=EditText(this).apply { hint="http://100.x.x.x:8767"; setSingleLine(); inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; setText(prefs.getString("url","")); body.addView(this) }
        val token=EditText(this).apply { hint="Pairing code"; setSingleLine(); inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD; body.addView(this) }
        button("Pair with computer") {
            val endpoint=url.text.toString().trim().trimEnd('/')
            try { Bridge.validateEndpoint(endpoint) } catch(e:Exception) { toast(e.message ?: "Invalid address"); return@button }
            val code=token.text.toString().trim()
            if(code.isEmpty()) { toast("Enter the pairing code shown on your computer"); return@button }
            Thread {
                try {
                    val result=Bridge.request(endpoint,"/pair",JSONObject().put("code",code).toString().toByteArray(),null,"application/json")
                    val auth=JSONObject(result).getString("token")
                    prefs.edit().putString("url",endpoint).putString("token",auth).apply()
                    runOnUiThread { token.setText(""); toast("Paired. Speech stays on your computer."); refresh() }
                } catch(e:Exception) { runOnUiThread { toast(e.message ?: "Pairing failed") } }
            }.start()
        }
        button("Check connection") {
            Thread { try { Bridge.health(this); runOnUiThread { toast("Connected to your private Voxtype bridge") } } catch(e:Exception) { runOnUiThread { toast(e.message ?: "Not connected") } } }.start()
        }
        button("Try dictation") { startActivity(Intent(this,TestEditorActivity::class.java)) }
        label("No cloud fallback. No analytics. Recordings are discarded after transcription. Your computer must be awake and reachable through Tailscale.",14f)
    }
    override fun onResume() { super.onResume(); refresh() }
    private fun refresh() { if(!::status.isInitialized)return; status.text="Microphone: ${if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED) "✓" else "needed"}    Bubble: ${if(Settings.canDrawOverlays(this)) "✓" else "needed"}\nAccessibility: ${if(FlowAccessibilityService.instance!=null) "✓" else "needed"}    Paired: ${if(getSharedPreferences("connection",0).contains("token")) "✓" else "not yet"}" }
    private fun toast(s:String)=Toast.makeText(this,s,Toast.LENGTH_LONG).show()
}

class TestEditorActivity : Activity() {
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        val layout=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(28,70,28,28); setBackgroundColor(Color.rgb(250,249,239)) }
        layout.addView(TextView(this).apply { text="Try your private dictation"; textSize=26f; setPadding(0,0,0,24) })
        layout.addView(EditText(this).apply { hint="Tap here, then tap the bubble"; id=View.generateViewId(); minLines=6; gravity=48; inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; textSize=20f },LinearLayout.LayoutParams(-1,-2))
        setContentView(layout)
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        layout.setOnApplyWindowInsetsListener { v,insets -> val bars=insets.getInsets(WindowInsets.Type.systemBars());v.setPadding(28,bars.top+40,28,bars.bottom+28);insets }
    }
}
