package bridge.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LayaDriverTest {
    private fun driver(op: Map<String, Double>, targets: List<Double>): LayaDriver {
        val logits = { p: Map<String, Double> -> LayaInput.OPERATIONS.keys.map { Math.log(p[it] ?: 1e-6).toFloat() * LayaInput.CHOICE_TEMPERATURE.toFloat() } }
        return LayaDriver(object : LayaRuntime {
            override suspend fun available() = true
            override val tokenizer: LayaTokenizer get() = error("unused")
            override suspend fun logits(rows: List<LayaRow>) = listOf(logits(op).toFloatArray(),
                targets.map { Math.log(it).toFloat() * LayaInput.CHOICE_TEMPERATURE.toFloat() }.toFloatArray())
        }, "Clock", rows = { _, _, _ -> listOf(LayaRow(IntArray(0), IntArray(0), 0), LayaRow(IntArray(0), IntArray(0), 0)) })
    }

    private fun tap(label: String, selected: Boolean = false, kind: String = "") = Control(Operation.TAP, label, selected, kind = kind)

    @Test fun candidatesFollowTheReferenceLabels() {
        val controls = listOf(tap("Timer", true, "TextView"), tap("Dark theme", true, "Switch"),
            Control(Operation.TYPE, "Search", text = "a", kind = "EditText"), Control(Operation.TYPE, "Search", text = "b", kind = "EditText"),
            Control(Operation.FORWARD, "", kind = "RecyclerView"), Control(Operation.BACKWARD, "", kind = "RecyclerView"),
            Control(Operation.BACK, "Back"))
        val c = LayaInput.candidates(controls)
        assertEquals(listOf("Timer (TextView) selected", "Dark theme (Switch) on", "Search (EditText) edit", "- (RecyclerView) scroll"), c.map { it.label })
        assertEquals(listOf(listOf(0), listOf(1), listOf(2, 3), listOf(4, 5)), c.map { it.entries })
    }

    @Test fun stateIsPythonJson() {
        assertEquals("""{"goal": "найди \"X\"\n", "history": ["OPEN_APP Maps"], "ui": ["[0] a\\b (Button)"]}""",
            LayaInput.state("найди \"X\"\n", listOf("OPEN_APP Maps"), listOf("a\\b (Button)")))
    }

    @Test fun onlyUsableOperationsAndUnselectedTargetsCompete() = runBlocking {
        val o = Observation(listOf(tap("Alarm", true), tap("Timer"), Control(Operation.BACK, "Back")), emptyList())
        // HOME is ranked first but cannot run inside a task; the selected Alarm tab is not a step.
        val d = driver(mapOf("HOME" to 0.6, "CLICK" to 0.3, "BACK" to 0.1), listOf(0.9, 0.1))
        assertEquals(Decision.Choose(2), d.next("show the Timer tab", emptyList(), emptyList(), o, null, false))
    }

    @Test fun doneNeedsHighProbabilityUnlessRejected() = runBlocking {
        val o = Observation(listOf(tap("Start")), emptyList())
        val high = driver(mapOf("DONE" to 0.6, "CLICK" to 0.4), listOf(1.0))
        assertEquals(Decision.Reached, high.next("x", emptyList(), emptyList(), o, null, false))
        assertEquals(Decision.Choose(1), high.next("x", emptyList(), emptyList(), o, null, true))
        val low = driver(mapOf("DONE" to 0.3, "CLICK" to 0.7), listOf(1.0))
        assertEquals(Decision.Choose(1), low.next("x", emptyList(), emptyList(), o, null, false))
    }

    @Test fun anActionWithoutEffectIsNotRepeated() = runBlocking {
        val o = Observation(listOf(tap("Cities"), tap("Clock")), emptyList())
        val steps = listOf(Step(tap("Cities"), AgentLoop.NO_CHANGE))
        val d = driver(mapOf("CLICK" to 1.0), listOf(0.8, 0.2))
        assertEquals(Decision.Choose(2), d.next("x", emptyList(), steps, o, null, false))
    }

    @Test fun completionUsesNamedSelectionAndSearchResults() = runBlocking {
        val start = Observation(listOf(tap("Alarm", true), tap("Timer")), emptyList())
        val now = Observation(listOf(tap("Alarm"), tap("Timer", true)), emptyList())
        val d = driver(mapOf("CLICK" to 0.9, "DONE" to 0.1), listOf(0.5, 0.5))
        assertTrue(d.verify("show the Timer tab", now, start, emptyList()) {})
        assertFalse(d.verify("show the Alarm tab", now, start, emptyList()) {})
        val typed = listOf(Step(Control(Operation.TYPE, "Search", text = "Journey"), "now shows Journey.pdf"))
        val results = Observation(listOf(tap("Journey.pdf")), listOf("1 result"))
        assertTrue(d.verify("search for «Journey»", results, start, typed) {})
        // A place lookup still needs its details page.
        assertFalse(d.verify("search for «Journey» and open place details", results, start, typed) {})
    }
}
