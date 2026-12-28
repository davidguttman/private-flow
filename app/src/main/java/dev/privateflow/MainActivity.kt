package dev.privateflow

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.*
import org.json.JSONObject

class MainActivity : Activity() {
    private val ui by lazy { Ui(this) }
    private lateinit var setupCard: LinearLayout
    private lateinit var connectionCard: LinearLayout
    private lateinit var micSummary: TextView
    private lateinit var tryButton: Button
    private var micDialog: Dialog? = null
    private var micRows: LinearLayout? = null
    private var micObserver: AutoCloseable? = null
    private var connectionState = "unchecked" // unchecked | checking | ok | failed
    private var checkGeneration = 0
    private var pairing = false
    private var pairError: String? = null
    private var showPairForm = false
    private var showManual = false
    private var typedUrl: String? = null
    private var typedCode = ""
    private fun EditText.doAfter(changed: (String) -> Unit) = addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(e: android.text.Editable?) { changed(e?.toString().orEmpty()) }
    })

    private val connection get() = getSharedPreferences("connection", MODE_PRIVATE)
    private val paired get() = Connections.read(connection).active != null
    private fun micGranted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Palette.paper; window.navigationBarColor = Palette.paper
        if (savedInstanceState == null && !SetupActivity.isDone(this) && !(paired && micGranted() && FlowAccessibilityService.instance != null))
            startActivity(Intent(this, SetupActivity::class.java))
        val body = ui.column().apply { setBackgroundColor(Palette.paper) }
        val scroll = ScrollView(this).apply { setBackgroundColor(Palette.paper); isFillViewport = true; isVerticalScrollBarEnabled = false; addView(body) }
        // Root keeps content out from under the status bar; the scroll clips below it.
        val root = FrameLayout(this).apply { setBackgroundColor(Palette.paper); addView(scroll) }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            v.setPadding(0, bars.top, 0, 0)
            body.setPadding(ui.dp(20), ui.dp(24), ui.dp(20), bars.bottom + ui.dp(32)); insets
        }
        with(ui) {
            // Hero
            val brand = row()
            brand.add(BubbleGlyph(this@MainActivity), lp(dp(30), dp(30)))
            brand.add(TextView(this@MainActivity).apply {
                textSize = 22f; setTextColor(Palette.ink); letterSpacing = -.01f
                text = android.text.SpannableStringBuilder().apply {
                    append("Private", android.text.style.TypefaceSpan(Fonts.get(this@MainActivity, 600, true)), 0)
                    append(" flow", android.text.style.TypefaceSpan(Fonts.get(this@MainActivity, 500, true, italic = true)), 0)
                    setSpan(android.text.style.ForegroundColorSpan(Palette.lavender), 8, 12, 0)
                }
                contentDescription = "Private Flow"
            }, lp(-2, -2, start = 10))
            body.add(brand)
            body.add(text("Your voice.\nYour machine.", 32f, Palette.ink, 600, serif = true).apply { setLineSpacing(0f, .92f); includeFontPadding = false; letterSpacing = -.015f }, lp(top = 34))
            body.add(text("Keep your keyboard. Tap the bubble in any text field, speak, then tap ✓. Your words land at the cursor.", 15f, Palette.muted).apply { setLineSpacing(0f, 1.4f) }, lp(top = 12))
            tryButton = pill("Try dictation") { startActivity(Intent(this@MainActivity, TestEditorActivity::class.java)) }
            body.add(tryButton, lp(-1, -2, top = 24))

            // Setup
            body.add(heading("Setup"), lp(top = 36, bottom = 12))
            setupCard = card().apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
            body.add(setupCard)

            // Computer
            body.add(heading("Your computer"), lp(top = 30, bottom = 12))
            connectionCard = card()
            body.add(connectionCard)

            // Microphone
            body.add(heading("Microphone"), lp(top = 30, bottom = 12))
            val micCard = card().apply {
                background = ripple(shape(Palette.card, 14), 14); isClickable = true; isFocusable = true
                setOnClickListener { pickMicrophone() }; contentDescription = "Microphone"
            }
            val micRow = row()
            val micText = column()
            micText.add(text("Input order", 15f, Palette.ink, 600))
            micSummary = text("Android Automatic", 13f, Palette.faint)
            micText.add(micSummary, lp(top = 2))
            micRow.add(micText, lp(0, -2, 1f))
            micRow.add(text("›", 26f, Palette.faint), lp(-2, -2, start = 12))
            micCard.add(micRow)
            body.add(micCard)

            // Transcript text
            body.add(heading("Text"), lp(top = 30, bottom = 12))
            body.add(textCard())

            // Appearance
            body.add(heading("Bubble"), lp(top = 30, bottom = 12))
            body.add(appearanceCard())

            // Footer
            body.add(text("Speech is transcribed on your computer, never in the cloud. No analytics. Recordings are deleted right after transcription.", 13f, Palette.faint).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.4f) }, lp(top = 36, start = 16, end = 16))
            val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull()
            body.add(text("Private Flow ${version ?: ""}".trim(), 12f, Palette.line).apply { gravity = Gravity.CENTER }, lp(top = 10))
        }
    }

    // ---------- Setup ----------
    private fun renderSetup(): Unit = with(ui) {
        setupCard.removeAllViews()
        data class Step(val title: String, val detail: String, val done: Boolean, val action: String, val run: () -> Unit)
        val steps = listOf(
            Step("Microphone", "So you can talk to it", micGranted(), "Allow") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1) },
            Step("Floating bubble", "Shows beside text fields", Settings.canDrawOverlays(this@MainActivity), "Allow") { startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))) },
            Step("Accessibility", "Puts your words at the cursor", FlowAccessibilityService.instance != null, "Turn on") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
            Step("Pair computer", "Scan the QR code from your computer", paired, "Pair") { openPairing() },
        )
        val allDone = steps.all { it.done }
        if (allDone) {
            val r = row().apply { setPadding(0, dp(12), 0, dp(12)) }
            r.add(StepMark(this@MainActivity, 0, true), lp(dp(30), dp(30)))
            val c = column()
            c.add(text("You're all set", 15f, Palette.ink, 600))
            c.add(text("Tap the bubble in any app to dictate.", 13f, Palette.faint), lp(top = 2))
            r.add(c, lp(0, -2, 1f, start = 14))
            setupCard.add(r)
            return@with
        }
        steps.forEachIndexed { i, s ->
            if (i > 0) setupCard.add(divider(), lp(-1, 1))
            val r = row().apply { setPadding(0, dp(12), 0, dp(12)) }
            r.add(StepMark(this@MainActivity, i + 1, s.done), lp(dp(30), dp(30)))
            val c = column()
            c.add(text(s.title, 15f, if (s.done) Palette.muted else Palette.ink, 600))
            if (!s.done) c.add(text(s.detail, 13f, Palette.faint), lp(top = 2))
            r.add(c, lp(0, -2, 1f, start = 14))
            if (!s.done) r.add(pill(s.action, "primary", s.run).apply { minHeight = dp(38); minimumHeight = dp(38); setPadding(dp(16), 0, dp(16), 0); textSize = 14f; contentDescription = "${s.action} ${s.title}" }, lp(-2, dp(38), start = 8))
            setupCard.add(r)
        }
    }

    // ---------- Connection ----------
    private fun renderConnection(): Unit = with(ui) {
        connectionCard.removeAllViews()
        connectionCard.background = shape(Palette.card, 14); connectionCard.setPadding(dp(16), dp(16), dp(16), dp(16))
        val saved = Connections.read(connection)
        if (saved.active != null && !showPairForm) {
            val endpoint = saved.active.endpoint
            val direct = saved.active.direct
            val tint = when (connectionState) { "ok" -> Palette.goodDot; "failed" -> Palette.warn; else -> Palette.faint }
            connectionCard.background = android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,
                intArrayOf(GradientDriver.mix(tint, Palette.card, .16f), Palette.card)).apply { cornerRadius = dp(14).toFloat() }
            connectionCard.setPadding(dp(18), dp(18), dp(18), dp(18))
            val r = row()
            r.add(View(this@MainActivity).apply { background = GradientDriver.halo(tint, dp(4)) }, lp(dp(18), dp(18)))
            r.add(text(when (connectionState) { "ok" -> "Connected"; "failed" -> "Can't reach your computer"; "checking" -> "Checking…"; else -> "Paired" }, 15f, Palette.ink, 500), lp(0, -2, 1f, start = 8))
            connectionCard.add(r)
            connectionCard.add(text(Bridge.displayHost(endpoint), 18f, Palette.ink, 600), lp(top = 12))
            val detail = when {
                direct && connectionState == "failed" -> "Direct · Check that the bridge is running and both devices are online."
                direct -> "Direct · encrypted connection"
                connectionState == "failed" -> "Make sure it's awake, the bridge is running, and you're on Tailscale."
                else -> "Transcribed on your computer · over Tailscale"
            }
            connectionCard.add(text(detail, 13f, if (connectionState == "failed") Palette.warn else Palette.faint), lp(top = 4))
            val actions = row()
            actions.add(pill("Check again", "secondary") { checkConnection() }.apply {
                contentDescription = "Check connection"; isEnabled = connectionState != "checking"
            }, lp(0, -2, 1f))
            actions.add(pill("Pair again", "secondary") { showPairForm = true; renderConnection() }, lp(0, -2, 1f, start = 10))
            connectionCard.add(actions, lp(top = 16))
            val other = saved.other
            if (other != null) {
                val transport = if (other.direct) "Direct" else "Tailscale"
                connectionCard.add(divider(), lp(-1, 1, top = 16))
                connectionCard.add(text("Saved $transport · ${Bridge.displayHost(other.endpoint)}", 13f, Palette.muted), lp(top = 12))
                connectionCard.add(pill("Switch to $transport", "secondary") {
                    if (!Connections.switchTo(connection, other.endpoint)) toast("Connection changed. Check your saved computer.")
                    checkConnection()
                }, lp(top = 8))
            } else if (!direct) {
                connectionCard.add(text("Use Pair again to add Direct without losing your Tailscale pairing.", 13f, Palette.muted), lp(top = 12))
            }
            return@with
        }
        if (!showManual) {
            connectionCard.add(text(if (paired) "Pair again" else "Connect your computer", 15f, Palette.ink, 600))
            connectionCard.add(text("Run ./pear/start.sh for Direct or private-flow pair for Tailscale, then scan the code. You can keep one computer per connection type.", 13f, Palette.faint), lp(top = 2))
            pairError?.let { connectionCard.add(text(it, 13f, Palette.warn), lp(top = 10)) }
            val actions = row()
            actions.add(pill(if (pairing) "Pairing…" else "Scan QR code") { scanToPair() }.apply { isEnabled = !pairing }, lp(0, -2, 1f))
            actions.add(pill("Enter manually", "secondary") { showManual = true; pairError = null; renderConnection() }.apply { isEnabled = !pairing }, lp(0, -2, 1f, start = 10))
            connectionCard.add(actions, lp(top = 16))
            if (paired) connectionCard.add(pill("Cancel", "quiet") { showPairForm = false; pairError = null; typedUrl = null; typedCode = ""; renderConnection() }.apply { isEnabled = !pairing }, lp(-2, -2, top = 4))
            return@with
        }
        connectionCard.add(text(if (paired) "Pair again" else "Connect your computer", 15f, Palette.ink, 600))
        connectionCard.add(text("Run the bridge on your computer, then enter the address and pairing code it shows.", 13f, Palette.faint), lp(top = 2))
        fun field(hint: String, password: Boolean) = EditText(this@MainActivity).apply {
            this.hint = hint; setSingleLine(); textSize = 16f; setTextColor(Palette.ink); setHintTextColor(Palette.faint)
            background = shape(Palette.field, 16, Palette.line); setPadding(dp(16), 0, dp(16), 0); minHeight = dp(52); typeface = face(400)
            inputType = InputType.TYPE_CLASS_TEXT or if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = if (password) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
            typeface = face(400) // password inputType resets to monospace; restore Inter after it
        }
        val url = field("Address from your computer", false).apply { setText(typedUrl.orEmpty()); contentDescription = "Bridge address"; doAfter { typedUrl = it } }
        val code = field("Pairing code", true).apply { contentDescription = "Pairing code"; setText(typedCode); doAfter { typedCode = it } }
        connectionCard.add(text("Computer address", 14f, Palette.muted, 600), lp(top = 18, bottom = 8))
        connectionCard.add(url, lp(-1, dp(52)))
        connectionCard.add(text("Pairing code", 14f, Palette.muted, 600), lp(top = 16, bottom = 8))
        connectionCard.add(code, lp(-1, dp(52)))
        pairError?.let { connectionCard.add(text(it, 13f, Palette.warn), lp(top = 10)) }
        val actions = row()
        val pairButton = pill(if (pairing) "Pairing…" else "Pair with computer") { pair(url.text.toString(), code.text.toString()) }.apply { isEnabled = !pairing; alpha = if (pairing) .6f else 1f }
        actions.add(pairButton, lp(0, -2, 1f))
        actions.add(pill("Back", "secondary") { showManual = false; pairError = null; renderConnection() }.apply { isEnabled = !pairing }, lp(-2, -2, start = 8))
        connectionCard.add(actions, lp(top = 18))
    }

    private fun pair(rawUrl: String, rawCode: String) {
        val link = try { PairingLink.fromInput(rawUrl, rawCode) } catch (e: Exception) {
            pairError = e.message ?: "Check the address and code"; renderConnection(); return
        }
        if (link.direct) {
            android.app.AlertDialog.Builder(this)
                .setTitle("Pair with this computer?")
                .setMessage("${PairingLink.DIRECT_CONFIRM}\n\nDirect · ${link.host}")
                .setPositiveButton("Pair") { _, _ -> confirmPair(link) }
                .setNegativeButton("Cancel", null)
                .show()
        } else confirmPair(link)
    }

    private fun confirmPair(link: PairingLink) {
        if (pairing) return
        pairing = true; pairError = null; renderConnection()
        Thread {
            try {
                Pairing.pair(this, link.endpoint, link.code)
                runOnUiThread {
                    pairing = false; showPairForm = false; showManual = false; typedCode = ""; typedUrl = null
                    checkGeneration++; connectionState = "ok"
                    toast("Paired. Speech stays on your computer."); refresh()
                }
            } catch (e: Exception) { runOnUiThread { pairing = false; pairError = e.message ?: "Pairing failed"; renderConnection() } }
        }.start()
    }

    private fun openPairing() = startActivity(Intent(this, SetupActivity::class.java).putExtra(SetupActivity.EXTRA_STEP, SetupActivity.STEP_COMPUTER))
    private fun scanToPair() {
        pairError = null
        Pairing.scan(this, found = { link -> pair(link.endpoint, link.code) }, failed = { message -> pairError = message; renderConnection() },
            preparing = { pairError = "Getting the scanner ready…"; renderConnection() })
    }

    private fun checkConnection() {
        val computer = Connections.read(connection).active ?: return
        val generation = ++checkGeneration
        connectionState = "checking"; renderConnection()
        Thread {
            val ok = try { Bridge.health(this, computer); true } catch (_: Exception) { false }
            runOnUiThread {
                if (generation != checkGeneration || isDestroyed) return@runOnUiThread
                connectionState = if (ok) "ok" else "failed"
                renderConnection()
            }
        }.start()
    }

    // Dogear-style toggle: 50x30 pill, 24dp knob; accent track + dark knob when on.
    private fun toggle(desc: String, on: Boolean, changed: (Boolean) -> Unit) = with(ui) {
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        Switch(this@MainActivity).apply {
            contentDescription = desc; isChecked = on
            trackDrawable = android.graphics.drawable.GradientDrawable().apply { cornerRadius = dp(15).toFloat(); setSize(dp(50), dp(30)); setColor(Color.WHITE) }
            thumbDrawable = android.graphics.drawable.InsetDrawable(android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setSize(dp(24), dp(24)); setColor(Color.WHITE) }, dp(3))
            trackTintList = ColorStateList(states, intArrayOf(Palette.lavender, Palette.well))
            thumbTintList = ColorStateList(states, intArrayOf(Palette.onLavender, Palette.muted))
            showText = false; switchMinWidth = dp(50)
            setOnCheckedChangeListener { _, value -> changed(value) }
        }
    }

    // ---------- Text ----------
    private fun textCard(): View = with(ui) {
        val prefs = getSharedPreferences("transcript", MODE_PRIVATE)
        val card = card()
        val r = row()
        val c = column()
        c.add(text("Remove filler words", 15f, Palette.ink, 600))
        c.add(text("Drops um, uh, hmm, and asides like “you know,” “I mean,” “like”", 13f, Palette.faint), lp(top = 2))
        r.add(c, lp(0, -2, 1f))
        r.add(toggle("Remove filler words", prefs.getBoolean("remove_fillers", true)) { on -> prefs.edit().putBoolean("remove_fillers", on).apply() }, lp(-2, -2, start = 12))
        card.add(r)
        card
    }

    // ---------- Appearance ----------
    private fun appearanceCard(): View = with(ui) {
        val appearance = getSharedPreferences("appearance", MODE_PRIVATE)
        val sizes = intArrayOf(70, 85, 100, 115)
        val opacity = { appearance.getInt("opacity", 100).coerceIn(20, 100) }
        val sizeIndex = { appearance.getInt("size", 1).coerceIn(0, 3) }
        val card = card()

        // Preview: a mock message field with the bubble beside it.
        val stage = FrameLayout(this@MainActivity).apply { background = shape(Palette.field, 12) }
        val field = row().apply { background = shape(Palette.well, 22); setPadding(dp(16), 0, dp(16), 0) }
        field.add(View(this@MainActivity).apply { setBackgroundColor(Palette.lavender) }, lp(dp(2), dp(20), end = 6))
        field.add(text("Message", 15f, Palette.faint), lp(0, -2, 1f))
        stage.addView(field, FrameLayout.LayoutParams(-1, dp(44), Gravity.CENTER_VERTICAL).apply { setMargins(dp(14), 0, dp(86), 0) })
        val glyph = BubbleGlyph(this@MainActivity, fill = false, scale = { floatArrayOf(.7f, .85f, 1f, 1.15f)[sizeIndex()] }, alpha = { opacity() * 255 / 100 })
        stage.addView(glyph, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.END or Gravity.CENTER_VERTICAL).apply { marginEnd = dp(8) })
        card.add(stage, lp(-1, dp(104)))
        fun changed() { glyph.invalidate(); FlowAccessibilityService.instance?.refreshAppearance() }

        // Size: segmented control.
        card.add(text("Size", 15f, Palette.ink, 600), lp(top = 20, bottom = 10))
        val segments = row()
        val labels = arrayOf("S", "M", "L", "XL")
        val segmentViews = labels.mapIndexed { i, l ->
            text(l, 16f, Palette.muted, 500, serif = true).apply {
                gravity = Gravity.CENTER; contentDescription = "Bubble size ${sizes[i]}%"; isClickable = true; isFocusable = true
            }
        }
        fun paintSegments() = segmentViews.forEachIndexed { i, v ->
            val on = i == sizeIndex(); v.isSelected = on
            v.background = ripple(GradientDriver.segment(Palette.well, if (on) Palette.lavender else Palette.well, dp(14).toFloat(), dp(2)), 14)
            v.setTextColor(if (on) Palette.ink else Palette.muted)
        }
        segmentViews.forEachIndexed { i, v ->
            v.setOnClickListener { appearance.edit().putInt("size", i).apply(); paintSegments(); changed() }
            segments.add(v, lp(0, dp(52), 1f, start = if (i == 0) 0 else 8))
        }
        paintSegments()
        card.add(segments)

        // Opacity
        val opacityRow = row()
        opacityRow.add(text("Opacity", 15f, Palette.ink, 600), lp(0, -2, 1f))
        val opacityValue = text("${opacity()}%", 13f, Palette.faint).apply { fontFeatureSettings = "tnum" }
        opacityRow.add(opacityValue, lp(-2, -2))
        card.add(opacityRow, lp(top = 20))
        card.add(SeekBar(this@MainActivity).apply {
            contentDescription = "Bubble opacity"; min = 20; max = 100; progress = opacity()
            progressTintList = ColorStateList.valueOf(Palette.lavender); thumbTintList = ColorStateList.valueOf(Palette.ink)
            progressBackgroundTintList = ColorStateList.valueOf(Palette.well); setPadding(dp(11), 0, dp(11), 0)
            thumb = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setSize(dp(22), dp(22)); setColor(Palette.ink) }; thumbTintList = null
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) { appearance.edit().putInt("opacity", value).apply(); opacityValue.text = "$value%"; changed() }
                override fun onStartTrackingTouch(bar: SeekBar?) {}
                override fun onStopTrackingTouch(bar: SeekBar?) {}
            })
        }, lp(-1, dp(40), top = 4))

        // Shrink
        card.add(divider(), lp(-1, 1, top = 12, bottom = 14))
        val shrinkRow = row()
        val shrinkText = column()
        shrinkText.add(text("Shrink when idle", 15f, Palette.ink, 600))
        shrinkText.add(text("Becomes a small dot after 5 seconds", 13f, Palette.faint), lp(top = 2))
        shrinkRow.add(shrinkText, lp(0, -2, 1f))
        shrinkRow.add(toggle("Shrink to a dot after 5 seconds", appearance.getBoolean("shrink", true)) { on -> appearance.edit().putBoolean("shrink", on).apply(); changed() }, lp(-2, -2, start = 12))
        card.add(shrinkRow)
        card
    }

    // ---------- Microphone ----------
    private fun renderMicrophones(snapshot: InputSnapshot) {
        val preferences = snapshot.configured
        micSummary.text = if (preferences.isEmpty()) "Android Automatic" else preferences.joinToString("  →  ") { it.displayName() } + "  →  Automatic"
        val rows = micRows ?: return
        rows.removeAllViews()
        with(ui) {
            fun save(values: List<InputPreference>) { MicrophoneInputs.save(this@MainActivity, values) }
            val capture = snapshot.capture
            val status = capture.detail ?: when (capture.phase) {
                "idle" -> null
                "failed" -> capture.error ?: "Recording unavailable"
                "cancelled" -> "Recording cancelled"
                else -> capture.phase.replaceFirstChar { it.uppercase() } + (capture.actual?.let { " · using " + it.displayName() } ?: "")
            }
            status?.let { rows.add(text(it, 13f, if (capture.phase == "failed") Palette.warn else Palette.muted).apply { background = shape(Palette.well, 12); setPadding(dp(12), dp(10), dp(12), dp(10)) }, lp(bottom = 14)) }

            rows.add(eyebrow("Try in this order"), lp(bottom = 8))
            val order = column().apply { background = shape(Palette.well, 14); setPadding(dp(16), dp(4), dp(6), dp(4)) }
            fun iconButton(glyph: String, desc: String, enabled: Boolean, action: () -> Unit) = TextView(this@MainActivity).apply {
                text = glyph; textSize = 17f; gravity = Gravity.CENTER; contentDescription = desc; isEnabled = enabled
                setTextColor(if (enabled) Palette.muted else Palette.line); background = ripple(shape(Color.TRANSPARENT, 20), 20)
                isClickable = enabled; setOnClickListener { action() }
            }
            fun rank(n: Int, auto: Boolean = false) = text(n.toString(), 13f, if (auto) Palette.muted else Palette.onLavender, 600).apply {
                gravity = Gravity.CENTER; background = shape(if (auto) Palette.line else Palette.lavender, 14); fontFeatureSettings = "tnum"
            }
            preferences.forEachIndexed { index, pref ->
                val matches = snapshot.choices.filter { it.identity == pref.identity }
                val reason = when {
                    MicrophoneInputs.bluetooth(pref.identity.type) && snapshot.bluetoothPermissionNeeded -> "Needs Nearby devices permission"
                    matches.isEmpty() -> "Not connected · remembered"
                    matches.size != 1 -> "Ambiguous · skipped for now"
                    else -> matches.single().unavailableReason ?: "Available"
                }
                if (index > 0) order.add(divider(), lp(-1, 1))
                val r = row().apply { setPadding(0, dp(8), 0, dp(8)) }
                r.add(rank(index + 1), lp(dp(28), dp(28)))
                val c = column()
                c.add(text(pref.displayName(), 15f, Palette.ink, 600))
                c.add(text(reason, 13f, if (reason == "Available") Palette.good else Palette.faint), lp(top = 1))
                r.add(c, lp(0, -2, 1f, start = 12))
                r.add(iconButton("↑", "Move up ${pref.displayName()}", index > 0) { save(PreferenceOrder.move(preferences, index, -1)) }, lp(dp(40), dp(40)))
                r.add(iconButton("↓", "Move down ${pref.displayName()}", index < preferences.lastIndex) { save(PreferenceOrder.move(preferences, index, 1)) }, lp(dp(40), dp(40)))
                r.add(iconButton("✕", "Remove ${pref.displayName()}", true) { save(PreferenceOrder.remove(preferences, pref.identity)) }, lp(dp(40), dp(40)))
                order.add(r)
            }
            if (preferences.isNotEmpty()) order.add(divider(), lp(-1, 1))
            val auto = row().apply { setPadding(0, dp(10), 0, dp(10)) }
            auto.add(rank(preferences.size + 1, true), lp(dp(28), dp(28)))
            val ac = column()
            ac.add(text("Android Automatic", 15f, Palette.ink, 600))
            ac.add(text("Always the last fallback", 13f, Palette.faint), lp(top = 1))
            auto.add(ac, lp(0, -2, 1f, start = 12))
            order.add(auto)
            rows.add(order)
            if (preferences.isNotEmpty()) rows.add(pill("Use only Automatic", "quiet") { save(emptyList()) }, lp(-2, -2, top = 4))

            // Only Bluetooth microphones have a connection wait.
            if (preferences.any { MicrophoneInputs.bluetooth(it.identity.type) }) {
                val options = column().apply { background = shape(Palette.card, 14); setPadding(dp(16), dp(2), dp(16), dp(2)) }
                fun option(title: String, detail: String, switch: Switch) {
                    if (options.childCount > 0) options.add(divider(), lp(-1, 1))
                    val r = row().apply { setPadding(0, dp(12), 0, dp(12)) }
                    val c = column()
                    c.add(text(title, 15f, Palette.ink, 600))
                    c.add(text(detail, 13f, Palette.faint), lp(top = 2))
                    r.add(c, lp(0, -2, 1f))
                    r.add(switch, lp(-2, -2, start = 12))
                    options.add(r)
                }
                // "Talk right away" and "wait for the chime" contradict each other, so at most one is on.
                val sounding = MicrophoneInputs.playsHeadsetSounds(this@MainActivity)
                lateinit var sounds: Switch
                val cover = toggle("Use phone mic while connecting", !sounding && MicrophoneInputs.coversConnectGap(this@MainActivity)) { on ->
                    MicrophoneInputs.setCoversConnectGap(this@MainActivity, on); if (on) sounds.isChecked = false
                }
                sounds = toggle("Headset sounds", sounding) { on ->
                    MicrophoneInputs.setPlaysHeadsetSounds(this@MainActivity, on); if (on) cover.isChecked = false
                }
                option("Use phone mic while connecting", "Talk right away. Catches your first words before Bluetooth is ready.", cover)
                option("Headset sounds", "A soft tone while your headset connects, then a chime when you can talk.", sounds)
                rows.add(options, lp(top = 12))
            }

            val addable = snapshot.choices.sortedByDescending { it.input.builtIn }.filter { c -> preferences.none { it.identity == c.identity } }
            if (addable.isNotEmpty()) {
                rows.add(eyebrow("Add a microphone"), lp(top = 18, bottom = 8))
                val list = column().apply { background = shape(Palette.well, 14); setPadding(dp(16), dp(4), dp(16), dp(4)) }
                addable.forEachIndexed { i, choice ->
                    val id = choice.identity
                    val usable = id != null && choice.unavailableReason == null
                    if (i > 0) list.add(divider(), lp(-1, 1))
                    val r = row().apply {
                        setPadding(0, dp(10), 0, dp(10)); isEnabled = usable; isClickable = usable
                        background = ripple(shape(Color.TRANSPARENT, 12), 12)
                        contentDescription = "Add: " + choice.input.displayName()
                        setOnClickListener {
                            try { if (id != null) MicrophoneInputs.add(this@MainActivity, id) }
                            catch (e: RouteFailure) { toast(e.message ?: "Microphone unavailable") }
                        }
                    }
                    r.add(text("+", 18f, if (usable) Palette.ink else Palette.faint, 500).apply { gravity = Gravity.CENTER; background = shape(Palette.line, 14) }, lp(dp(28), dp(28)))
                    val c = column()
                    c.add(text(choice.input.displayName(), 15f, if (usable) Palette.ink else Palette.faint, 600))
                    choice.unavailableReason?.let { c.add(text(it, 13f, Palette.faint), lp(top = 1)) }
                    r.add(c, lp(0, -2, 1f, start = 12))
                    list.add(r)
                }
                rows.add(list)
            }
            if (snapshot.bluetoothPermissionNeeded) rows.add(pill("Show Bluetooth microphones", "secondary") {
                requestPermissions(arrayOf(MicrophoneInputs.bluetoothPermission), 42)
            }, lp(-1, -2, top = 14))
            rows.add(text(snapshot.bluetoothRoutingNotice, 12f, Palette.faint).apply { setLineSpacing(0f, 1.35f) }, lp(top = 16))
            val actions = row()
            actions.add(pill("Refresh", "secondary") { renderMicrophones(MicrophoneInputs.snapshot(this@MainActivity)) }, lp(0, -2, 1f))
            actions.add(pill("Bluetooth", "secondary") { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }.apply { contentDescription = "Bluetooth settings" }, lp(0, -2, 1f, start = 10))
            rows.add(actions, lp(top = 14))
        }
    }

    private fun pickMicrophone(): Unit = with(ui) {
        val sheet = column().apply {
            background = GradientDriver.topRounded(Palette.sheet, dp(24).toFloat())
            setPadding(dp(20), dp(10), dp(20), dp(20))
            setOnApplyWindowInsetsListener { v, insets -> v.setPadding(dp(20), dp(10), dp(20), dp(20) + insets.getInsets(WindowInsets.Type.navigationBars()).bottom); insets }
        }
        sheet.add(View(this@MainActivity).apply { background = shape(Palette.line, 3) }, lp(dp(36), dp(5), bottom = 14).apply { gravity = Gravity.CENTER_HORIZONTAL })
        val head = row()
        head.add(text("Microphone", 26f, Palette.ink, 600, serif = true), lp(0, -2, 1f))
        val dialog = Dialog(this@MainActivity)
        head.add(pill("Done", "primary") { dialog.dismiss() }.apply { minHeight = dp(40); minimumHeight = dp(40); setPadding(dp(18), 0, dp(18), 0) }, lp(-2, dp(40)))
        sheet.add(head)
        sheet.add(text("Private Flow tries these top to bottom. Missing ones are skipped, and if one disconnects mid-sentence the audio so far is kept. Changes apply to your next dictation.", 14f, Palette.muted).apply { setLineSpacing(0f, 1.45f) }, lp(top = 8, bottom = 18))
        val rows = column()
        micRows = rows
        renderMicrophones(MicrophoneInputs.snapshot(this@MainActivity))
        val scroll = ScrollView(this@MainActivity).apply { addView(rows) }
        sheet.add(scroll, lp(-1, -2))
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setDecorFitsSystemWindows(false) // sheet runs under the nav bar; padding comes from insets
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (resources.displayMetrics.heightPixels * .88f).toInt())
            setWindowAnimations(android.R.style.Animation_InputMethod)
            navigationBarColor = Palette.sheet
            setDimAmount(.55f)
        }
        sheet.layoutParams?.height = ViewGroup.LayoutParams.MATCH_PARENT
        (scroll.layoutParams as LinearLayout.LayoutParams).apply { height = 0; weight = 1f }
        dialog.setOnDismissListener { micRows = null; micDialog = null }
        micDialog = dialog
        dialog.show()
    }

    // ---------- Lifecycle ----------
    override fun onStart() {
        super.onStart()
        micObserver = MicrophoneInputs.observe(this, ::renderMicrophones)
    }
    override fun onStop() { micObserver?.close(); micObserver = null; super.onStop() }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 42) renderMicrophones(MicrophoneInputs.snapshot(this))
        refresh()
    }
    override fun onResume() {
        super.onResume(); refresh()
        if (paired) checkConnection()
    }
    private fun refresh() {
        if (!::setupCard.isInitialized) return
        renderSetup(); renderConnection(); renderMicrophones(MicrophoneInputs.snapshot(this))
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
}

object GradientDriver {
    fun circle(color: Int) = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(color) }
    fun halo(color: Int, ring: Int) = android.graphics.drawable.LayerDrawable(arrayOf(circle(mix(color, Palette.paper, .22f)), circle(color))).apply { setLayerInset(1, ring, ring, ring, ring) }
    fun segment(fill: Int, border: Int, r: Float, w: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(fill); cornerRadius = r; setStroke(w, border) }
    fun mix(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) * t + Color.red(b) * (1 - t)).toInt(), (Color.green(a) * t + Color.green(b) * (1 - t)).toInt(), (Color.blue(a) * t + Color.blue(b) * (1 - t)).toInt())
    fun topRounded(color: Int, r: Float) = android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) }
}

class TestEditorActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val ui = Ui(this)
        window.statusBarColor = Palette.paper; window.navigationBarColor = Palette.paper
        val layout = ui.column().apply { setBackgroundColor(Palette.paper) }
        with(ui) {
            layout.add(text("Try it", 30f, Palette.ink, 600, serif = true))
            layout.add(text("Tap the box, then tap the bubble and say something. Tap ✓ when you're done.", 15f, Palette.muted).apply { setLineSpacing(0f, 1.4f) }, lp(top = 8, bottom = 22))
            layout.add(EditText(this@TestEditorActivity).apply {
                hint = "Tap here, then tap the bubble"; id = View.generateViewId(); minLines = 6; gravity = Gravity.TOP
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                textSize = 19f; setTextColor(Palette.ink); setHintTextColor(Palette.faint); setLineSpacing(0f, 1.3f); typeface = Fonts.get(this@TestEditorActivity, 400, true)
                background = shape(Palette.field, 16, Palette.line); setPadding(dp(18), dp(16), dp(18), dp(16))
            }, lp(-1, -2))
        }
        setContentView(layout)
        layout.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(ui.dp(20), bars.top + ui.dp(28), ui.dp(20), bars.bottom + ui.dp(24)); insets
        }
    }
}
