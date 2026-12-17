package bridge.lab.laya

import ai.onnxruntime.*
import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import org.json.JSONArray
import android.widget.*
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import java.util.concurrent.Executors
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Synthetic inputs only. No user apps, accessibility service or network permissions. */
class Probe : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private lateinit var status: TextView
    private lateinit var results: TextView
    private lateinit var rerun: Button
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val accent = getColor(android.R.color.system_accent1_200)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24),dp(56),dp(24),dp(44))
        }
        fun label(value: String, size: Int) = TextView(this).apply {
            textSize = size.toFloat()
            text = value
            setPadding(0,dp(6),0,dp(6))
            column.addView(this,LinearLayout.LayoutParams(-1,-2))
        }
        label("PHONE BRIDGE    /    MODEL LAB",12).apply { setTextColor(accent); letterSpacing = .09f }
        label("Laya Android",32)
        label("INT8   ·   CPU   ·   4 threads",15)
        status = label("Preparing model…",21).apply {
            setTextColor(accent)
            setPadding(dp(18),dp(16),dp(18),dp(16))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(getColor(android.R.color.system_neutral1_900))
            }
        }
        label("14 simulated screens. Measures one decision per screen, excluding tokenization. No access to your apps.",14)
        rerun = Button(this).apply {
            text = "Run again"
            isAllCaps = false
            setOnClickListener { runProbe() }
            column.addView(this,LinearLayout.LayoutParams(-1,dp(56)))
        }
        results = label("",13).apply {
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(7).toFloat(),1f)
        }
        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(android.R.color.system_neutral1_1000))
            addView(column)
        })
        runProbe()
    }

    private fun runProbe() {
        rerun.isEnabled = false
        results.text = ""
        status.text = "Preparing model…"
        worker.execute {
            val report = runCatching { benchmark() }.getOrElse {
                android.util.Log.e("LayaProbe","Synthetic benchmark failed",it)
                "Test unavailable · ${it.javaClass.simpleName}"
            }
            File(filesDir,"report.txt").writeText(report)
            runOnUiThread {
                status.text = report.substringBefore("\n\n")
                results.text = report.substringAfter("\n\n","")
                rerun.isEnabled = true
            }
        }
    }

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }

    private fun tensor(env: OrtEnvironment, name: String, data: JSONArray): OnnxTensor {
        val shape = if (name == "qtype") longArrayOf(2) else longArrayOf(2,data.length()/2L)
        if (name == "marker_mask") {
            val buffer = ByteBuffer.allocateDirect(data.length())
            repeat(data.length()) { buffer.put(data.getInt(it).toByte()) }
            buffer.rewind()
            return OnnxTensor.createTensor(env,buffer,shape,OnnxJavaType.BOOL)
        }
        val values = ByteBuffer.allocateDirect(8*data.length()).order(ByteOrder.nativeOrder()).asLongBuffer()
        repeat(data.length()) { values.put(data.getLong(it)) }
        values.rewind()
        return OnnxTensor.createTensor(env,values,shape)
    }

    private fun benchmark(): String {
        val inputs = JSONArray(assets.open("probes.json").bufferedReader().use { it.readText() })
        val file = File(cacheDir,"policy.onnx")
        if (file.length() != assets.openFd("policy.onnx").use { it.length }) {
            val temp = File(cacheDir,"model.tmp")
            assets.open("policy.onnx").use { source -> temp.outputStream().use { source.copyTo(it) } }
            check(temp.renameTo(file))
        }
        val env = OrtEnvironment.getEnvironment()
        val clock = SystemClock::elapsedRealtime
        val start = clock()
        val durations = mutableListOf<Long>()
        var same = 0
        var score = 0
        val output = StringBuilder()
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(4)
            env.createSession(file.path,options).use { session ->
                output.appendLine("Decision time by screen")
                output.appendLine("Load ${clock()-start} ms")
                repeat(inputs.length()) { i ->
                    check(!Thread.interrupted())
                    runOnUiThread { status.text = "Testing screen ${i+1} of ${inputs.length()}" }
                    val row = inputs.getJSONObject(i)
                    val tensors = session.inputNames.associateWith { name ->
                        tensor(env,name,row.getJSONObject("inputs").getJSONArray(name))
                    }
                    try {
                        val before = clock()
                        session.run(tensors).use { result ->
                            val elapsed = clock()-before
                            durations.add(elapsed)
                            val resultRows = result[0].value as Array<*>
                            val winners = resultRows.map { raw ->
                                val values = raw as FloatArray
                                values.indices.maxBy { values[it] }
                            }
                            val reference = row.getJSONArray("reference")
                            val match = winners.size == 2 && winners.indices.all { reference.getInt(it) == winners[it] }
                            if (match) same++
                            val expected = row.getJSONArray("expected")
                            val correct = expected.getInt(0) == winners[0] &&
                                (expected.getInt(1) == -1 || expected.getInt(1) == winners[1])
                            if (correct) score++
                            val name = row.getString("key").padEnd(11)
                            output.appendLine("$name ${elapsed.toString().padStart(4)} ms   " + if (correct) "OK" else "MISS")
                        }
                    } finally { tensors.values.forEach { it.close() } }
                }
            }
        }
        val times = durations.sorted()
        val median = (times[(times.size-1)/2]+times[times.size/2])/2.0
        return "$score/${times.size} correct\n$median ms median\n\n$output\nMatches PyTorch $same/${times.size}"
    }
}
