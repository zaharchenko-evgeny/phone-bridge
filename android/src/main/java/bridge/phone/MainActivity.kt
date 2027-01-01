package bridge.phone

import android.app.KeyguardManager
import android.content.*
import android.graphics.Bitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import android.text.InputType
import android.view.WindowManager
import android.widget.*
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import org.json.JSONArray
import kotlinx.coroutines.*

class MainActivity : PhoneUi(), AgentLink.Ui {
    companion object { const val CLOUDFLARE = "https://api.cloudflare.com" }
    private val catalog by lazy { ToolCatalog(applicationContext) }
    private val gemma by lazy { Gemma(applicationContext, catalog) }
    private val laya by lazy { Laya(applicationContext) }
    private val agent by lazy { LocalAgent(Nano(catalog), gemma, gemma.supported, laya, LiveMode(applicationContext)) }
    private val grants by lazy { Grants(applicationContext, catalog) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var ready = false
    private val STRUCTURED = AgentLink.STRUCTURED_TOOLS.split(",")
    private val http = OkHttpClient.Builder().followRedirects(false).build()
    private val main = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private val prefs by lazy { getSharedPreferences("access", MODE_PRIVATE) }
    private var agents: LinearLayout? = null
    private var showQr = false
    private var qr: AlertDialog? = null
    private val origin get() = prefs.getString("origin", "")!!
    private val enabled get() = prefs.getBoolean("enabled", false)
    private var prompt: AlertDialog? = null
    private var visible = false
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
        restore()
    }

    private fun agentPage(): LinearLayout {
        val body = page("Agents")
        val local = body.panel()
        val model = local.label("On-device assistant",20f)
        val speech = Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        local.label(if (speech.resolveActivity(packageManager) != null)
            "Voice input uses the Android speech provider and may use a network connection."
            else "No Android speech provider installed. You can type a task instead.",14f)
        scope.launch {
            val state = withContext(Dispatchers.IO) { agent.availability() }
            ready = state.ready
            model.text = when (state) {
                Availability.GEMMA -> "Gemma 4 E2B · On device"
                Availability.NANO -> "Gemini Nano · On device"
                Availability.LAYA -> "Laya · Screen control on device"
                Availability.LIVE -> "Live · Cloud model"
                Availability.INSTALL -> "Local model · Not installed"
                Availability.UNSUPPORTED -> "Local model unavailable"
            }
        }
        screenModel(body.panel())
        live(body.panel())
        body.button("Request history") {
            val history = AgentHistory(this)
            AlertDialog.Builder(this).setTitle("Recent agent requests")
                .setMessage("Last 50 requests received by this phone. A missing entry cannot tell you whether the client asked for approval.\n\n" + history.read())
                .setPositiveButton("Close",null)
                .setNeutralButton("Clear history") { _, _ -> history.clear() }.show()
        }
        return body
    }

    /** Laya: the local model made for accessibility trees. Installed here, without a computer. */
    private fun screenModel(box: LinearLayout) {
        if (!laya.supported) return box.label("Fast screen control needs a 64-bit phone.",15f).let { }
        box.label("Fast screen control",20f)
        if (laya.installed()) { box.label("Laya is installed. It picks buttons on this phone, without the internet.",15f); return }
        box.label("Laya is a small model made for Android screens. It works in apps on this phone, without the internet. " +
            "It does not write text or answer questions.",15f)
        lateinit var button: Button
        button = box.button("Install Laya · 358 MB",true) {
            button.isEnabled = false
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            scope.launch {
                val error = laya.installError { p -> runOnUiThread { button.text = "Downloading · $p%" } }
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                if (error == null) { box.removeAllViews(); screenModel(box); ready = true; AgentLink.modelChanged() }
                else { button.isEnabled = true; button.text = error }
            }
        }
    }

    private fun live(box: LinearLayout) {
        val settings = LiveMode(this)
        fun draw() {
            box.removeAllViews()
            box.label("Live mode",20f)
            if (settings.hasKey) {
                box.label("Your OpenAI key is stored on this phone. Turn Live on for single apps in Apps.",15f)
                box.button("Model · ${settings.model}") {
                    val input = EditText(this).apply { setText(settings.model); isSingleLine = true }
                    AlertDialog.Builder(this).setTitle("OpenAI model").setView(input)
                        .setPositiveButton("Save") { _, _ ->
                            if (!settings.setModel(input.text.toString().trim()))
                                Toast.makeText(this,"Check the model name.",Toast.LENGTH_SHORT).show()
                            draw()
                        }.setNegativeButton("Cancel",null).show()
                }
                box.button("Remove key") { settings.forget(); AgentLink.modelChanged(); draw() }
                return
            }
            box.label("Optional. An OpenAI model works in apps you choose: it can write text and handle longer tasks. " +
                "The contents of those apps are sent to OpenAI during a task, and you pay with your own key. Off for every app until you turn it on.",15f)
            val key = EditText(this).apply {
                hint = "OpenAI API key"
                textSize = 15f
                minHeight = dp(54)
                isSingleLine = true
                isSaveEnabled = false
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setOnFocusChangeListener { _, focused -> secure(focused) }
                box.addView(this)
            }
            box.button("Save key") {
                val value = key.text.toString().filterNot { it.isWhitespace() }
                if (!settings.setKey(value)) return@button Toast.makeText(this,"Check the key. It starts with sk-.",Toast.LENGTH_SHORT).show()
                key.text.clear()
                key.clearFocus()
                secure(false)
                draw()
            }
        }
        draw()
    }

    private fun restore() {
        agents = null
        val url = origin
        if (url.isEmpty()) return setup()
        if (runCatching { DeviceKey.open(url, prefs.getString("secret", "")!!) }.getOrNull() == null) {
            reset()
            statusView.text = "Key unavailable. Pair the gateway again."
            return
        }
        val body = agentPage()
        val box = body.panel(true)
        statusView = box.label(if (enabled) "Connecting…" else "Access off", 20f)
        box.label(url.removePrefix("https://"), 14f)
        box.toggle("Allow remote access", enabled).setOnCheckedChangeListener { _, on ->
            prefs.edit().putBoolean("enabled", on).apply()
            if (on) AgentLink.start(this) else AgentLink.stop(this)
        }
        box.label("Stays connected in the background. Turn it off here or from the notification.", 14f)
        box.toggle("Always on", AlwaysOn.enabled(this)).setOnCheckedChangeListener { _, on -> AlwaysOn.set(this, on) }
        box.label("While agents are connected, the screen stays on and wakes for screen tasks, so agents can use " +
            "app controls hands-free. Uses more battery. A secure lock still blocks screen tasks; Smart Lock can keep " +
            "the phone unlocked, for example in your car.", 14f)
        val invite = body.panel(true)
        invite.label("Connect an agent", 22f)
        invite.label("Copy the link or show the QR code and add it as an MCP server in your agent. Then allow it here.")
        invite.button("Copy MCP link", true) { invite(false) }
        invite.button("Show QR code") { invite(true) }
        agents = column().also { body.addView(it) }
        body.button("Forget gateway") {
            AlertDialog.Builder(this).setTitle("Forget gateway?")
                .setMessage("Revoke agents first. This removes the device key from your phone. The Worker stays in Cloudflare.")
                .setPositiveButton("Forget") { _, _ -> reset() }.setNegativeButton("Cancel", null).show()
        }
        if (enabled) AgentLink.start(this)
        AgentLink.send("""{"type":"list"}""")
    }

    private fun setup() {
        val body = agentPage()
        // Two steps. The agent link exists only after this phone has a gateway in the user's own account.
        val box = body.panel(true)
        box.label("1 · Set up your gateway", 22f)
        box.label("External agents reach this phone through a small gateway in your own free Cloudflare account. " +
            "Nothing passes through anyone else. Do this once.")
        box.label("a. Sign in to Cloudflare, or create a free account.", 14f)
        box.button("Create a Cloudflare account") { open(CloudflareSetup.SIGN_UP) }
        box.label("b. Create an access token. The form is filled in: it can only manage Workers in your account. " +
            "Tap Continue, then Create token, then copy it.", 14f)
        box.button("Create access token", true) { open(CloudflareSetup.TEMPLATE) }
        box.label("c. Paste the token here. Phone Bridge deploys the gateway from this phone.", 14f)
        val cloud = EditText(this).apply {
            hint = "Cloudflare API token"
            textSize = 15f
            minHeight = dp(54)
            isSingleLine = true
            isSaveEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setOnFocusChangeListener { _, focused -> secure(focused) }
            box.addView(this)
        }
        box.button("Paste") {
            val clip = getSystemService(ClipboardManager::class.java)?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.filterNot { it.isWhitespace() }
            if (clip != null && CloudflareSetup.TOKEN.matches(clip)) cloud.setText(clip)
            else Toast.makeText(this, "Copy the token in Cloudflare first.", Toast.LENGTH_SHORT).show()
        }
        box.button("Set up gateway", true) {
            val token = cloud.text.toString().filterNot { it.isWhitespace() }
            if (!CloudflareSetup.TOKEN.matches(token)) { statusView.text = "Paste the token from Cloudflare."; return@button }
            cloud.text.clear()
            cloud.clearFocus()
            secure(false)
            getSystemService(ClipboardManager::class.java)?.clearPrimaryClip()
            configure {
                val gateway = CloudflareSetup(applicationContext).deploy(token) { step -> main.post { statusView.text = step } }
                // Kept only on this phone, sealed by Android Keystore, to update or remove the gateway later.
                getSharedPreferences("cloudflare", MODE_PRIVATE).edit()
                    .putString("token", DeviceKey.seal(CLOUDFLARE, token))
                    .putString("version", CloudflareSetup(applicationContext).bundled()).commit()
                gateway.url to gateway.deviceToken
            }
        }
        statusView = box.label("", 14f)
        val next = body.panel()
        next.label("2 · Connect an agent", 20f)
        next.label("After step 1 this screen gives you a link and a QR code for Claude, ChatGPT or another MCP client.", 15f)
        next.button("Copy MCP link", true) {}.apply { isEnabled = false; alpha = 0.4f }
        val form = body.panel()
        form.label("Already have a gateway?", 17f)
        form.label("Enter its address and the pairing code from npm run personal. The code expires in 2 minutes.", 14f)
        fun field(title: String) = EditText(this).apply {
            hint = title
            textSize = 15f
            minHeight = dp(54)
            isSingleLine = true
            isSaveEnabled = false
            setOnFocusChangeListener { _, focused -> secure(focused) }
            form.addView(this)
        }
        val host = field("https://name.account.workers.dev").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val code = field("One-time code").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        form.button("Connect gateway", true) {
            val url = host.text.toString().trim().trimEnd('/')
            val secret = code.text.toString().trim()
            code.text.clear()
            pair(url, secret)
        }
    }

    /** Hide the screen from screenshots and recents only while a secret field is being edited. */
    private fun secure(on: Boolean) {
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    private fun open(uri: android.net.Uri) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
            .onFailure { Toast.makeText(this, "No browser found.", Toast.LENGTH_SHORT).show() }
    }

    private fun pair(url: String, secret: String) {
        if (!url.matches(Regex("https://[a-zA-Z0-9.-]+")) || !secret.matches(Regex("[a-f0-9-]{72}"))) {
            statusView.text = "Check the HTTPS address and code."
            return
        }
        configure {
            val request = Request.Builder().url("$url/pair")
                .header("Authorization", "Bearer $secret").post(ByteArray(0).toRequestBody()).build()
            url to http.newCall(request).execute().use {
                check(it.isSuccessful)
                JSONObject(it.body!!.string()).getString("token")
            }
        }
    }

    /**
     * Pairing handed over by npm run personal through USB. It writes the address and one-time code into
     * this app's private storage with run-as, so they never appear in a URL, an intent or a log. The file
     * is used once and only while fresh.
     */
    private fun staged(): Pair<String, String>? {
        val file = java.io.File(filesDir, "pair.json")
        if (!file.isFile) return null
        val fresh = System.currentTimeMillis() - file.lastModified() in 0..120_000
        val data = runCatching { JSONObject(file.readText()) }.getOrNull()
        file.delete()
        if (!fresh || data == null) return null
        return data.optString("url") to data.optString("code")
    }

    private fun configure(operation: () -> Pair<String, String>) {
        val attempt = ++generation
        statusView.text = "Connecting…"
        Thread {
            val outcome = runCatching {
                val (url, token) = operation()
                url to DeviceKey.seal(url, token)
            }
            val result = outcome.getOrNull()
            // Setup errors from Cloudflare are safe to show: they never contain the token.
            val reason = (outcome.exceptionOrNull() as? CloudflareSetup.Failure)?.message
            main.post {
                if (attempt != generation) return@post
                if (result == null || !prefs.edit().clear().putString("origin", result.first)
                        .putString("secret", result.second).putBoolean("enabled", true).commit()) {
                    statusView.text = reason ?: "Could not connect. Check your network and the token or code."
                } else restore()
            }
        }.start()
    }

    private fun reset() {
        generation++
        AgentLink.stop(this)
        prefs.edit().clear().apply()
        getSharedPreferences("cloudflare", MODE_PRIVATE).edit().clear().apply()
        setup()
    }

    private fun invite(qrCode: Boolean) {
        showQr = qrCode
        if (!AgentLink.send("""{"type":"invite"}"""))
            Toast.makeText(this, "Turn on remote access and wait for the connection first.", Toast.LENGTH_LONG).show()
    }

    override fun status(text: String) { if (::statusView.isInitialized && origin.isNotEmpty()) statusView.text = text }
    override fun forgotten() { if (visible) setup() }

    override fun invited() {
        if (!visible) return
        val link = "$origin/mcp"
        if (!showQr) {
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("MCP", link))
            Toast.makeText(this, "Link copied. Connect within 3 minutes.", Toast.LENGTH_SHORT).show()
            return
        }
        val matrix = QRCodeWriter().encode(link, BarcodeFormat.QR_CODE, 600, 600)
        val pixels = IntArray(360000) { if (matrix[it % 600, it / 600]) -16777216 else -1 }
        val picture = ImageView(this).apply {
            adjustViewBounds = true
            contentDescription = link
            setImageBitmap(Bitmap.createBitmap(pixels, 600, 600, Bitmap.Config.ARGB_8888))
        }
        qr = AlertDialog.Builder(this).setTitle("MCP link · 3 minutes").setView(picture)
            .setPositiveButton("Done", null).show()
        val current = qr
        main.postDelayed({ current?.dismiss() }, 180000)
    }

    override fun agents(message: JSONObject) {
        val agents = agents ?: return
        agents.removeAllViews()
        val list = message.getJSONArray("agents")
        if (list.length() == 0) agents.label("No connected agents yet", 15f)
        for (i in 0 until list.length()) {
            val item = list.getJSONObject(i)
            val id = item.getString("id")
            val box = agents.panel()
            box.label(item.getString("name"), 20f)
            box.label(item.getString("origin") + " · " + AgentHistory.key(id).take(8), 14f)
            // One line: which apps this agent can use. Agents approved with the default follow the Apps tab.
            val apps = if (grants.followsApps(id)) "All apps allowed in the Apps tab"
                else (catalog.apps().filter { app -> app.actions.any { it in grants.rights(id) } }.map { it.name } +
                    IntentCatalog(this, catalog).enabledApps().filterKeys { it in grants.intents(id) }.values +
                    ScreenApps(this).targets().filter { it.key in grants.screens(id) }.map { it.label })
                    .distinct().joinToString(", ").ifEmpty { "Status only" }
            val date = java.text.DateFormat.getDateInstance(java.text.DateFormat.MEDIUM).format(java.util.Date(item.getLong("expires")))
            box.label(if (item.getLong("expires") - System.currentTimeMillis() > 365 * 86400000L) apps else "$apps · until $date", 14f)
            box.button("Revoke access") {
                grants.revoke(id)
                AgentLink.send(JSONObject().put("type", "revoke").put("id", id).toString())
            }
        }
    }

    override fun consent(c: JSONObject) {
        qr?.dismiss()
        val expires = c.getLong("expires")
        val id = c.getString("id")
        fun unlocked() = visible && getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
        if (!unlocked() || expires - System.currentTimeMillis() !in 1..125000L || prompt?.isShowing == true) return
        val form = column().apply { setPadding(dp(24),dp(8),dp(24),dp(8)) }
        form.label(c.getString("name") + " · " + android.net.Uri.parse(c.getString("origin")).host, 17f)
        form.label("Allow only if the agent shows the same code.", 14f)
        val extraNames = c.optJSONArray("extra") ?: JSONArray()
        val requested = (0 until extraNames.length()).map(extraNames::getString).toMutableSet()
        if (c.getBoolean("navigate")) requested.add("navigate")
        val textAllowed = ready && "local_task" in requested
        val supported = catalog.allowed().filter { it != Capability.STOPWATCH && it.tool in requested }
        val native = catalog.apps().filter { app -> catalog.approved(app) && app.actions.any { it in supported } }
            .associateBy { it.target }
        val structured = STRUCTURED.filter { it in requested }
        val screens = if (textAllowed || "run_scenario" in structured) ScreenApps(this).targets().associateBy { it.key } else emptyMap()
        val intentApps = if (structured.isEmpty()) emptyMap() else IntentCatalog(this, catalog).enabledApps()
        val keys = native.keys + screens.keys + intentApps.keys
        val all = form.toggle("All apps allowed in the Apps tab (${keys.size})", true)
        val list = column().apply { visibility = android.view.View.GONE }
        form.addView(list)
        all.setOnCheckedChangeListener { _, on -> list.visibility = if (on) android.view.View.GONE else android.view.View.VISIBLE }
        val choices = keys.associateWith { pkg ->
            list.toggle((screens[pkg]?.label ?: native[pkg]?.name ?: intentApps.getValue(pkg)) +
                if (ScreenApps(this).sensitive(pkg)) " · sensitive system app" else "", true).also {
                val titles = native[pkg]?.actions.orEmpty().filter { it in supported }.map { it.title }
                list.label((titles + listOfNotNull(screens[pkg]?.let { "Screen controls" },
                    intentApps[pkg]?.let { "Intents" })).joinToString(" · "),14f)
            }
        }
        fun answer(allow: Boolean) {
            if (!unlocked() || expires <= System.currentTimeMillis()) return
            val days = 0 // Until revoked on this phone.
            val follow = all.isChecked
            val selection = if (follow) keys else choices.filterValues { it.isChecked }.keys
            val apps = selection.mapNotNull(native::get)
            val screenKeys = selection.intersect(screens.keys).intersect(ScreenApps(this).targets().map { it.key }.toSet())
            val actions = apps.flatMap { it.actions }.filter { it in supported && it in catalog.allowed() }
            val navigate = Capability.NAVIGATE in actions
            val extra = actions.filter { it != Capability.NAVIGATE }.mapTo(mutableSetOf()) { it.tool }
            if (textAllowed) extra.add("local_task")
            val intentKeys = selection.intersect(intentApps.keys)
            if (intentKeys.isNotEmpty() || follow) extra.addAll(structured)
            if (follow) supported.filter { it != Capability.NAVIGATE }.mapTo(extra) { it.tool }
            if (allow && !prefs.edit().putStringSet("apps.$id", apps.map { it.target }.toSet())
                    .putStringSet("intents.$id", intentKeys).putBoolean("all.$id", follow)
                    .putStringSet("screen.$id", screenKeys).putStringSet("extra.$id", extra).putBoolean("maps.$id", navigate)
                    .putLong("until.$id", System.currentTimeMillis() + 3650 * 86400000L).commit()) return
            AgentLink.send(JSONObject().put("type","answer").put("id",id).put("allow",allow)
                .put("navigate",navigate).put("extra",JSONArray(extra)).put("days",days).toString())
        }
        val dialog = AlertDialog.Builder(this).setTitle("Code " + c.getString("digits"))
            .setView(ScrollView(this).apply { addView(form) })
            .setPositiveButton("Allow") { _, _ -> answer(true) }
            .setNegativeButton("Decline") { _, _ -> answer(false) }
            .setOnCancelListener { answer(false) }.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
        prompt = dialog
        main.postDelayed({ dialog.dismiss() }, expires - System.currentTimeMillis())
    }

    override fun onResume() {
        super.onResume()
        visible = true
        AgentLink.ui = this
        if (origin.isEmpty()) staged()?.let { (url, code) -> pair(url, code) }
        else if (enabled) AgentLink.start(this)
        AgentLink.send("""{"type":"list"}""")
    }

    override fun onPause() {
        visible = false
        if (AgentLink.ui === this) AgentLink.ui = null
        qr?.dismiss()
        prompt?.dismiss()
        prompt = null
        super.onPause()
    }

    override fun onDestroy() {
        generation++
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
