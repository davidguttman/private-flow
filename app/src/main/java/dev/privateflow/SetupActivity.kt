package dev.privateflow

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * First-run wizard: welcome → pair computer (QR or manual) → permissions → done.
 * Also handles `privateflow://pair` links, which always require an explicit confirmation
 * so a web page can't silently re-point dictation at another server.
 */
class SetupActivity : Activity() {
    companion object {
        const val EXTRA_STEP = "step"
        const val STEP_WELCOME = 0; const val STEP_COMPUTER = 1; const val STEP_PERMISSIONS = 2; const val STEP_DONE = 3
        const val SETUP_GUIDE = "https://github.com/davidguttman/private-flow/tree/pear-pair#direct-preview"
        fun prefs(c: Context) = c.getSharedPreferences("setup", Context.MODE_PRIVATE)
        fun markDone(c: Context) = prefs(c).edit().putBoolean("done", true).apply()
        fun isDone(c: Context) = prefs(c).getBoolean("done", false)
    }

    private val ui by lazy { Ui(this) }
    private lateinit var content: LinearLayout
    private lateinit var dots: LinearLayout
    private lateinit var back: TextView
    private var step = STEP_WELCOME
    private var manual = false
    private var busy = false
    private var error: String? = null
    private var pending: PairingLink? = null   // deep links and all Direct pairings require confirmation
    private var changingComputer = false
    private var justPaired = false
    private var preparing = false
    private var typedUrl: String? = null   // survive re-renders (errors, busy state)
    private var typedCode = ""  // Play services downloading the scanner

    private val connection get() = getSharedPreferences("connection", MODE_PRIVATE)
    private val paired get() = connection.contains("token")
    private fun micGranted() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun bubbleGranted() = Settings.canDrawOverlays(this)
    private fun accessibilityOn() = FlowAccessibilityService.instance != null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Palette.paper; window.navigationBarColor = Palette.paper
        val root = FrameLayout(this).apply { setBackgroundColor(Palette.paper) }
        val column = ui.column()
        val top = ui.row().apply { setPadding(ui.dp(8), ui.dp(4), ui.dp(20), 0) }
        back = TextView(this).apply {
            text = "‹"; textSize = 30f; setTextColor(Palette.muted); gravity = Gravity.CENTER; contentDescription = "Back"
            background = ui.ripple(ui.shape(android.graphics.Color.TRANSPARENT, 24), 24); setOnClickListener { goBack() }
        }
        top.addView(back, ui.lp(ui.dp(48), ui.dp(48)))
        top.addView(View(this), ui.lp(0, 1, 1f))
        dots = ui.row()
        top.addView(dots, ui.lp(-2, -2))
        column.addView(top, ui.lp())
        content = ui.column().apply { setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(24)) }
        val scroll = ScrollView(this).apply { isFillViewport = true; isVerticalScrollBarEnabled = false; addView(content) }
        column.addView(scroll, ui.lp(-1, 0, 1f))
        root.addView(column)
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(0, bars.top, 0, bars.bottom); insets
        }
        step = state?.getInt(EXTRA_STEP) ?: intent.getIntExtra(EXTRA_STEP, STEP_WELCOME)
        handleLink(intent)
        render()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (busy) return
        setIntent(intent); handleLink(intent); render()
    }
    override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putInt(EXTRA_STEP, step) }
    override fun onResume() { super.onResume(); if (step == STEP_PERMISSIONS) render() }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) { super.onRequestPermissionsResult(code, permissions, results); render() }
    @Deprecated("Activity back handling") override fun onBackPressed() { if (step > STEP_WELCOME && step != STEP_DONE) goBack() else super.onBackPressed() }

    private fun handleLink(intent: Intent?) {
        val data = intent?.data ?: return
        intent.data = null
        step = STEP_COMPUTER; justPaired = false; manual = false; busy = false
        try { pending = PairingLink.parse(data.toString()); error = null } catch (e: Exception) { pending = null; error = e.message }
    }

    private fun goBack() {
        if (busy) return
        if (step == STEP_COMPUTER && (manual || pending != null)) { manual = false; pending = null; error = null; render(); return }
        if (step <= STEP_WELCOME) finish() else { step--; error = null; render() }
    }
    private fun go(next: Int) { step = next; error = null; manual = false; render() }

    private fun render() {
        content.removeAllViews()
        back.visibility = if (busy || step == STEP_WELCOME || step == STEP_DONE) View.INVISIBLE else View.VISIBLE
        dots.removeAllViews()
        for (i in 0..3) dots.addView(View(this).apply { background = ui.shape(if (i == step) Palette.lavender else if (i < step) Palette.muted else Palette.line, 4) },
            ui.lp(ui.dp(if (i == step) 20 else 8), ui.dp(8), start = 6))
        dots.contentDescription = "Step ${step + 1} of 4"
        when (step) {
            STEP_WELCOME -> welcome()
            STEP_COMPUTER -> computer()
            STEP_PERMISSIONS -> permissions()
            else -> done()
        }
    }

    private fun headline(s: String) = ui.text(s, 30f, Palette.ink, 600, serif = true).apply { setLineSpacing(0f, .95f); includeFontPadding = false; letterSpacing = -.015f }
    private fun body(s: CharSequence) = ui.text(s, 15f, Palette.muted).apply { setLineSpacing(0f, 1.45f) }
    private fun spacer() = View(this)
    private fun bottom(vararg views: View) {
        content.addView(spacer(), ui.lp(-1, 0, 1f))
        views.forEachIndexed { i, v -> content.addView(v, ui.lp(-1, -2, top = if (i == 0) 24 else 10)) }
    }
    private fun mono(s: String) = ui.text(s, 14f, Palette.ink).apply {
        typeface = android.graphics.Typeface.MONOSPACE; background = ui.shape(Palette.well, 8); setPadding(ui.dp(10), ui.dp(6), ui.dp(10), ui.dp(6))
        setTextIsSelectable(true)
    }

    // ---- Step 1
    private fun welcome() = with(ui) {
        content.addView(BubbleGlyph(this@SetupActivity), lp(dp(64), dp(64), top = 40))
        content.addView(headline("Dictate anywhere.\nTranscribed at home."), lp(top = 32))
        content.addView(body("Private Flow sends your voice to your own computer to be transcribed, never to someone else's cloud service. Your keyboard stays the same; a small bubble appears beside text fields."), lp(top = 16))
        content.addView(body("Run the Private Flow bridge on your computer. Connect with Tailscale, or try Direct (preview) without a VPN."), lp(top = 12))
        bottom(
            pill("Get started") { go(if (paired) STEP_PERMISSIONS.takeIf { !allPermissions() } ?: STEP_DONE else STEP_COMPUTER) },
            pill("How to set up your computer", "quiet") { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(SETUP_GUIDE))) },
        )
    }

    // ---- Step 2
    private fun computer(): Unit = with(ui) {
        val link = pending
        if (link != null) {
            content.addView(headline("Pair with this computer?"), lp(top = 24))
            content.addView(body(if (link.direct) PairingLink.DIRECT_CONFIRM else "Only continue if you just ran private-flow pair on your own computer. Your voice will be sent here to be transcribed."), lp(top = 14))
            content.addView(card().apply {
                addView(text(if (link.direct) "Direct (preview) · fingerprint" else "Computer", 13f, Palette.faint, 600))
                addView(text(link.host, 20f, Palette.ink, 600), lp(top = 4))
            }, lp(top = 24))
            error?.let { content.addView(text(it, 14f, Palette.warn), lp(top = 14)) }
            bottom(
                pill(if (busy) "Pairing…" else "Pair") { submit(link.endpoint, link.code) }.apply { isEnabled = !busy; contentDescription = "Confirm pairing" },
                pill("Cancel", "secondary") { pending = null; error = null; render() }.apply { isEnabled = !busy },
            )
            return@with
        }
        val endpoint = connection.getString("url", "")!!
        val computer = if (Bridge.isDirect(endpoint)) "Direct (preview) · ${Bridge.displayHost(endpoint)}" else Bridge.displayHost(endpoint)
        if (paired && !changingComputer && !manual && !justPaired && error == null) {
            content.addView(headline("Already paired"), lp(top = 24))
            content.addView(body("This phone is paired with $computer."), lp(top = 14))
            bottom(
                pill("Continue") { go(STEP_PERMISSIONS) },
                pill("Pair a different computer", "secondary") { changingComputer = true; render() },
            )
            return@with
        }
        if (justPaired) {
            content.addView(StepMark(this@SetupActivity, 0, true), lp(dp(56), dp(56), top = 40))
            content.addView(headline("Paired"), lp(top = 24))
            content.addView(body("Connected to $computer. Speech from this phone is transcribed there."), lp(top = 14))
            bottom(pill("Continue") { justPaired = false; go(if (allPermissions()) STEP_DONE else STEP_PERMISSIONS) })
            return@with
        }
        content.addView(headline("Pair your computer"), lp(top = 24))
        content.addView(body("On your computer, run one of these commands in a terminal."), lp(top = 14))
        content.addView(card().apply {
            addView(text("Tailscale · same network on both devices", 14f, Palette.ink, 500))
            addView(mono("private-flow pair"), lp(-2, -2, top = 8))
            addView(divider(), lp(-1, 1, top = 14, bottom = 14))
            addView(text("Direct (preview) · no VPN needed", 14f, Palette.ink, 500))
            addView(mono("./pear/start.sh"), lp(-2, -2, top = 8))
        }, lp(top = 16))
        content.addView(body(if (manual) "Enter the address and code it prints." else "Scan the QR code it shows."), lp(top = 14))
        if (manual) {
            fun field(hint: String, desc: String) = EditText(this@SetupActivity).apply {
                this.hint = hint; contentDescription = desc; setSingleLine(); textSize = 16f; setTextColor(Palette.ink); setHintTextColor(Palette.faint)
                background = shape(Palette.field, 16, Palette.line); setPadding(dp(16), 0, dp(16), 0)
            }
            val url = field("Address from your computer", "Bridge address").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; imeOptions = EditorInfo.IME_ACTION_NEXT; typeface = face(400)
                setText(typedUrl ?: connection.getString("url", ""))
                addTextChangedListener(watch { typedUrl = it })
            }
            val code = field("Code from your computer", "Pairing code").apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD; imeOptions = EditorInfo.IME_ACTION_DONE; typeface = face(400)
                setText(typedCode)
                addTextChangedListener(watch { typedCode = it })
            }
            content.addView(text("Computer address", 14f, Palette.muted, 600), lp(top = 22, bottom = 8))
            content.addView(url, lp(-1, dp(52)))
            content.addView(text("Pairing code", 14f, Palette.muted, 600), lp(top = 14, bottom = 8))
            content.addView(code, lp(-1, dp(52)))
            error?.let { content.addView(text(it, 14f, Palette.warn), lp(top = 12)) }
            bottom(
                pill(if (busy) "Pairing…" else "Pair with computer") { submit(url.text.toString(), code.text.toString()) }.apply { isEnabled = !busy },
                pill("Scan QR code instead", "secondary") { manual = false; error = null; render() },
            )
        } else {
            error?.let { content.addView(text(it, 14f, Palette.warn), lp(top = 14)) }
            bottom(
                pill(if (busy) "Pairing…" else if (preparing) "Getting the scanner ready…" else "Scan QR code") { scan() }.apply { isEnabled = !busy && !preparing },
                pill("Enter code manually", "secondary") { manual = true; error = null; render() },
            )
        }
    }

    private fun watch(changed: (String) -> Unit) = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun afterTextChanged(e: android.text.Editable?) { changed(e?.toString().orEmpty()) }
    }

    private fun scan() {
        error = null
        Pairing.scan(this, found = { link -> preparing = false; submit(link.endpoint, link.code) },
            failed = { message -> preparing = false; error = message; render() },
            preparing = { preparing = true; render() })
    }

    private fun submit(endpoint: String, code: String) {
        if (busy) return
        val link = try { PairingLink.fromInput(endpoint, code) } catch (e: Exception) {
            error = e.message ?: "Check the address and code"; render(); return
        }
        if (link.direct && pending != link) { pending = link; error = null; render(); return }
        busy = true; error = null; render()
        Thread {
            val failure = try { Pairing.pair(this, endpoint, code); null } catch (e: Exception) { e.message ?: "Pairing failed" }
            runOnUiThread {
                busy = false
                if (failure == null) { pending = null; manual = false; changingComputer = false; justPaired = true; typedCode = ""; typedUrl = null } else error = failure
                render()
            }
        }.start()
    }

    // ---- Step 3
    private fun allPermissions() = micGranted() && bubbleGranted() && accessibilityOn()
    private fun permissions(): Unit = with(ui) {
        content.addView(headline("Three permissions"), lp(top = 24))
        content.addView(body("Each one is used only for dictation. Turn them on here; you'll come straight back."), lp(top = 14))
        val list = card().apply { setPadding(dp(16), dp(4), dp(16), dp(4)) }
        data class P(val title: String, val why: String, val done: Boolean, val action: String, val run: () -> Unit)
        val items = listOf(
            P("Microphone", "To hear you while the bubble is recording. Nothing is recorded otherwise.", micGranted(), "Allow") {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS), 1)
            },
            P("Display over other apps", "So the bubble can sit beside the text field you're typing in.", bubbleGranted(), "Allow") {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            },
            P("Accessibility", "To put your words at the cursor. Android will warn that it can see your screen; Private Flow only looks at the field you're typing in and never sends its contents anywhere.", accessibilityOn(), "Turn on") {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            },
        )
        items.forEachIndexed { i, p ->
            if (i > 0) list.addView(divider(), lp(-1, 1))
            val r = row().apply { setPadding(0, dp(14), 0, dp(14)); gravity = Gravity.TOP }
            r.addView(StepMark(this@SetupActivity, i + 1, p.done), lp(dp(28), dp(28)))
            val c = column()
            c.addView(text(p.title, 15f, if (p.done) Palette.muted else Palette.ink, 600))
            c.addView(text(p.why, 13f, Palette.faint).apply { setLineSpacing(0f, 1.35f) }, lp(top = 3))
            if (!p.done) c.addView(pill(p.action, "primary", p.run).apply { minHeight = dp(38); minimumHeight = dp(38); textSize = 14f; setPadding(dp(18), 0, dp(18), 0); contentDescription = "${p.action} ${p.title}" }, lp(-2, dp(38), top = 12))
            r.addView(c, lp(0, -2, 1f, start = 14))
            list.addView(r)
        }
        content.addView(list, lp(top = 22))
        if (!accessibilityOn()) content.addView(text("In Accessibility, open Installed apps → Private Flow → turn it on.", 13f, Palette.faint), lp(top = 12, start = 4))
        bottom(if (allPermissions()) pill("Continue") { go(STEP_DONE) } else pill("Skip for now", "secondary") { go(STEP_DONE) })
    }

    // ---- Step 4
    private fun done() = with(ui) {
        markDone(this@SetupActivity)
        val ready = paired && allPermissions()
        if (ready) content.addView(StepMark(this@SetupActivity, 0, true), lp(dp(56), dp(56), top = 40))
        content.addView(headline(if (ready) "You're set." else "Almost there."), lp(top = if (ready) 24 else 40))
        content.addView(body(if (ready) "Tap any text field and the bubble appears. Tap it, talk, then tap ✓. Your words land at the cursor."
            else "You can finish setup from the home screen whenever you're ready."), lp(top = 14))
        bottom(
            pill(if (ready) "Try it" else "Go to home") {
                if (ready) startActivity(Intent(this@SetupActivity, TestEditorActivity::class.java))
                finish()
            },
        )
    }
}
