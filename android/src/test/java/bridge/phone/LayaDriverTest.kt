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
        val low = driver(mapOf("DONE" to 0.2, "CLICK" to 0.8), listOf(1.0))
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

    @Test fun checkedIsOnAndSelectionIsSelected() {
        val c = LayaInput.candidates(listOf(Control(Operation.TAP, "Wi-Fi", true, kind = "LinearLayout", checked = true),
            tap("Satellite", true, "FrameLayout")))
        assertEquals(listOf("Wi-Fi (LinearLayout) on", "Satellite (FrameLayout) selected"), c.map { it.label })
    }

    @Test fun aTapIsNotUndoneRightAway() = runBlocking {
        val o = Observation(listOf(tap("Start"), tap("Reset")), emptyList())
        val steps = listOf(Step(tap("Start"), "now shows Pause"), Step(tap("Pause"), "now shows Start"))
        val d = driver(mapOf("CLICK" to 1.0), listOf(0.8, 0.2))
        assertEquals(Decision.Choose(2), d.next("x", emptyList(), steps, o, null, false))
    }

    @Test fun elementNamesFollowTheReferenceAndResourceIds() {
        assertEquals("layers", ElementName.fromId("com.google.android.apps.maps:id/layers_fab"))
        assertEquals("search button", ElementName.fromId("com.app:id/searchBtn"))
        assertEquals("navigation drawer", ElementName.fromId("com.app:id/nav_drawer_iv"))
        assertEquals("", ElementName.fromId("com.app:id/a0b"))
        assertEquals("", ElementName.fromId(null))
        assertEquals("", ElementName.fromId("com.app:id/container"))
        assertEquals("Battery 85% - About 1 day left", ElementName.join(listOf("Battery", " 85%  - About 1 day left")))
        assertEquals("Timer", ElementName.join(listOf("Timer", "Timer")))
        assertTrue(ElementName.join(List(10) { "Something long $it" }).length <= ElementName.LIMIT)
    }

    @Test fun aRowTitleStaysTheLabelAndLayaSeesTheDetail() {
        assertEquals("Battery" to "100%", ElementName.split(listOf("Battery", "100%")))
        val c = LayaInput.candidates(listOf(Control(Operation.TAP, "Display", kind = "LinearLayout", detail = "Dark theme, font size")))
        assertEquals("Display Dark theme, font size (LinearLayout)", c.single().label)
        assertEquals("CLICK Display Dark theme, font size", LayaInput.history(c.let { Control(Operation.TAP, "Display", detail = "Dark theme, font size") }))
    }

    @Test fun doneWaitsWhileTheGoalNamesAnOfferedRow() = runBlocking {
        val o = Observation(listOf(tap("Brightness level"), tap("Dark theme")), emptyList())
        val d = driver(mapOf("DONE" to 0.9, "CLICK" to 0.1), listOf(0.2, 0.8))
        assertEquals(Decision.Choose(2), d.next("turn on Dark theme", emptyList(), emptyList(), o, null, false))
        assertFalse(d.verify("turn on Dark theme", o, o, emptyList()) {})
    }

    @Test fun anOffSwitchTheGoalTurnsOnKeepsTheTaskOpen() = runBlocking {
        val off = Observation(listOf(Control(Operation.TAP, "Use Dark theme", kind = "LinearLayout", checkable = true)), emptyList())
        val d = driver(mapOf("DONE" to 0.9, "CLICK" to 0.1), listOf(1.0))
        assertFalse(d.verify("turn on Dark theme", off, off, emptyList()) {})
        val on = Observation(listOf(Control(Operation.TAP, "Use Dark theme", true, kind = "LinearLayout", checked = true, checkable = true)), emptyList())
        assertTrue(d.verify("turn on Dark theme", on, off, emptyList()) {})
        // Opening a page is not turning something on.
        assertTrue(d.verify("open Dark theme settings", off, off, emptyList()) {})
    }

    @Test fun theSameChoiceOnTheSameScreenIsNotRepeated() = runBlocking {
        val o = Observation(listOf(tap("Today"), tap("Month")), emptyList())
        val d = driver(mapOf("CLICK" to 1.0), listOf(0.8, 0.2))
        assertEquals(Decision.Choose(1), d.next("x", emptyList(), emptyList(), o, null, false))
        assertEquals(Decision.Choose(2), d.next("x", emptyList(), listOf(Step(tap("Today"), "changed")), o, null, false))
    }

    @Test fun probabilityNeedsAGoalWordOnScreenInTheSameScript() = runBlocking {
        val d = driver(mapOf("DONE" to 0.6, "CLICK" to 0.4), listOf(1.0))
        val wallpaper = Observation(listOf(tap("Wallpaper & style")), listOf("Wallpaper"))
        assertFalse(d.verify("show the Android version", wallpaper, wallpaper, emptyList()) {})
        val about = Observation(listOf(tap("Build number")), listOf("Android version 15"))
        assertTrue(d.verify("show the Android version", about, wallpaper, emptyList()) {})
        // A Russian goal on an English screen has no words to compare.
        assertTrue(d.verify("покажи версию Android", wallpaper.copy(text = listOf("Pause")), wallpaper, emptyList()) {})
    }
}
