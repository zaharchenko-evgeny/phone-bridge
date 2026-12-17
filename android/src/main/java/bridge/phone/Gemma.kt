package bridge.phone

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.google.ai.edge.litertlm.*
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request

class Gemma(context: Context, private val catalog: ToolCatalog) : LocalModel {
    private val dir = context.filesDir
    private val file = File(dir, "gemma-4-E2B-it.litertlm")
    private val cache = context.cacheDir.absolutePath
    private val memory = context.getSystemService(ActivityManager::class.java)
    val supported = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" || it == "x86_64" } &&
        memory?.isLowRamDevice == false

    override suspend fun available() = file.length() == SIZE

    suspend fun install(progress: (Int) -> Unit) = lock.withLock {
        if (available()) return@withLock
        check(supported)
        val temp = File(dir, "gemma.download")
        temp.delete()
        if (dir.usableSpace < SIZE + 1_300_000_000L) throw IOException("space")
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val request = Request.Builder().url(URL).build()
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                val input = checkNotNull(response.body).byteStream()
                temp.outputStream().use { out ->
                    var count = 0L
                    var percent = -1
                    val block = ByteArray(256 * 1024)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(block)
                        if (n < 0) break
                        count += n
                        if (count > SIZE) throw IOException("size")
                        digest.update(block, 0, n)
                        out.write(block, 0, n)
                        val p = (count * 100 / SIZE).toInt()
                        if (p != percent) {
                            percent = p
                            progress(p)
                        }
                    }
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (temp.length() != SIZE || hash != SHA || !temp.renameTo(file)) throw IOException("integrity")
        } finally { temp.delete() }
    }

    private fun descriptor(json: String) = tool(object : OpenApiTool {
        override fun getToolDescriptionJsonString() = json
        override fun execute(paramsJsonString: String): String = error("No automatic execution")
    })

    private fun spec(t: ToolSpec) = org.json.JSONObject().put("name", t.name).put("description", t.description)
        .put("parameters", org.json.JSONObject().put("type", "object").apply {
            val props = org.json.JSONObject()
            t.integers.forEach { (k, d) -> props.put(k, org.json.JSONObject().put("type", "integer").put("description", d)) }
            put("properties", props)
            put("required", org.json.JSONArray(t.integers.keys.toList()))
        }).toString()

    private class Held(val engine: Engine) : kotlin.coroutines.AbstractCoroutineContextElement(Held) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<Held>
    }

    private fun checkResources() {
        val warm = File(cache).listFiles()?.any { it.name.endsWith(".xnnpack_cache") && it.length() > 700_000_000 } == true
        if (!warm && File(cache).usableSpace < 1_300_000_000L) throw IOException("space")
        val info = ActivityManager.MemoryInfo()
        memory?.getMemoryInfo(info)
        check(!info.lowMemory)
    }

    private fun engine() = Engine(EngineConfig(modelPath = file.absolutePath, backend = Backend.CPU(threadCount = 4),
        maxNumTokens = 2048, cacheDir = cache)).also { it.initialize() }

    // Reuse the engine held by session() in this coroutine, otherwise load one just for this call.
    private suspend fun <T> withEngine(block: suspend (Engine) -> T): T {
        currentCoroutineContext()[Held]?.let { return block(it.engine) }
        return lock.withLock {
            checkResources()
            withContext(Dispatchers.Default) { engine() }.use { e ->
                currentCoroutineContext().ensureActive()
                block(e)
            }
        }
    }

    override suspend fun <T> session(block: suspend () -> T): T {
        if (currentCoroutineContext()[Held] != null) return block()
        return lock.withLock {
            checkResources()
            withContext(Dispatchers.Default) { engine() }.use { e -> withContext(Held(e)) { block() } }
        }
    }

    private fun config(system: String, tools: List<String>, max: Int) = ConversationConfig(
        systemInstruction = Contents.of(system),
        tools = tools.map(::descriptor),
        automaticToolCalling = false,
        samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 42),
        maxOutputToken = max
    )

    override suspend fun propose(text: String, allowed: Set<Capability>): List<Proposal> = withEngine { engine -> withContext(Dispatchers.Default) {
        val tools = allowed.map { cap ->
            val spec = catalog.definition(cap)
            org.json.JSONObject().put("name", cap.tool)
                .put("description", spec.getString("description"))
                .put("parameters", spec.getJSONObject("inputSchema")).toString()
        }
        engine.createConversation(config(instructions(allowed), tools, 96)).use { conversation ->
            conversation.sendMessage(text).toolCalls.map { Proposal(it.name, it.arguments) }
        }
    } }

    override suspend fun call(system: String, text: String, tools: List<ToolSpec>): List<Proposal> = withEngine { engine -> withContext(Dispatchers.Default) {
        engine.createConversation(config(system, tools.map(::spec), 64)).use { conversation ->
            conversation.sendMessage(text).toolCalls.map { Proposal(it.name, it.arguments) }
        }
    } }

    override suspend fun write(system: String, text: String): String? = withEngine { engine -> withContext(Dispatchers.Default) {
        engine.createConversation(config(system, emptyList(), 160)).use { conversation ->
            conversation.sendMessage(text).contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
        }
    } }

    companion object {
        private val lock = Mutex()
        const val SIZE = 2481831936L
        const val SHA = "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415"
        const val URL = "https://huggingface.co/litert-community/gemma-4-E2B-it-litert-lm/resolve/ee5aff3ceb300961612fa38b314dd4ff8dfabea0/gemma-4-E2B-it.litertlm"
    }
}
