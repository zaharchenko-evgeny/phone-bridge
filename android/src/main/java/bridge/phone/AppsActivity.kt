package bridge.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.widget.*

class AppsActivity : PhoneUi() {
    private val catalog by lazy { ToolCatalog(applicationContext) }
    private var dialog: AlertDialog? = null
    private var filter = 0
    private var query = ""
    override fun onResume() {
        super.onResume()
        val body = page("Apps")
        body.label("Only apps you allow can be used by your assistant.", 15f)
        val supported = catalog.apps().associateBy { it.target }
        val screens = ScreenApps(this)
        val eligible = screens.installed().associateBy { it.key }
        val candidates = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val installed = packageManager.queryIntentActivities(candidates, 0)
            .filter { it.activityInfo.exported && it.activityInfo.enabled && it.activityInfo.packageName != packageName }
            .associate { it.activityInfo.packageName to it.loadLabel(packageManager).toString().take(70) }
        val entries = (installed + supported.mapValues { it.value.name }).entries
            .sortedWith(compareBy({ it.key !in supported && it.key !in eligible },{ it.value.lowercase() }))
        val search = EditText(this).apply {
            hint = "Search apps"
            isSingleLine = true
            setText(query)
            setTextColor(ink)
            setHintTextColor((ink and 0xffffff) or 0xab000000.toInt())
            background = shape(card,24)
            setPadding(dp(18),0,dp(18),0)
            textSize = 16f
        }
        body.addView(search,LinearLayout.LayoutParams(-1,dp(52)).apply { topMargin = dp(12) })
        val filters = LinearLayout(this)
        body.addView(filters)
        val list = column()
        val screen = body.button(if (ScreenService.ready) "Screen access · On" else "Optional screen access") { screenAccess() }
        screen.background = shape(tint,26)
        body.addView(list)
        fun refresh() {
            list.removeAllViews()
            filters.removeAllViews()
            for ((i,title) in listOf("All","Allowed").withIndex()) {
                val tab = filters.button(title) { filter = i; refresh() }
                tab.background = shape(if (i == filter) primary else surface,24)
                tab.setTextColor(if (i == filter) onPrimary else ink)
                tab.isSelected = i == filter
                tab.textSize = 14f
                tab.setPadding(dp(4),0,dp(4),0)
                tab.layoutParams = LinearLayout.LayoutParams(0,dp(48),1f).apply { topMargin = dp(12) }
            }

            for ((pkg,title) in entries) {
                val app = supported[pkg]
                val target = eligible[pkg]
                val granted = target != null && screens.approved(target)
                val native = app != null && catalog.approved(app)
                val available = app != null || target != null
                if (!title.contains(query, true) || filter == 1 && !native && !granted) continue
                val panel = list.panel()
                val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
                val icon = ImageView(this).apply { setImageDrawable(runCatching { packageManager.getApplicationIcon(pkg) }.getOrNull()) }
                row.addView(icon,LinearLayout.LayoutParams(dp(34),dp(34)).apply { marginEnd = dp(12) })
                val wrap = column()
                row.addView(wrap,LinearLayout.LayoutParams(0,-2,1f))
                if (available) {
                    wrap.toggle(title,native || granted).apply {
                        isEnabled = app != null || granted || ScreenService.ready
                        setOnCheckedChangeListener { _, on ->
                            fun apply() {
                                if (target != null && (!on || ScreenService.ready)) screens.set(target,on)
                                if (app != null) catalog.approve(app,on)
                                list.post { refresh() }
                            }
                            if (on && screens.sensitive(pkg)) confirmSensitive(title, ::apply) { list.post { refresh() } }
                            else apply()
                        }
                    }
                } else wrap.label(title)
                panel.addView(row)
                if (app != null) panel.label(app.summary,14f)
                if (available && screens.sensitive(pkg)) panel.label("Sensitive system app",14f)
                when {
                    !available -> panel.label("Protected or unavailable to Phone Bridge",14f)
                    target == null -> Unit
                    !ScreenService.ready -> panel.label("Screen controls require Accessibility",14f)
                    native && !granted -> panel.button("Also allow screen controls") {
                        if (screens.sensitive(pkg)) confirmSensitive(title, { screens.set(target,true); refresh() }) {}
                        else { screens.set(target,true); refresh() }
                    }
                    else -> panel.label("Screen controls · In ${target.label}, …",14f)
                }
                if (target != null && granted && ScreenService.ready) {
                    val live = LiveMode(this)
                    val on = screens.live(target)
                    if (on || live.hasKey) panel.toggle(if (on) "Live · screen goes to OpenAI" else "Live · cloud model",on)
                        .setOnCheckedChangeListener { _, want ->
                            if (!want) { screens.setLive(target,false); AgentLink.modelChanged(); list.post { refresh() } }
                            else confirmLive(title, { screens.setLive(target,true); AgentLink.modelChanged(); list.post { refresh() } }) { list.post { refresh() } }
                        }
                }
            }
            if (list.childCount == 0) list.label(if (query.isBlank()) "No apps allowed yet." else "No matching apps.")
        }
        refresh()
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { query = s.toString().trim(); refresh() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
    }

    /** System apps can call, message, pay, install apps or change settings. Ask before enabling one. */
    private fun confirmSensitive(title: String, yes: () -> Unit, no: () -> Unit) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this).setTitle("Allow $title?")
            .setMessage("This is a sensitive system app. An agent you allow could change device settings, grant permissions, " +
                "place calls, send messages, install apps or buy things here. Phone Bridge cannot undo that. " +
                "Allow it only on a test device and only for agents you trust.")
            .setPositiveButton("Allow") { _, _ -> yes() }
            .setNegativeButton("Cancel") { _, _ -> no() }
            .setOnCancelListener { no() }
            .show()
    }

    private fun confirmLive(title: String, yes: () -> Unit, no: () -> Unit) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this).setTitle("Turn on Live for $title?").setMessage(LiveMode.DISCLOSURE)
            .setPositiveButton("Turn on") { _, _ -> yes() }
            .setNegativeButton("Cancel") { _, _ -> no() }
            .setOnCancelListener { no() }
            .show()
    }

    private fun screenAccess() {
        val content = column().apply { setPadding(dp(20),dp(8),dp(20),dp(16)) }
        val row = content.panel()
        row.label("Accessibility", 19f)
        row.label("When you or an authorized agent requests a task, Phone Bridge reads controls, taps, scrolls and types in apps you allow. This can change or send data. Labels stay on your phone, except in apps where you turn on Live. Stop by leaving the app or locking the phone.", 15f)
        row.button(if (ScreenService.ready) "Manage service" else "Open Android settings", true) {
            dialog?.dismiss()
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        val cast = content.panel()
        cast.label("Screen capture test", 18f)
        cast.label("Select one app for a 10-second test. Frames are discarded immediately and never sent to the model. Android asks before each session.", 15f)
        ProjectionProbe.outcome?.let { cast.label(it, 14f) }
        if (Build.VERSION.SDK_INT >= 34) cast.button("Request capture") {
            dialog?.dismiss()
            startActivityForResult(getSystemService(MediaProjectionManager::class.java)?.createScreenCaptureIntent() ?: return@button, 71)
        } else cast.label("Requires Android 14 or later.", 14f)
        dialog = AlertDialog.Builder(this).setTitle("Screen access")
            .setView(ScrollView(this).apply { addView(content) }).setPositiveButton("Close", null).show().rounded()
    }
    @Deprecated("Activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode == 71 && resultCode == Activity.RESULT_OK && data != null && Build.VERSION.SDK_INT >= 34)
            startForegroundService(Intent(this,ProjectionProbe::class.java).putExtra("data",data))
    }
}
