package bridge.lab

import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.*
import com.google.gson.GsonBuilder
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("lab", MODE_PRIVATE) }
    private val report by lazy { File(filesDir, "results.json") }
    private val controls = mutableListOf<View>()
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private lateinit var results: TextView
    private lateinit var start: Button
    private lateinit var export: Button
    private val imports = mutableMapOf<Model, Button>()
    private var busy = false
    private val density get() = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).toInt()

    private fun label(value: String, size: Float = 16f) = TextView(this).apply {
        text = value
        textSize = size
        setPadding(0, dp(8), 0, dp(8))
        body.addView(this)
    }

    private fun button(value: String, action: () -> Unit) = Button(this).apply {
        text = value
        isAllCaps = false
        setOnClickListener { action() }
        body.addView(this)
        controls.add(this)
    }

    private fun option(key: String, title: String) = CheckBox(this).apply {
        text = title
        isChecked = prefs.getBoolean(key, false)
        setOnCheckedChangeListener { _, checked -> prefs.edit().putBoolean(key, checked).apply() }
        body.addView(this)
        controls.add(this)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(44), dp(20), dp(44))
        }
        setContentView(ScrollView(this).apply { addView(body) })
        label("Bridge Model Lab", 27f)
        label("12 requests · RU / EN · CPU × 4\nModels only propose calls. No command runs.")
        for (model in Model.entries) {
            imports[model] = button(model.title) {
                val pick = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    type = "*/*"
                    addCategory(Intent.CATEGORY_OPENABLE)
                }
                startActivityForResult(pick, model.ordinal + 1)
            }
        }
        val triple = option("triple", "Three runs per model")
        val reverse = option("reverse", "Gemma 4 E2B first")
        start = button("Compare models") {
            val order = if (reverse.isChecked) Model.entries.reversed() else Model.entries
            val repeats = if (triple.isChecked) 3 else 1
            background {
                val runs = order.map { model ->
                    benchmark(model, filesDir, File(cacheDir, model.name), repeats) { step ->
                        if (isDestroyed) throw InterruptedException()
                        runOnUiThread { status.text = step }
                    }
                }
                val record = mapOf("device" to Build.MODEL, "api" to Build.VERSION.SDK_INT,
                    "repeats" to repeats, "reports" to runs)
                val temp = File(filesDir, "results.tmp")
                temp.writeText(GsonBuilder().setPrettyPrinting().create().toJson(record))
                check(temp.renameTo(report))
                val summary = runs.joinToString("\n\n") { it.summary() }
                prefs.edit().putString("last", summary).commit()
                "Comparison finished"
            }
        }
        status = label("", 14f)
        results = label("")
        export = button("Save JSON of last comparison") {
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "bridge-results.json")
            }, 10)
        }
        refresh()
    }

    private fun refresh() {
        controls.forEach { it.isEnabled = !busy }
        var ready = true
        for ((model, view) in imports) {
            val present = File(filesDir, model.filename).length() == model.bytes
            ready = ready && present
            view.text = if (present) "✓ ${model.title}" else "Choose · ${model.title}"
        }
        start.isEnabled = ready && !busy
        export.isEnabled = report.exists() && !busy
        results.text = prefs.getString("last", "")
    }

    private fun background(job: () -> String) {
        busy = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        status.text = "Working…"
        refresh()
        worker.execute {
            val message = try { job() } catch (e: Exception) { "Error · ${e.message}" }
            runOnUiThread {
                if (!isDestroyed) {
                    busy = false
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    status.text = message
                    refresh()
                }
            }
        }
    }

    @Deprecated("Platform document picker callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || busy) return
        val uri = data?.data ?: return
        if (requestCode == 10) {
            background {
                checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { it.write(report.readBytes()) }
                "JSON saved"
            }
            return
        }
        val model = Model.entries.getOrNull(requestCode - 1) ?: return
        background {
            val temp = File(filesDir, "import.tmp")
            try {
                checkNotNull(contentResolver.openInputStream(uri)).use { input ->
                    temp.outputStream().use { out ->
                        val block = ByteArray(1024 * 1024)
                        var count = 0L
                        while (true) {
                            val n = input.read(block)
                            if (n < 0) break
                            count += n
                            require(count <= model.bytes) { "Expected ${model.filename}" }
                            out.write(block, 0, n)
                        }
                    }
                }
                model.verify(temp)
                check(temp.renameTo(File(filesDir, model.filename)))
                "Verified · ${model.title}"
            } finally { temp.delete() }
        }
    }

    override fun onDestroy() {
        worker.shutdown()
        super.onDestroy()
    }
}
