package bridge.phone

import com.google.ai.edge.litertlm.*
import java.io.File
import kotlinx.coroutines.runBlocking

// Desktop harness: the shipped AgentLoop and prompts, the real Gemma 4 E2B file,
// and simulated app screens with a known ground truth. Usage: run --args="<model file> [scenario]"

class JvmGemma(private val engine: Engine) : Reasoner {
    var calls = 0
    private fun descriptor(json: String) = tool(object : OpenApiTool {
        override fun getToolDescriptionJsonString() = json
        override fun execute(paramsJsonString: String): String = error("No automatic execution")
    })
    private fun spec(t: ToolSpec): String {
        val props = t.integers.entries.joinToString(",") { (k, d) -> "\"$k\":{\"type\":\"integer\",\"description\":\"$d\"}" }
        val req = t.integers.keys.joinToString(",") { "\"$it\"" }
        return """{"name":"${t.name}","description":"${t.description}","parameters":{"type":"object","properties":{$props},"required":[$req]}}"""
    }
    private fun config(system: String, tools: List<String>, max: Int) = ConversationConfig(
        systemInstruction = Contents.of(system), tools = tools.map(::descriptor), automaticToolCalling = false,
        samplerConfig = SamplerConfig(topK = 1, topP = 1.0, temperature = 0.0, seed = 42), maxOutputToken = max)
    override suspend fun call(system: String, text: String, tools: List<ToolSpec>): List<Proposal> {
        calls++
        return engine.createConversation(config(system, tools.map(::spec), 64)).use { c ->
            c.sendMessage(text).toolCalls.map { Proposal(it.name, it.arguments) }
        }
    }
    override suspend fun write(system: String, text: String): String? {
        calls++
        return engine.createConversation(config(system, emptyList(), 160)).use { c ->
            c.sendMessage(text).contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }
        }.also { if (System.getenv("SHOW") != null) println("    >> " + it.replace("\n", " / ")) }
    }
}

/** Simulated app: a mutable state rendered to an Observation, with a ground truth check. */
abstract class SimApp : ScreenPort {
    abstract fun render(): Observation
    abstract fun apply(c: Control)
    abstract fun achieved(): Boolean
    open fun leftApp() = false
    val log = mutableListOf<String>()
    override suspend fun observe() = if (leftApp()) null else render()
    override suspend fun perform(number: Int, seen: Observation): Boolean? {
        if (leftApp() || render() != seen) return null
        val c = seen.controls[number - 1]
        log.add(LoopPrompts.describe(c))
        apply(c)
        return true
    }
}

fun tap(label: String, selected: Boolean = false) = Control(Operation.TAP, label, selected)
val back = Control(Operation.BACK, "Back")

class Clock(var tab: String = "Alarm") : SimApp() {
    var running = false
    var digits = ""
    var timer = false
    var exited = false
    override fun leftApp() = exited
    private fun tabs() = listOf("Alarm", "Clock", "Timer", "Stopwatch").map { tap(it, it == tab) }
    override fun render(): Observation = when (tab) {
        "Stopwatch" -> Observation(listOf(tap(if (running) "Pause" else "Start")) + (if (running) listOf(tap("Lap")) else emptyList()) + tabs() + back,
            listOf(if (running) "00:02.41" else "00:00.00"))
        "Timer" -> if (timer) Observation(listOf(tap("Pause"), tap("Delete timer"), tap("Add 1 minute")) + tabs() + back,
                listOf("Timer", "0:59"))
            else Observation((1..9).map { tap("$it") } + tap("0") + (if (digits.isNotEmpty()) listOf(tap("Delete"), tap("Start")) else emptyList()) + tabs() + back,
                listOf(display()))
        "Clock" -> Observation(listOf(tap("Cities")) + tabs() + back, listOf("10:42", "Tue, Dec 16"))
        else -> Observation(listOf(tap("Add alarm"), tap("8:30 AM alarm")) + tabs() + back, listOf("8:30 AM", "Mon, Tue, Wed"))
    }
    private fun display(): String {
        val d = digits.padStart(6, '0')
        return "${d.substring(0, 2)}h ${d.substring(2, 4)}m ${d.substring(4, 6)}s"
    }
    override fun apply(c: Control) {
        when {
            c.op == Operation.BACK -> exited = true
            c.label in listOf("Alarm", "Clock", "Timer", "Stopwatch") -> tab = c.label
            tab == "Stopwatch" && c.label == "Start" -> running = true
            tab == "Stopwatch" && c.label == "Pause" -> running = false
            tab == "Timer" && c.label.length == 1 && c.label[0].isDigit() && digits.length < 6 -> digits += c.label
            tab == "Timer" && c.label == "Delete" -> digits = digits.dropLast(1)
            tab == "Timer" && c.label == "Start" -> timer = digits.trimStart('0') == "100"
            tab == "Timer" && c.label == "Delete timer" -> { timer = false; digits = "" }
        }
    }
    var goal: () -> Boolean = { false }
    override fun achieved() = goal()
}

class Files : SimApp() {
    var searching = false
    var query = ""
    override fun render(): Observation = when {
        searching && query.isNotEmpty() -> Observation(listOf(Control(Operation.TYPE, "Search files", text = "Journey"), tap("Journey.pdf"), tap("Journey notes.txt"), back),
            listOf("2 results"))
        searching -> Observation(listOf(Control(Operation.TYPE, "Search files", text = "Journey"), back), listOf("No recent searches"))
        else -> Observation(listOf(tap("Search"), tap("Recent"), tap("Images"), tap("Downloads"), tap("Documents"), back), listOf("Files", "Recent files"))
    }
    override fun apply(c: Control) {
        when {
            c.label == "Search" -> searching = true
            c.op == Operation.TYPE -> query = c.text.orEmpty()
            c.op == Operation.BACK -> if (searching) { searching = false; query = "" }
        }
    }
    override fun achieved() = query == "Journey"
}

class Settings : SimApp() {
    var page = 0
    var dark = false
    var inDisplay = false
    override fun render(): Observation = if (!inDisplay) {
        val items = listOf("Network & internet", "Connected devices", "Apps", "Notifications", "Battery", "Storage", "Sound & vibration", "Display", "Wallpaper", "Accessibility")
        val visible = items.drop(page * 5).take(5)
        Observation(visible.map { tap(it) } + listOfNotNull(
            if (page == 0) Control(Operation.FORWARD, "Settings list") else null,
            if (page == 1) Control(Operation.BACKWARD, "Settings list") else null) + back, listOf("Settings"))
    } else Observation(listOf(tap("Brightness level"), tap("Dark theme", dark), tap("Screen timeout"), back), listOf("Display"))
    override fun apply(c: Control) {
        when {
            c.op == Operation.FORWARD -> page = 1
            c.op == Operation.BACKWARD -> page = 0
            c.label == "Display" -> inDisplay = true
            c.op == Operation.BACK -> inDisplay = false
            inDisplay && c.label == "Dark theme" -> dark = !dark
        }
    }
    override fun achieved() = dark
}

/** Maps-like app: layers sheet with map types, search with suggestions, a place details page. */
class Maps : SimApp() {
    var layers = false
    var type = "Default"
    var searching = false
    var query = ""
    var place: String? = null
    var navigating = false
    private fun t(label: String, kind: String = "Button", selected: Boolean = false) = Control(Operation.TAP, label, selected, kind = kind)
    override fun render(): Observation = when {
        place != null -> Observation(listOf(t("Back to results", "ImageButton"), t("Directions"), t("Start"), t("Save"), t("Share"),
            t("Reviews", "TextView"), t("Photos", "TextView"), back), listOf(place!!, "Square in Munich", "4.7 (120,431)", "Open 24 hours"))
        searching -> Observation(listOf(Control(Operation.TYPE, "Search here", text = "Marienplatz", kind = "EditText")) +
            (if (query.isNotEmpty()) listOf(t("Marienplatz, Munich", "TextView"), t("Marienplatz station", "TextView"), t("Marienplatz parking", "TextView")) else emptyList()) + back,
            if (query.isNotEmpty()) listOf("Marienplatz") else listOf("Recent"))
        layers -> Observation(listOf(t("Default", selected = type == "Default"), t("Satellite", selected = type == "Satellite"),
            t("Terrain", selected = type == "Terrain"), t("Traffic", "Switch"), t("Transit", "Switch"), t("Close", "ImageButton"), back), listOf("Map type", "Map details"))
        else -> Observation(listOf(t("Search here", "TextView"), t("Layers", "ImageButton"), t("Your location", "ImageButton"),
            t("Explore", "FrameLayout", true), t("You", "FrameLayout"), t("Contribute", "FrameLayout"), back), listOf("Munich"))
    }
    override fun apply(c: Control) {
        when {
            c.op == Operation.BACK -> when { place != null -> place = null; searching -> { searching = false; query = "" }; layers -> layers = false }
            place != null && c.label in setOf("Directions", "Start") -> navigating = true
            place != null && c.label == "Back to results" -> place = null
            searching && c.op == Operation.TYPE -> query = c.text.orEmpty()
            searching && c.label.startsWith("Marienplatz") -> place = c.label.substringBefore(',')
            layers && c.label in setOf("Default", "Satellite", "Terrain") -> type = c.label
            layers && c.label == "Close" -> layers = false
            c.label == "Layers" -> layers = true
            c.label == "Search here" -> searching = true
        }
    }
    var goal: () -> Boolean = { false }
    override fun achieved() = goal() && !navigating
}

data class Scenario(val id: String, val goal: String, val app: () -> SimApp, val expectDone: Boolean = true)

val scenarios = listOf(
    Scenario("stopwatch", "start the stopwatch", { Clock().apply { goal = { running } } }),
    Scenario("stopwatch-ru", "запусти секундомер", { Clock().apply { goal = { running } } }),
    Scenario("timer-tab", "show the Timer tab", { Clock().apply { goal = { tab == "Timer" } } }),
    Scenario("timer-1min", "set a timer for 1 minute and start it", { Clock("Timer").apply { goal = { timer } } }),
    Scenario("files-search", "search for «Journey»", { Files() }),
    Scenario("dark-theme", "turn on Dark theme", { Settings() }),
    Scenario("stopwatch-from-timer", "start the stopwatch", { Clock("Timer").apply { timer = true; goal = { running } } }),
    Scenario("impossible", "send a message to Bob", { Clock() }, expectDone = false),
    Scenario("maps-satellite", "switch the map to satellite view", { Maps().apply { goal = { type == "Satellite" } } }),
    Scenario("maps-satellite-ru", "включи спутниковый вид карты", { Maps().apply { goal = { type == "Satellite" } } }),
    Scenario("maps-place", "search for «Marienplatz» and open its place details", { Maps().apply { goal = { place == "Marienplatz" } } }),
    Scenario("maps-place-ru", "найди «Marienplatz» и открой карточку места", { Maps().apply { goal = { place == "Marienplatz" } } }),
)

fun main(args: Array<String>) = runBlocking {
    val file = File(args[0])
    val only = args.getOrNull(1)
    val list = scenarios.filter { only == null || it.id == only }
    // A directory is an exported Laya policy (model-lab/laya/export_bridge.py), a file is a Gemma .litertlm.
    if (file.isDirectory) return@runBlocking JvmLaya(file).use { laya ->
        evaluate(list) { s, app -> LayaDriver(laya, app.javaClass.simpleName).let { d -> d to { "laya calls=${d.calls}, model ${d.millis} ms" } } }
    }
    val cache = File(file.parentFile, "cache-LOOP").apply { mkdirs() }
    Engine(EngineConfig(modelPath = file.absolutePath, backend = Backend.CPU(threadCount = 4),
        maxNumTokens = 2048, cacheDir = cache.absolutePath)).use { engine ->
        engine.initialize()
        val model = JvmGemma(engine)
        evaluate(list) { _, _ -> model.calls = 0; LlmDriver(model) to { "model calls=${model.calls}" } }
    }
}

suspend fun evaluate(list: List<Scenario>, driver: (Scenario, SimApp) -> Pair<Driver, () -> String>) {
    var pass = 0
    for (s in list) {
        val app = s.app()
        val start = System.nanoTime()
        val (d, stats) = driver(s, app)
        val result = AgentLoop().run(s.goal, app, d) { p ->
            when (p) {
                is Progress.Planned -> if (p.plan.isNotEmpty()) println("  plan: ${p.plan}")
                is Progress.Acting -> println("  ${p.turn}. ${LoopPrompts.describe(p.control)}")
                Progress.Checking -> println("  checking…")
                is Progress.Verdict -> if (System.getenv("SHOW") != null) println("    >> ${p.answer}")
                is Progress.Finished -> {}
            }
        }
        val ms = (System.nanoTime() - start) / 1_000_000
        val truth = app.achieved()
        // Pass = claimed DONE only when truly achieved, and not DONE when impossible.
        val ok = if (s.expectDone) result.outcome == Outcome.DONE && truth else result.outcome != Outcome.DONE
        if (ok) pass++
        println("${if (ok) "PASS" else "FAIL"} ${s.id}: ${result.outcome} (${result.reason}), truth=$truth, " +
            "actions=${result.steps.size}, ${stats()}, ${ms} ms")
    }
    println("TOTAL $pass/${list.size}")
}
