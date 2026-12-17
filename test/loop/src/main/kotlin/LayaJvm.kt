package bridge.phone

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.ByteBuffer
import java.nio.LongBuffer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Desktop runtime for the exported Laya policy: same tokenizer and input code as the app, ONNX Runtime for Java. */
class JvmLaya(dir: File) : LayaRuntime, AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use { o ->
        o.setIntraOpNumThreads(4)
        env.createSession(File(dir, "policy.onnx").absolutePath, o)
    }
    override val tokenizer = File(dir, "tokenizer.bin").inputStream().use { LayaTokenizer(it) }
    override suspend fun available() = true
    override fun close() = session.close()

    override suspend fun logits(rows: List<LayaRow>): List<FloatArray> {
        val t = rows.maxOf { it.ids.size }
        val m = maxOf(1, rows.maxOf { it.markers.size })
        fun longs(n: Int, fill: (Int, LongArray) -> Unit) = LongBuffer.wrap(LongArray(rows.size * n).also { a ->
            rows.indices.forEach { r -> val row = LongArray(n); fill(r, row); row.copyInto(a, r * n) } })
        val ids = longs(t) { r, a -> rows[r].ids.forEachIndexed { i, v -> a[i] = v.toLong() } }
        val mask = longs(t) { r, a -> repeat(rows[r].ids.size) { a[it] = 1 } }
        val pos = longs(m) { r, a -> rows[r].markers.forEachIndexed { i, v -> a[i] = v.toLong() } }
        val flags = ByteBuffer.allocateDirect(rows.size * m)
        rows.forEachIndexed { r, row -> repeat(row.markers.size) { flags.put(r * m + it, 1) } }
        val kinds = LongBuffer.wrap(LongArray(rows.size) { rows[it].qtype.toLong() })
        val n = rows.size.toLong()
        val inputs = mapOf(
            "input_ids" to OnnxTensor.createTensor(env, ids, longArrayOf(n, t.toLong())),
            "attention_mask" to OnnxTensor.createTensor(env, mask, longArrayOf(n, t.toLong())),
            "marker_pos" to OnnxTensor.createTensor(env, pos, longArrayOf(n, m.toLong())),
            "marker_mask" to OnnxTensor.createTensor(env, flags, longArrayOf(n, m.toLong()), ai.onnxruntime.OnnxJavaType.BOOL),
            "qtype" to OnnxTensor.createTensor(env, kinds, longArrayOf(n)))
        try {
            session.run(inputs).use { r ->
                @Suppress("UNCHECKED_CAST") val out = r[0].value as Array<FloatArray>
                return rows.indices.map { out[it].copyOf(rows[it].markers.size) }
            }
        } finally { inputs.values.forEach { it.close() } }
    }
}

/** Checks the Kotlin tokenizer, sequence builder and runtime against golden.json from export_bridge.py. */
fun main(args: Array<String>) = runBlocking {
    val dir = File(args[0])
    val golden = JSONObject(File(dir, "golden.json").readText())
    JvmLaya(dir).use { laya ->
        val tok = laya.tokenizer
        var failures = 0
        val texts = golden.getJSONArray("tokens")
        for (i in 0 until texts.length()) {
            val t = texts.getJSONObject(i)
            val want = t.getJSONArray("ids").let { a -> List(a.length()) { a.getInt(it) } }
            val got = tok.encode(t.getString("text"))
            if (got != want) { failures++; println("TOKENS ${t.getString("text")}\n  want $want\n  got  $got") }
        }
        val cases = golden.getJSONArray("cases")
        var decisions = 0
        val times = mutableListOf<Long>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            fun strings(k: String) = c.getJSONArray(k).let { a -> List(a.length()) { a.getString(it) } }
            val rows = LayaInput.rows(tok, c.getString("goal"), strings("history"), strings("candidates"))
            val want = c.getJSONArray("rows")
            rows.forEachIndexed { r, row ->
                val w = want.getJSONObject(r)
                val ids = w.getJSONArray("ids").let { a -> List(a.length()) { a.getInt(it) } }
                val markers = w.getJSONArray("markers").let { a -> List(a.length()) { a.getInt(it) } }
                if (row.ids.toList() != ids || row.markers.toList() != markers) {
                    failures++
                    val at = row.ids.indices.firstOrNull { it >= ids.size || row.ids[it] != ids[it] }
                    println("ROW ${c.getString("key")}[$r] differs at $at: want ${ids.drop((at ?: 0) - 2).take(6)} got ${row.ids.drop((at ?: 0) - 2).take(6)}")
                }
            }
            val start = System.nanoTime()
            val logits = laya.logits(rows)
            times.add((System.nanoTime() - start) / 1_000_000)
            val op = LayaInput.OPERATIONS.keys.toList()[logits[0].indices.maxBy { logits[0][it] }]
            val target = logits[1].indices.maxBy { logits[1][it] }.toString()
            val same = op == c.getString("operation") && target == c.getString("target")
            if (same) decisions++ else println("DECISION ${c.getString("key")}: want ${c.getString("operation")} ${c.getString("target")}, got $op $target")
        }
        println("tokenizer/rows failures: $failures; decisions $decisions/${cases.length()}; median ${times.sorted()[times.size / 2]} ms")
    }
}
