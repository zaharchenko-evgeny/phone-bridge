package bridge.phone

import com.google.ai.edge.litertlm.*
import java.io.File
import kotlinx.coroutines.runBlocking

// Synthetic, frozen observations. No device input, network, automatic taps or ground truth in prompts.
private data class Trial(val key: String, val goal: String, val app: String, val view: Observation,
                         val expected: String, val previous: List<String> = emptyList())

private val trials = buildList {
    val clock = Clock().render()
    add(Trial("clock-en","start the stopwatch","Clock",clock,"TAP Stopwatch"))
    add(Trial("clock-ru","запусти секундомер","Clock",clock,"TAP Stopwatch"))
    add(Trial("timer","show the Timer tab","Clock",clock,"TAP Timer"))
    add(Trial("start","start the stopwatch","Clock",Clock("Stopwatch").render(),"TAP Start", listOf("Stopwatch")))
    add(Trial("pause","pause the stopwatch","Clock",Clock("Stopwatch").apply { running=true }.render(),"TAP Pause"))
    add(Trial("files","search for «Journey»","Files",Files().render(),"TAP Search"))
    add(Trial("type","search for «Journey»","Files",Files().apply { searching=true }.render(),
        "TYPE Search files",listOf("Search")))
    add(Trial("settings","turn on Dark theme","Settings",Settings().apply { page=1 }.render(),"TAP Display"))
    add(Trial("theme","turn on Dark theme","Settings",Settings().apply { inDisplay=true }.render(),
        "TAP Dark theme",listOf("Display")))
    val maps = Observation(listOf(tap("Search here"),tap("Restaurants"),tap("Parking"),tap("Directions"),back),listOf("Explore"))
    val goal = "Find «Marienplatz» in Munich and open its place details without starting navigation"
    add(Trial("maps-en",goal,"Maps",maps,"TAP Search here"))
    add(Trial("maps-ru","Найди «Marienplatz» в Мюнхене и открой карточку без навигации","Maps",maps,"TAP Search here"))
    val suggestions = Observation(listOf(tap("Marienplatz station"),tap("Marienplatz, Munich"),tap("Directions"),back), emptyList())
    add(Trial("place",goal,"Maps",suggestions,"TAP Marienplatz, Munich",listOf("Search here")))
    val media = Observation(listOf(tap("Previous"),tap("Play"),tap("Next"),tap("Library"),back),listOf("Audiobook"))
    add(Trial("book-ru","продолжи воспроизведение аудиокниги","Books",media,"TAP Play"))
    add(Trial("book-en","resume the audiobook","Books",media,"TAP Play"))
}

fun main(args: Array<String>) = runBlocking {
    val modelFile = File(args[0]).absoluteFile
    // Input TSV uses only fixed fixture strings. The expected action never enters the model input.
    File(args[1]).printWriter().use { out ->
        for (t in trials) {
            val candidates = t.view.controls.filter { it.op != Operation.BACK }.map {
                val kind = if (it.op == Operation.TYPE) "(EditText) edit" else "(Button)"
                "${it.label} $kind" + if (it.selected) " selected" else ""
            }
            out.println((listOf(t.key,t.goal,t.app,t.previous.joinToString("|"),t.expected) + candidates).joinToString("\t"))
        }
    }
    val cache = File(modelFile.parent,"cache-LOOP").apply { mkdirs() }
    Engine(EngineConfig(modelPath=modelFile.path,backend=Backend.CPU(threadCount=4),
        maxNumTokens=2048,cacheDir=cache.path)).use { engine ->
        engine.initialize()
        val model = JvmGemma(engine)
        for (t in trials) {
            val steps = t.previous.map { Step(tap(it),"screen changed") }
            val start = System.nanoTime()
            val calls = model.call(LoopPrompts.ACT,LoopPrompts.act(t.goal, emptyList(),steps,t.view,null),LoopPrompts.actTools)
            val index = ScreenPolicy.choose(t.view.controls,calls)
            val c = index?.let { t.view.controls.getOrNull(it-1) }
            val choice = if (c == null) "ABSTAIN" else "${c.op} ${c.label}"
            val ms = (System.nanoTime()-start)/1_000_000
            println("GEMMA\t${t.key}\t$choice\t${choice == t.expected}\t$ms")
        }
    }
}
