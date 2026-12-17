package bridge.phone

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Laya Android (Apache-2.0, ByunByun/laya-android) exported by model-lab/laya/export_bridge.py:
 * an 8-bit ONNX policy and its tokenizer in filesDir/laya. Runs on the CPU in this process, so it
 * also works while the target app is in front. A file named "disabled" there switches back to Gemma.
 */
class Laya(context: Context) : LayaRuntime {
    private val dir = File(context.filesDir, "laya")
    private val policy = File(dir, "policy.onnx")
    private val vocabulary = File(dir, "tokenizer.bin")

    override suspend fun available() = policy.length() == POLICY_SIZE && vocabulary.length() == TOKENIZER_SIZE &&
        !File(dir, "disabled").exists()

    override val tokenizer: LayaTokenizer get() = checkNotNull(loaded) { "tokenizer" }

    private class Held(val session: OrtSession) : AbstractCoroutineContextElement(Held) {
        companion object Key : CoroutineContext.Key<Held>
    }

    private fun sha(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val block = ByteArray(1 shl 20)
            while (true) { val n = input.read(block); if (n < 0) break; digest.update(block, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // Hashing 358 MB takes seconds, so a check is remembered for the same files (size and time) until they change.
    private fun prepare() {
        val stamp = "$POLICY_SHA ${policy.lastModified()} ${vocabulary.lastModified()}"
        val marker = File(dir, "verified")
        if (!verified && runCatching { marker.readText() }.getOrNull() != stamp) {
            check(sha(policy) == POLICY_SHA && sha(vocabulary) == TOKENIZER_SHA) { "integrity" }
            marker.writeText(stamp)
        }
        verified = true
        if (loaded == null) loaded = vocabulary.inputStream().use { LayaTokenizer(it) }
    }

    override suspend fun <T> session(block: suspend () -> T): T {
        if (currentCoroutineContext()[Held] != null) return block()
        return lock.withLock {
            val session = withContext(Dispatchers.Default) {
                val started = android.os.SystemClock.elapsedRealtime()
                prepare()
                OrtSession.SessionOptions().use { options ->
                    options.setIntraOpNumThreads(4)
                    options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    env.createSession(policy.absolutePath, options)
                }.also { loadMillis = android.os.SystemClock.elapsedRealtime() - started }
            }
            session.use { withContext(Held(it)) { block() } }
        }
    }

    override suspend fun logits(rows: List<LayaRow>): List<FloatArray> {
        val session = currentCoroutineContext()[Held]?.session
            ?: return session { logits(rows) }
        return withContext(Dispatchers.Default) { run(session, rows) }
    }

    private fun run(session: OrtSession, rows: List<LayaRow>): List<FloatArray> {
        val tokens = rows.maxOf { it.ids.size }
        val markers = maxOf(1, rows.maxOf { it.markers.size })
        fun longs(size: Int, fill: (Int, java.nio.LongBuffer) -> Unit): java.nio.LongBuffer {
            val b = ByteBuffer.allocateDirect(8 * rows.size * size).order(ByteOrder.nativeOrder()).asLongBuffer()
            rows.indices.forEach { r -> b.position(r * size); fill(r, b) }
            return b.rewind() as java.nio.LongBuffer
        }
        val ids = longs(tokens) { r, b -> rows[r].ids.forEach { b.put(it.toLong()) } }
        val mask = longs(tokens) { r, b -> repeat(rows[r].ids.size) { b.put(1L) } }
        val positions = longs(markers) { r, b -> rows[r].markers.forEach { b.put(it.toLong()) } }
        val flags = ByteBuffer.allocateDirect(rows.size * markers)
        rows.forEachIndexed { r, row -> repeat(row.markers.size) { flags.put(r * markers + it, 1) } }
        val kinds = longs(1) { r, b -> b.put(rows[r].qtype.toLong()) }
        val shape = longArrayOf(rows.size.toLong(), tokens.toLong())
        val inputs = mapOf(
            "input_ids" to OnnxTensor.createTensor(env, ids, shape),
            "attention_mask" to OnnxTensor.createTensor(env, mask, shape),
            "marker_pos" to OnnxTensor.createTensor(env, positions, longArrayOf(rows.size.toLong(), markers.toLong())),
            "marker_mask" to OnnxTensor.createTensor(env, flags, longArrayOf(rows.size.toLong(), markers.toLong()), OnnxJavaType.BOOL),
            "qtype" to OnnxTensor.createTensor(env, kinds, longArrayOf(rows.size.toLong())))
        try {
            session.run(inputs).use { result ->
                @Suppress("UNCHECKED_CAST")
                val out = result[0].value as Array<FloatArray>
                return rows.indices.map { out[it].copyOf(rows[it].markers.size) }
            }
        } finally { inputs.values.forEach { it.close() } }
    }

    companion object {
        private val lock = Mutex()
        private val env by lazy { OrtEnvironment.getEnvironment() }
        @Volatile private var loaded: LayaTokenizer? = null
        @Volatile private var verified = false
        /** Time to verify, read the tokenizer and open the last session, for debug traces. */
        @Volatile var loadMillis = 0L
        const val POLICY_SIZE = 348677898L
        const val POLICY_SHA = "4d853e2c86d5c7102bc114d037fec96990d35c902322da7b26cfc393cce193a3"
        const val TOKENIZER_SIZE = 9416500L
        const val TOKENIZER_SHA = "6d8650042fd05ae7b4dc171b74e04a1a45d16782c91bddee0f45f985c4f49037"
    }
}
