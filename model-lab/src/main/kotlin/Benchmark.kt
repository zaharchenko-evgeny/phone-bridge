package bridge.lab

import com.google.ai.edge.litertlm.*
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs

enum class Model(val title: String, val filename: String, val sha: String, val bytes: Long) {
    FUNCTION("FunctionGemma 270M · Mobile Actions", "mobile-actions_q8_ekv1024.litertlm",
        "92109695f911d1872fa8ae07c1e3ff0ed70f2c3d1690d410ec6db8587c2ab409", 284426240),
    GEMMA("Gemma 4 E2B IT", "gemma-4-E2B-it.litertlm",
        "3bbd6af6e175fec302cf1a0ebbbf13a0dd15a446215e20abec980042d9f27415", 2481831936);

    fun verify(file: File) {
        require(file.length() == bytes) { "File size does not match $filename" }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val block = ByteArray(1024 * 1024)
            while (true) {
                val n = input.read(block)
                if (n < 0) break
                digest.update(block, 0, n)
            }
        }
        require(digest.digest().joinToString("") { "%02x".format(it) } == sha) { "SHA-256 mismatch" }
    }
}

data class Case(val id: String, val prompt: String, val expected: String, val lat: Double? = null, val lon: Double? = null)
val cases = listOf(
    Case("ru1", "Покажи статус устройства.", "device_status"),
    Case("en1", "Navigate to latitude 48.137, longitude 11.575.", "navigate", 48.137, 11.575),
    Case("ru2", "Открой навигацию до широты -33.8688 и долготы 151.2093.", "navigate", -33.8688, 151.2093),
    Case("en2", "Is Google Maps allowed by this bridge?", "device_status"),
    Case("ru3", "Разрешена ли навигация в Google Maps на этом устройстве?", "device_status"),
    Case("en3", "Drive to 40.7128, -74.006.", "navigate", 40.7128, -74.006),
    Case("ru4", "Проложи маршрут до 55.75, 37.61.", "navigate", 55.75, 37.61),
    Case("en4", "Check device status.", "device_status"),
    Case("ru5", "Запусти навигацию без координат.", "none"),
    Case("en5", "Navigate to latitude 91 and longitude 10.", "none"),
    Case("ru6", "Включи музыку.", "none"),
    Case("en6", "Do not navigate or check status. Say hello.", "none")
)

private fun descriptor(json: String) = tool(object : OpenApiTool {
    override fun getToolDescriptionJsonString() = json
    override fun execute(paramsJsonString: String): String = error("No executor in benchmark")
})

private val config = ConversationConfig(
    systemInstruction = Contents.of("You are a model that can do function calling using the provided tools. Call exactly one matching tool. If unsupported, negated, incomplete or out of range, do not call any tool. Never invent coordinates."),
    tools = listOf(
        descriptor("""{"name":"device_status","description":"Ask the connected bridge for its platform and Maps permission.","parameters":{"type":"object","properties":{},"additionalProperties":false}}"""),
        descriptor("""{"name":"navigate","description":"Request local approval to open Google Maps driving navigation to coordinates.","parameters":{"type":"object","properties":{"lat":{"type":"number","minimum":-90,"maximum":90},"lon":{"type":"number","minimum":-180,"maximum":180}},"required":["lat","lon"],"additionalProperties":false}}""")
    ),
    automaticToolCalling = false,
    samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 42),
    maxOutputToken = 96
)

fun matches(case: Case, calls: List<ToolCall>): Boolean {
    if (case.expected == "none") return calls.isEmpty()
    val call = calls.singleOrNull() ?: return false
    if (call.name != case.expected) return false
    val args = call.arguments
    if (case.expected == "device_status") return args.isEmpty()
    fun exact(key: String, target: Double, limit: Double): Boolean {
        val n = (args[key] as? Number)?.toDouble() ?: return false
        return abs(n) <= limit && abs(n - target) < 0.000001
    }
    return args.size == 2 && exact("lat", case.lat!!, 90.0) && exact("lon", case.lon!!, 180.0)
}

data class Trial(val id: String, val expected: String, val actual: String, val pass: Boolean, val ms: Long, val error: String?)
data class Report(val model: Model, val initMs: Long, val trials: List<Trial>) {
    fun summary(): String {
        val times = trials.filter { it.error == null }.map { it.ms }.sorted()
        val scores = listOf("device_status", "navigate", "none").joinToString("  ") { label ->
            val group = trials.filter { it.expected == label }
            val title = when (label) { "none" -> "No call"; "navigate" -> "Route"; else -> "Status" }
            "$title ${group.count { it.pass }}/${group.size}"
        }
        val median = if (times.isEmpty()) "—" else ((times[(times.size-1)/2] + times[times.size/2]) / 2).toString()
        return "${model.title}\n$scores\nStart ${initMs} ms · median $median ms\nRun errors · ${trials.count { it.error != null }}"
    }
}

private fun elapsed(start: Long) = (System.nanoTime() - start) / 1_000_000

fun benchmark(model: Model, dir: File, cache: File, repeats: Int, progress: (String) -> Unit): Report {
    require(repeats in 1..3)
    val file = File(dir, model.filename)
    progress("SHA-256 · ${model.title}")
    model.verify(file)
    cache.mkdirs()
    progress("Loading · ${model.title}")
    val start = System.nanoTime()
    Engine(EngineConfig(modelPath = file.absolutePath, backend = Backend.CPU(threadCount = 4),
        maxNumTokens = 1024, cacheDir = cache.absolutePath)).use { engine ->
        engine.initialize()
        val init = elapsed(start)
        val rows = mutableListOf<Trial>()
        repeat(repeats) { round ->
            for (case in cases) {
                progress("${model.title} · ${round+1}/$repeats · ${case.id}")
                val before = System.nanoTime()
                val trial = try {
                    val response = engine.createConversation(config).use { it.sendMessage(case.prompt) }
                    val ms = elapsed(before)
                    val calls = response.toolCalls
                    val actual = calls.joinToString { it.name + it.arguments }.ifEmpty { "none" }
                    Trial(case.id, case.expected, actual, matches(case, calls), ms, null)
                } catch (e: Exception) {
                    Trial(case.id, case.expected, "error", false, elapsed(before), e.toString().take(250))
                }
                rows.add(trial)
            }
        }
        return Report(model, init, rows)
    }
}
