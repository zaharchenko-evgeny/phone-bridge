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
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Laya Android (Apache-2.0, ByunByun/laya-android) exported by model-lab/laya/export_bridge.py:
 * an 8-bit ONNX policy and its tokenizer in filesDir/laya. Runs on the CPU in this process, so it
 * also works while the target app is in front. A file named "disabled" there switches back to Gemma.
 */
class Laya(context: Context) : LayaRuntime, Warmable {
    private val app = context.applicationContext
    private val dir = File(context.filesDir, "laya")
    private val policy = File(dir, "policy.onnx")
    private val vocabulary = File(dir, "tokenizer.bin")

    val supported = android.os.Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" }

    fun installed() = policy.length() == POLICY_SIZE && vocabulary.length() == TOKENIZER_SIZE

    override suspend fun available() = supported && installed() && !File(dir, "disabled").exists()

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
        val stamp = "${POLICY_SHA.joinToString()} ${policy.lastModified()} ${vocabulary.lastModified()}"
        val marker = File(dir, "verified")
        if (!verified && runCatching { marker.readText() }.getOrNull() != stamp) {
            check(sha(policy) in POLICY_SHA && sha(vocabulary) == TOKENIZER_SHA) { "integrity" }
            marker.writeText(stamp)
        }
        verified = true
        if (loaded == null) loaded = vocabulary.inputStream().use { LayaTokenizer(it) }
    }

    override suspend fun <T> session(block: suspend () -> T): T {
        if (currentCoroutineContext()[Held] != null) return block()
        return lock.withLock {
            // used() also runs after a cancelled load, so an opened model never stays without its timer.
            try { withContext(Held(open())) { block() } } finally { used() }
        }
    }

    /** Opens the model before it is needed. It then stays open for [KEEP_MS] after the last use. */
    override suspend fun warm() { if (available()) lock.withLock { try { open() } finally { used() } } }

    // Opening takes 1-2.6 s (measured on the emulator), several times a whole decision, so the session is kept.
    private suspend fun open(): OrtSession = held ?: withContext(Dispatchers.Default) {
        val started = android.os.SystemClock.elapsedRealtime()
        prepare()
        OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(4)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            env.createSession(policy.absolutePath, options)
        }.also {
            loadMillis = android.os.SystemClock.elapsedRealtime() - started
            held = it
            watchMemory()
        }
    }

    private fun used() {
        closing?.cancel()
        closing = scope.launch { delay(KEEP_MS); lock.withLock { close() } }
    }

    private fun watchMemory() {
        if (watching) return
        watching = true
        app.registerComponentCallbacks(object : android.content.ComponentCallbacks2 {
            // Android asks for memory back. A running task holds the lock and keeps its model.
            override fun onTrimMemory(level: Int) { if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) free() }
            @Deprecated("Component callback") override fun onLowMemory() = free()
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
            private fun free() { if (lock.tryLock()) try { close() } finally { lock.unlock() } }
        })
    }

    private fun close() { held?.close(); held = null }

    /**
     * Downloads the two exported files. Each is checked for size and SHA-256 before it replaces anything,
     * so the download server cannot supply a different model. Runs only after a tap in Phone Bridge.
     */
    suspend fun install(progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (installed()) { File(dir, "disabled").delete(); return@withLock }
            dir.mkdirs()
            if (dir.usableSpace < POLICY_SIZE + TOKENIZER_SIZE + 200_000_000L) throw IOException("space")
            val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
            val total = POLICY_SIZE + TOKENIZER_SIZE
            var before = 0L
            var percent = -1
            for (part in listOf(Part(vocabulary, TOKENIZER_SIZE, setOf(TOKENIZER_SHA)), Part(policy, POLICY_SIZE, POLICY_SHA))) {
                if (part.file.length() != part.size) fetch(client, part) { done ->
                    val p = ((before + done) * 100 / total).toInt()
                    if (p != percent) { percent = p; progress(p) }
                }
                before += part.size
            }
            File(dir, "disabled").delete()
            verified = false
            loaded = null
            close()
        }
    }

    /** [install] for a button: null on success, else a short text that invites another try. */
    suspend fun installError(progress: (Int) -> Unit): String? = try { install(progress); null }
        catch (e: IOException) {
            when (e.message) {
                "space" -> "Free up 600 MB and try again"
                "integrity", "size" -> "Verification failed · retry"
                "HTTP 404" -> "Model is not published yet · retry"
                else -> "Download failed · retry"
            }
        }

    private class Part(val file: File, val size: Long, val sha: Set<String>)

    private suspend fun fetch(client: OkHttpClient, part: Part, progress: (Long) -> Unit) {
        val temp = File(dir, part.file.name + ".download")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            client.newCall(Request.Builder().url(SOURCE + part.file.name).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val input = checkNotNull(response.body).byteStream()
                temp.outputStream().use { out ->
                    var count = 0L
                    val block = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(block)
                        if (n < 0) break
                        count += n
                        if (count > part.size) throw IOException("size")
                        digest.update(block, 0, n)
                        out.write(block, 0, n)
                        progress(count)
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (temp.length() != part.size || hash !in part.sha || !temp.renameTo(part.file)) throw IOException("integrity")
        } finally { temp.delete() }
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
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        /** The open model, shared by all users in this process and guarded by [lock]. */
        private var held: OrtSession? = null
        private var closing: Job? = null
        private var watching = false
        /** How long the model stays in memory (about 600 MB) after the last use. */
        private const val KEEP_MS = 180_000L
        /** Release assets of this project, made by model-lab/laya/export_bridge.py. Pinned by size and hash. */
        const val SOURCE = "https://github.com/zaharchenko-evgeny/phone-bridge/releases/download/laya-android-v1/"
        private val env by lazy { OrtEnvironment.getEnvironment() }
        @Volatile private var loaded: LayaTokenizer? = null
        @Volatile private var verified = false
        /** Time to verify, read the tokenizer and open the last session, for debug traces. */
        @Volatile var loadMillis = 0L
        const val POLICY_SIZE = 348677898L
        /** Exports of the same weights on macOS and on Linux. Both keep all 20 golden decisions. */
        val POLICY_SHA = setOf("4d853e2c86d5c7102bc114d037fec96990d35c902322da7b26cfc393cce193a3",
            "94f847e0f6e5e2caa0cce798cccc6f801d2ce8fbef2b0a395ce184373717d2c1")
        const val TOKENIZER_SIZE = 9416500L
        const val TOKENIZER_SHA = "6d8650042fd05ae7b4dc171b74e04a1a45d16782c91bddee0f45f985c4f49037"
    }
}
