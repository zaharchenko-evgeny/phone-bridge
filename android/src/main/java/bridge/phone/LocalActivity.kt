package bridge.phone

import android.app.Activity
import android.app.AlertDialog
import android.app.KeyguardManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognizerIntent
import android.text.InputFilter
import android.view.*
import android.widget.*
import kotlinx.coroutines.*
import java.io.IOException
import java.util.Calendar

class LocalActivity : PhoneUi() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val catalog by lazy { ToolCatalog(applicationContext) }
    private val gemma by lazy { Gemma(applicationContext, catalog) }
    private val nano by lazy { Nano(catalog) }
    private val laya by lazy { Laya(applicationContext) }
    private val agent by lazy { LocalAgent(nano, gemma, gemma.supported, laya, LiveMode(applicationContext)) }
    /** Android supports Gemini Nano here, but AICore has not downloaded it yet. */
    private var nanoDownloadable = false
    private val voice = VoiceRequest()
    private var pendingSpeech: String? = null
    private var voiceError: String? = null
    private var lastOutcome: String? = null
    private var outcomeUntil = 0L
    private var visible = false
    private var focusMode = false
    private var model: Availability? = null
    private var installing = false
    private var epoch = 0
    private var dialog: AlertDialog? = null
    private var task: Job? = null
    private lateinit var setup: LinearLayout
    private lateinit var main: LinearLayout
    private lateinit var badge: TextView
    private lateinit var apps: TextView
    private lateinit var mic: VoiceButton
    private lateinit var headline: TextView
    private lateinit var detail: TextView
    private lateinit var install: Button
    private lateinit var nanoSetup: Button
    private lateinit var layaSetup: Button
    private lateinit var keyboard: Button
    private lateinit var examples: LinearLayout
    private lateinit var focus: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        current = this
        build()
    }

    /**
     * A scenario belongs to the process, not to one screen instance. Its steps open other apps and may
     * change the theme, which recreates this activity. The newest instance shows progress and the result.
     */
    private companion object Run {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var current: LocalActivity? = null
        var scenarioJob: Job? = null
        var scenarioToken = 0
        var pendingResult: Map<String, Any?>? = null
        var pendingTitle = ""
    }

    private fun build() {
        val body = page("", focusMode)
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val title = column()
        val greeting = when (Calendar.getInstance().get(Calendar.HOUR_OF_DAY)) {
            in 5..11 -> "Good morning"
            in 12..17 -> "Good afternoon"
            else -> "Good evening"
        }
        title.label(if (focusMode) "Phone Bridge" else greeting, 15f)
        title.label(if (focusMode) "Drive mode" else "What can I do?", 31f)
        header.addView(title, LinearLayout.LayoutParams(0,-2,1f))
        val settings = Symbol(this,3,ink).apply {
            background = shape(card,24)
            contentDescription = "Agent settings"
            setOnClickListener { startActivity(Intent(context,MainActivity::class.java)) }
        }
        if (!focusMode) header.addView(settings,dp(48),dp(48))
        body.addView(header)
        val chips = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        fun chip(value: String, active: Boolean = false) = chips.label(value,14f).apply {
            gravity = Gravity.CENTER
            background = android.graphics.drawable.InsetDrawable(shape(if(active) tint else surface,10).apply {
                if (!active) setStroke(dp(1), (ink and 0xffffff) or 0x44000000)
            },0,dp(6),0,dp(6))
            setPadding(dp(10),0,dp(10),0)
            minimumWidth = dp(48)
            layoutParams = LinearLayout.LayoutParams(-2,dp(48)).apply { marginEnd = dp(7) }
        }
        badge = chip("Checking…",true)
        apps = chip("Apps").apply { setOnClickListener { startActivity(Intent(context,AppsActivity::class.java)) } }
        focus = chip(if (focusMode) "Exit drive mode" else "Drive mode").apply {
            setOnClickListener {
                if (!installing && !mic.working) {
                    focusMode = !focusMode
                    build()
                    render()
                }
            }
        }
        if (focusMode) apps.visibility = View.GONE
        body.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chips, ViewGroup.LayoutParams(-2,-1))
        },-1,dp(56))
        setup = body.panel(true)
        setup.illustration()
        setup.label("On-device assistant",22f)
        setup.label("Laya is a small, fast model made for Android screens. It runs on your phone. Use Wi-Fi and keep this screen open.")
        layaSetup = setup.button("Install Laya · 358 MB",true) { downloadLaya() }
        setup.label("Gemma also understands free-form requests, but it is slower. It needs 4 GB of free space.",14f)
        nanoSetup = setup.button("Use Gemini Nano · Android downloads it",true) { downloadNano(nanoSetup) }
        install = setup.button("Install Gemma · 2.48 GB") { download() }
        main = column().apply { gravity = Gravity.CENTER }
        body.addView(main,LinearLayout.LayoutParams(-1,-2,1f))
        mic = VoiceButton(this,primary,onPrimary)
        val size = if (focusMode) 300 else if (resources.configuration.screenHeightDp < 700) 190 else 240
        main.addView(mic, -1, dp(size))
        mic.setOnClickListener { if (mic.working) cancelTask() else speak() }
        headline = main.label("Tap to speak",if (focusMode) 28f else 23f).apply {
            gravity = Gravity.CENTER
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        detail = main.label("",15f).apply { gravity = Gravity.CENTER }
        keyboard = main.button("Type instead") { type() }
        if (focusMode) keyboard.visibility = View.GONE
        examples = body.panel()
        if (focusMode) examples.visibility = View.GONE
        setup.visibility = View.GONE
        main.visibility = View.GONE
    }

    private fun render() {
        val state = model
        val ready = state?.ready == true
        badge.text = when (state) {
            Availability.GEMMA -> "Gemma"
            Availability.NANO -> "Nano"
            Availability.LAYA -> "Laya"
            Availability.LIVE -> "Live"
            Availability.INSTALL -> "Setup"
            Availability.UNSUPPORTED -> "Unavailable"
            null -> "Checking…"
        }
        badge.compoundDrawablePadding = dp(7)
        val readyDot = if (ready) shape(if (dark) 0xff72df93.toInt() else 0xff167538.toInt(),4).apply {
            setBounds(0,0,dp(8),dp(8))
        } else null
        badge.setCompoundDrawablesRelative(readyDot,null,null,null)
        val targets = ScreenApps(this).targets()
        val count = (catalog.apps().filter(catalog::approved).map { it.target } + targets.map { it.key }).distinct().size
        apps.text = if (count == 1) "1 app" else "$count apps"
        focus.visibility = if (ready) View.VISIBLE else View.GONE
        setup.visibility = if (state == Availability.INSTALL || state == Availability.UNSUPPORTED && laya.supported) View.VISIBLE else View.GONE
        layaSetup.visibility = if (laya.supported) View.VISIBLE else View.GONE
        install.visibility = if (gemma.supported) View.VISIBLE else View.GONE
        nanoSetup.visibility = if (nanoDownloadable) View.VISIBLE else View.GONE
        main.visibility = if (ready || state == Availability.UNSUPPORTED) View.VISIBLE else View.GONE
        mic.visibility = if (ready) View.VISIBLE else View.GONE
        keyboard.visibility = if (ready && !focusMode) View.VISIBLE else View.GONE
        examples.removeAllViews()
        examples.visibility = if (focusMode || state == null) View.GONE else View.VISIBLE
        if (!ready) {
            headline.text = "No compatible local model"
            detail.text = "You can still use supported direct actions from Agents."
            examples.label("Get started",18f)
            examples.label("Choose which apps your assistant may use. Voice input uses your Android speech provider.",15f)
            examples.button("Choose apps") { startActivity(Intent(this,AppsActivity::class.java)) }
            return
        }
        idle()
        if (SystemClock.elapsedRealtime() < outcomeUntil) {
            lastOutcome?.let {
                mic.done = true
                headline.text = it
                detail.text = "Tap to speak again"
            }
        }
        if (focusMode) return
        examples.label("Try asking",15f)
        targets.firstOrNull()?.let { app ->
            val example = "In ${app.label}, " + if (app.key == ScreenService.TARGET) "open Timer" else "scroll down"
            examples.button(example) { type(example) }
        }
        val samples = listOf(Capability.TIMER to "Set a timer for five minutes",
            Capability.STOPWATCH to "Open the stopwatch",
            Capability.NAVIGATE to "Navigate to 48.137, 11.575",
            Capability.STATUS to "Show device status")
        val enabled = catalog.allowed()
        for ((cap,text) in samples.filter { it.first in enabled }.take(2)) {
            examples.button(text) { type(text) }
        }
        if (count == 0) examples.button("Choose apps") { startActivity(Intent(this,AppsActivity::class.java)) }
    }

    private fun idle() {
        mic.done = false
        mic.working = false
        keyboard.isEnabled = true
        examples.visibility = if (focusMode) View.GONE else View.VISIBLE
        headline.text = "Tap to speak"
        detail.text = "Android listens until you pause. Your speech provider may use the internet."
    }

    private fun unlocked() = getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false

    @Suppress("DEPRECATION")
    private fun speak() {
        if (!visible || !unlocked() || !voice.begin(SystemClock.elapsedRealtime())) return
        lastOutcome = null
        mic.done = false
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT,"What would you like to do?")
            .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE,true)
            .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS,1)
        try {
            if (intent.resolveActivity(packageManager) == null) throw android.content.ActivityNotFoundException()
            headline.text = "Listening…"
            startActivityForResult(intent, 74)
        } catch (_: RuntimeException) {
            voice.complete(false,null,SystemClock.elapsedRealtime())
            headline.text = "Voice input unavailable"
            detail.text = "Install or enable a speech recognition app in Android settings." +
                if (focusMode) "" else " You can still type."
        }
    }

    @Deprecated("Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode != 74) return
        val results = runCatching { data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS) }.getOrNull()
        pendingSpeech = voice.complete(resultCode == Activity.RESULT_OK, results, SystemClock.elapsedRealtime())
        if (pendingSpeech == null) voiceError = "No speech received. Tap to try again."
    }

    /**
     * Scenarios are a tool for external agents. For testing on a debuggable build only, adb can stage
     * one in this app's private storage (run-as) and start this screen with the DEBUG_SCENARIO action.
     * Other apps can send the action but cannot write the file, so they can only rerun nothing.
     */
    private fun debugScenario(intent: Intent?) {
        // npm run personal opens Agents after handing over a pairing by USB. The action carries no data.
        if (intent?.action == "bridge.phone.OPEN_AGENTS") {
            setIntent(Intent(this, LocalActivity::class.java))
            startActivity(Intent(this, MainActivity::class.java))
            return
        }
        if (intent?.action != "bridge.phone.DEBUG_SCENARIO" ||
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        setIntent(Intent(this, LocalActivity::class.java))
        val file = java.io.File(filesDir, "debug-scenario.yaml")
        val text = file.takeIf { it.isFile && it.length() <= Scenarios.MAX_CHARS }?.readText() ?: return
        file.delete()
        runScenario(text)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    private fun showResult(title: String, result: Map<String, Any?>) {
        val text = Scenarios.json(result, "  ")
        if (!visible) return
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this).setTitle(title).setMessage(text)
            .setPositiveButton("Close",null).create().also { it.show() }
    }

    private fun runScenario(text: String) {
        if (!visible || !unlocked() || mic.working) return
        val (scenario, problems) = Scenarios.parse(text)
        if (scenario == null) return showResult("Scenario has errors", Scenarios.invalid(problems))
        // Steps open other apps, so this job outlives onPause. Cancel with the mic button or by locking.
        val request = ++scenarioToken
        val expires = System.currentTimeMillis() + ScreenService.MAX_TASK_MS
        mic.done = false
        mic.working = true
        keyboard.isEnabled = false
        examples.visibility = View.GONE
        headline.text = "Running ${scenario.steps.size} steps…"
        detail.text = "Tap to cancel"
        val tools = BridgeTools({ current ?: this }, catalog, IntentCatalog(applicationContext, catalog), agent, { true },
            { catalog.allowed() }, expires,
            { request == scenarioToken && (current ?: this).unlocked() && System.currentTimeMillis() < expires }, onProgress = { line ->
                runOnUiThread { if (request == scenarioToken) current?.detail?.text = line }
            })
        scenarioJob = Run.scope.launch {
            val result = try {
                Scenarios.run(scenario, tools, { System.currentTimeMillis() >= expires })
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { Scenarios.invalid(listOf(Problem("internal", e.javaClass.simpleName))) }
            // This path exists only on debuggable builds (see debugScenario). Log the report for adb runs.
            android.util.Log.d("BridgeLoop", "scenario " + Scenarios.json(result, ""))
            if (request != scenarioToken) return@launch
            scenarioJob = null
            pendingTitle = when (result["status"]) {
                "completed" -> "Scenario completed"
                "completed_with_errors" -> "Scenario completed with errors"
                else -> "Scenario failed"
            }
            pendingResult = result
            val host = current
            // Bring the result back to the front, since steps may have opened other apps.
            if (host != null && host.visible) host.showPending()
            else ScreenService.launch(Intent(applicationContext, LocalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }

    private fun showPending() {
        val result = pendingResult ?: return
        pendingResult = null
        idle()
        headline.text = pendingTitle
        lastOutcome = pendingTitle
        outcomeUntil = SystemClock.elapsedRealtime() + 15000
        showResult(pendingTitle, result)
    }

    private fun type(value: String = "") {
        if (!visible || mic.working) return
        val input = EditText(this).apply {
            isSaveEnabled = false
            hint = "Describe one task"
            filters = arrayOf(InputFilter.LengthFilter(320))
            setText(value)
            setSelection(value.length)
            setPadding(dp(24),dp(16),dp(24),dp(16))
        }
        val prompt = AlertDialog.Builder(this).setTitle("Type a task").setView(input)
            .setPositiveButton("Run") { _, _ -> submit(input.text.toString().trim()) }
            .setNegativeButton("Cancel",null).create()
        prompt.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        prompt.show()
        dialog = prompt.rounded()
        input.requestFocus()
    }

    override fun onResume() {
        super.onResume()
        visible = true
        // Opening the app brings the agent connection back, for example after a restart.
        getSharedPreferences("access", MODE_PRIVATE).let {
            if (it.getBoolean("enabled", false) && !it.getString("origin", "").isNullOrEmpty()) AgentLink.start(this)
        }
        if (installing) return
        task = scope.launch {
            val text = pendingSpeech
            pendingSpeech = null
            if (text == null || model == null) {
                model = withContext(Dispatchers.IO) { agent.availability() }
                nanoDownloadable = model != Availability.NANO && withContext(Dispatchers.IO) { nano.downloadable() }
            }
            render()
            voiceError?.let { detail.text = it }
            voiceError = null
            if (text != null && unlocked() && model?.ready == true) submit(text)
            if (scenarioJob?.isActive == true) { mic.working = true; headline.text = "Running scenario…"; detail.text = "Tap to cancel" }
            else if (intent?.action == "bridge.phone.OPEN_AGENTS" || model?.ready == true) debugScenario(intent)
            showPending()
        }
    }

    override fun onPause() {
        visible = false
        epoch++
        dialog?.dismiss()
        if (!installing) task?.cancel()
        super.onPause()
    }
    override fun onDestroy() { scope.cancel(); if (current === this) current = null; super.onDestroy() }
    /** A scenario may switch the theme. Keep it running and redraw for the new theme afterwards. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (scenarioJob?.isActive != true) recreate()
    }

    /** AICore downloads and stores Nano. Phone Bridge only asks for it after a tap. */
    private fun downloadNano(button: Button) {
        if (installing) return
        installing = true
        button.isEnabled = false
        button.text = "Android is downloading Gemini Nano…"
        task = scope.launch {
            val ok = try { nano.download { p -> runOnUiThread { button.text = "Downloading Gemini Nano · $p%" } } }
                catch (e: CancellationException) { throw e } catch (e: Exception) { false }
            installing = false
            if (ok) { nanoDownloadable = false; model = Availability.NANO; render() }
            else { button.isEnabled = true; button.text = "Gemini Nano download failed · retry" }
        }
    }

    private fun downloadLaya() {
        if (installing) return
        installing = true
        layaSetup.isEnabled = false
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        task = scope.launch {
            val error = laya.installError { p -> runOnUiThread { if (installing) layaSetup.text = "Downloading · $p%" } }
            installing = false
            layaSetup.isEnabled = true
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (error == null) { model = withContext(Dispatchers.IO) { agent.availability() }; render(); AgentLink.modelChanged() }
            else layaSetup.text = error
        }
    }

    private fun download() {
        if (installing) return
        install.isEnabled = false
        installing = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        task = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    gemma.install { percent -> scope.launch { if (installing) install.text = "Downloading · $percent%" } }
                }
                model = Availability.GEMMA
                render()
            } catch (e: IOException) {
                install.text = when(e.message) {
                    "space" -> "Free up 4 GB and try again"
                    "integrity","size" -> "Verification failed · retry"
                    else -> "Download failed · retry"
                }
            } finally {
                installing = false
                install.isEnabled = true
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    private fun cancelTask() {
        epoch++
        task?.cancel()
        scenarioToken++
        scenarioJob?.cancel()
        scenarioJob = null
        dialog?.dismiss()
        idle()
        headline.text = "Cancelled"
    }

    private fun submit(text: String) {
        if (text.isBlank() || !visible || !unlocked() || mic.working) return
        if (ScreenPolicy.targeted(text)) {
            mic.done = false
            lastOutcome = null
            val screen = ScreenPolicy.parse(text,ScreenApps(this).targets())
            if (screen == null) {
                headline.text = "Check app access"
                detail.text = "Use In followed by the exact name of an allowed app and your task."
                return
            }
            // Let the speech or text dialog return focus before launching.
            val token = ++epoch
            var loop: LoopResult? = null
            headline.postDelayed({
                if (visible && token == epoch && unlocked() &&
                    !ScreenService.start(this,screen,agent,System.currentTimeMillis()+ScreenService.MAX_TASK_MS,null, onLoopResult = { loop = it }) { result ->
                        lastOutcome = when (result) {
                            "launched" -> "Goal reached and checked"
                            "expired" -> "Screen task timed out"
                            "denied" -> "Screen task stopped"
                            // Live reports its own fixed reasons, such as a rejected key.
                            else -> loop?.reason?.takeIf { "OpenAI" in it } ?: "Goal not reached"
                        }
                        outcomeUntil = SystemClock.elapsedRealtime() + 15000
                        if (visible) render()
                    }) headline.text = "Screen access unavailable"
            },250)
            return
        }
        val tools = catalog.allowed()
        val request = ++epoch
        lastOutcome = null
        mic.done = false
        mic.working = true
        keyboard.isEnabled = false
        examples.visibility = View.GONE
        headline.text = "Working on it…"
        detail.text = "Tap to cancel"
        task = scope.launch {
            try {
                val (source,action) = withContext(Dispatchers.Default) { agent.ask(text,tools) }
                if (!visible || request != epoch) return@launch
                model = source
                render()
                if (action == null) {
                    headline.text = "No matching action"
                    detail.text = "Check your allowed apps or try a different request."
                    return@launch
                }
                dialog = catalog.execute(this@LocalActivity,action,System.currentTimeMillis()+20000,{
                    if (visible && request == epoch && unlocked()) catalog.allowed().intersect(tools) else emptySet()
                }) { outcome ->
                    headline.text = when (outcome) {
                        "ok" -> "Android · ${apps.text} allowed"
                        "launched" -> if (action is Action.Timer) "Timer requested · ${action.minutes} min" else "Sent to app"
                        "expired" -> "Request expired"
                        "unavailable" -> "App unavailable"
                        else -> "Action cancelled or denied"
                    }
                    if (outcome == "launched" || outcome == "ok") {
                        lastOutcome = headline.text.toString()
                        outcomeUntil = SystemClock.elapsedRealtime() + 15000L
                        mic.done = true
                    }
                    detail.text = "Tap to speak again"
                }
            } catch (e: CancellationException) { throw e }
            catch (_: LinkageError) { idle(); headline.text = "Model unavailable" }
            catch (_: Exception) { idle(); headline.text = "Could not run that task" }
        }
    }
}
