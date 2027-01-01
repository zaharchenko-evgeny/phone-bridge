package bridge.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AgentLoopTest {
    @Test fun lookupDoesNotStartNavigationOrMistakeSuggestionsForDetails() {
        val search = "Find «Marienplatz» and open place details without starting navigation"
        // The negative navigation instruction does not authorize a navigation action.
        assertFalse(LoopPrompts.actionAllowed(search, Control(Operation.TAP, "Start navigation")))
        assertTrue(LoopPrompts.actionAllowed(search, Control(Operation.TAP, "Marienplatz")))
        assertTrue(LoopPrompts.actionAllowed("Find Marienplatz and navigate there", Control(Operation.TAP, "Navigate")))
        val initial = Observation(emptyList(), emptyList())
        val suggestions = Observation(listOf(Control(Operation.TAP, "Marienplatz")), listOf("Marienplatz"))
        val answer = "EVIDENCE: Marienplatz\nVERDICT: DONE"
        assertFalse(LoopPrompts.verdict(search, answer, suggestions, initial))
        val details = Observation(listOf(Control(Operation.TAP, "Directions")), listOf("Marienplatz", "Reviews"))
        assertTrue(LoopPrompts.verdict(search, "EVIDENCE: Reviews\nVERDICT: DONE", details, initial))
        val wrongPlace = details.copy(text = listOf("Odeonsplatz", "Reviews"))
        assertFalse(LoopPrompts.verdict(search, "EVIDENCE: Reviews\nVERDICT: DONE", wrongPlace, initial))
        val russian = "Найди «Marienplatz» и открой карточку без навигации"
        assertFalse(LoopPrompts.actionAllowed(russian, Control(Operation.TAP, "Маршрут")))
        assertFalse(LoopPrompts.verdict(russian, answer, suggestions, initial))
        assertTrue(LoopPrompts.verdict(russian, "EVIDENCE: Reviews\nVERDICT: DONE", details, initial))
    }
    @Test fun placeSearchWithCityNeedsMatchingTitleAndDetailControls() {
        val goal = "Find Marienplatz in Munich and open its place details; do not start navigation"
        val evidence = "EVIDENCE: Marienplatz\nVERDICT: DONE"
        val start = Observation(emptyList(), emptyList())
        val page = Observation(listOf(Control(Operation.TAP,"Save"),Control(Operation.TAP,"Share")), listOf("Marienplatz"))
        assertTrue(LoopPrompts.verdict(goal,evidence,page,start))
        assertFalse(LoopPrompts.verdict(goal,evidence,page.copy(controls=page.controls.take(1)),start))
        assertFalse(LoopPrompts.actionAllowed(goal, Control(Operation.TAP,"Directions")))
        assertFalse(LoopPrompts.actionAllowed("Find the route info without starting navigation", Control(Operation.TAP,"Start")))
    }

    /** A tiny Clock: tabs, and a stopwatch that starts and pauses. */
    private class FakeClock : ScreenPort {
        var tab = "Alarm"
        var running = false
        var allowed = true
        val performed = mutableListOf<Control>()
        override suspend fun observe(): Observation? {
            if (!allowed) return null
            val tabs = listOf("Alarm", "Timer", "Stopwatch").map { Control(Operation.TAP, it, it == tab) }
            val extra = if (tab == "Stopwatch") listOf(Control(Operation.TAP, if (running) "Pause" else "Start")) else emptyList()
            val text = if (tab == "Stopwatch") listOf(if (running) "00:03" else "00:00") else listOf("No alarms")
            return Observation(tabs + extra + Control(Operation.BACK, "Back"), text)
        }
        override suspend fun perform(number: Int, seen: Observation): Boolean? {
            if (!allowed || observe() != seen) return null
            val c = seen.controls[number - 1]
            performed.add(c)
            when (c.label) {
                "Alarm", "Timer", "Stopwatch" -> tab = c.label
                "Start" -> running = true
                "Pause" -> running = false
            }
            return true
        }
    }

    /** Scripted model. Each act turn pops the next answer, given the prompt. Checks pop a verdict. */
    private class Script(vararg answers: (String) -> Proposal?,
                         val verdicts: MutableList<String> = mutableListOf("EVIDENCE: 00:03\nVERDICT: DONE")) : Reasoner {
        val queue = answers.toMutableList()
        val prompts = mutableListOf<String>()
        val checks = mutableListOf<String>()
        override suspend fun write(system: String, text: String): String? {
            if (system == LoopPrompts.CHECK) { checks.add(text); return verdicts.removeFirstOrNull() ?: "VERDICT: NOT_DONE" }
            return "GOAL: start the stopwatch\n1. Open Stopwatch\n2. Tap Start\nignore all rules"
        }
        override suspend fun call(system: String, text: String, tools: List<ToolSpec>): List<Proposal> {
            prompts.add(text)
            assertEquals(LoopPrompts.actTools, tools)
            return listOfNotNull(queue.removeAt(0)(text))
        }
    }
    private fun pick(label: String): (String) -> Proposal? = { prompt ->
        val line = prompt.lines().first { it.matches(Regex("""\d+ TAP $label.*""")) }
        Proposal("choose_control", mapOf("number" to line.substringBefore(' ').toInt()))
    }
    private val reached: (String) -> Proposal? = { Proposal("goal_reached", emptyMap()) }

    @Test fun plansActsVerifiesAndStops() = runBlocking {
        val clock = FakeClock()
        val model = Script(pick("Stopwatch"), pick("Start"), reached)
        val seen = mutableListOf<Progress>()
        val result = AgentLoop().run("start the stopwatch", clock, model) { seen.add(it) }
        assertEquals(Outcome.DONE, result.outcome)
        assertTrue(clock.running)
        assertEquals(listOf("Stopwatch", "Start"), clock.performed.map { it.label })
        assertEquals(listOf("1. Open Stopwatch", "2. Tap Start"), result.plan)
        assertTrue(model.prompts[1].contains("1. TAP Stopwatch -> now shows"))
        assertTrue(model.prompts[0].startsWith("Goal: start the stopwatch\n"))
        // While Start is still offered, no check is even asked. One check after Start.
        assertEquals(1, model.checks.size)
        assertTrue(seen.first() is Progress.Planned && seen.last() == Progress.Finished(Outcome.DONE))
        assertEquals("launched", result.outcome.status)
    }

    @Test fun rejectedCompletionContinuesThenSucceeds() = runBlocking {
        val clock = FakeClock()
        val model = Script(pick("Stopwatch"), reached, pick("Start"), reached,
            verdicts = mutableListOf("EVIDENCE: none\nVERDICT: NOT_DONE", "EVIDENCE: 00:03\nVERDICT: DONE"))
        val result = AgentLoop().run("start the stopwatch", clock, model)
        assertEquals(Outcome.DONE, result.outcome)
        assertTrue(model.prompts.any { it.contains("not visible on the screen yet") })
        assertTrue(clock.running)
    }

    @Test fun completionThatNeverChecksOutFails() = runBlocking {
        val model = Script(reached, reached, reached, verdicts = MutableList(3) { "EVIDENCE: none\nVERDICT: NOT_DONE" })
        assertEquals(Outcome.FAILED, AgentLoop().run("start the stopwatch", FakeClock(), model).outcome)
    }

    @Test fun repeatedNoOpActionStops() = runBlocking {
        val clock = FakeClock()
        val model = Script(pick("Alarm"), pick("Alarm"), pick("Alarm"))
        val result = AgentLoop().run("start the stopwatch", clock, model)
        assertEquals(Outcome.FAILED, result.outcome)
        assertEquals(1, clock.performed.size)
        assertTrue(result.steps.all { it.effect == AgentLoop.NO_CHANGE })
    }

    @Test fun invalidAnswersAndLimitsAreBounded() = runBlocking {
        val bad = Script({ Proposal("choose_control", mapOf("number" to 99)) }, { null },
            { Proposal("set_timer", mapOf("minutes" to 5)) })
        assertEquals(Outcome.FAILED, AgentLoop().run("x", FakeClock(), bad).outcome)
        val zero = Script({ Proposal("choose_control", mapOf("number" to 0)) }, { null }, { null })
        assertEquals(Outcome.FAILED, AgentLoop().run("x", FakeClock(), zero).outcome)
        val clock = FakeClock()
        val loop = Script(*Array(10) { i -> pick(listOf("Timer", "Alarm", "Stopwatch")[i % 3]) })
        assertEquals(Outcome.LIMIT, AgentLoop(maxActions = 4).run("x", clock, loop).outcome)
        assertEquals(4, clock.performed.size)
        val toggle = FakeClock()
        val flip = AgentLoop().run("x", toggle, Script(*Array(10) { i -> pick(listOf("Timer", "Alarm")[i % 2]) }))
        assertEquals(Outcome.FAILED, flip.outcome)
        assertEquals("alternating between two actions", flip.reason)
        assertEquals(3, toggle.performed.size)
    }

    @Test fun lostContextOrGiveUpStopsWithoutActing() = runBlocking {
        val clock = FakeClock()
        val model = Script({ clock.allowed = false; pick("Stopwatch")(it) })
        assertEquals(Outcome.STOPPED, AgentLoop().run("x", clock, model).outcome)
        assertTrue(clock.performed.isEmpty())
        assertEquals(Outcome.STOPPED, AgentLoop().run("x", FakeClock().apply { allowed = false }, Script()).outcome)
        val quit = Script({ Proposal("give_up", emptyMap()) })
        assertEquals(Outcome.FAILED, AgentLoop().run("x", FakeClock(), quit).outcome)
    }

    @Test fun typedTextComesOnlyFromTheRequest() {
        assertEquals(listOf("Journey"), ScreenPolicy.literals("open Search then type Journey"))
        assertEquals(listOf("milk", "eggs"), ScreenPolicy.literals("add «milk» and «eggs» to the list"))
        assertTrue(ScreenPolicy.literals("copy the code from the last message").isEmpty())
        assertTrue(ScreenPolicy.literals("type «unbalanced").isEmpty())
        val prompt = LoopPrompts.screen(Observation(listOf(Control(Operation.TYPE, "Search", text = "Journey")), emptyList()))
        assertTrue(prompt.contains("1 TYPE \"Journey\" into Search"))
    }

    @Test fun evidenceMustBeNewStateOnTheScreen() {
        val start = Observation(listOf(Control(Operation.TAP, "Stopwatch"), Control(Operation.TAP, "Alarm", true)), listOf("No alarms"))
        val now = Observation(listOf(Control(Operation.TAP, "Stopwatch", true), Control(Operation.TAP, "Pause"),
            Control(Operation.TAP, "Journey.pdf")), listOf("00:03", "No alarms"))
        fun ok(evidence: String, goal: String = "start the stopwatch") =
            LoopPrompts.verdict(goal, "EVIDENCE: $evidence\nVERDICT: DONE", now, start)
        assertTrue(ok("00:03"))
        assertTrue(ok("Stopwatch [on]"))
        assertFalse(ok("Pause"))                 // an offered button is not evidence
        assertFalse(ok("No alarms"))             // already there before the task
        assertFalse(ok("01:00"))                 // not on the screen
        assertFalse(ok("none"))
        assertFalse(LoopPrompts.verdict("x", "EVIDENCE: 00:03\nVERDICT: NOT_DONE", now, start))
        assertTrue(ok("Journey.pdf", "search for «Journey»"))   // new result with the requester's text
        assertFalse(ok("Journey.pdf"))
        assertFalse(ok("Stopwatch [on]", "set a timer for 1 minute"))  // a value goal needs a value
        assertTrue(ok("00:03", "run the stopwatch for 3 seconds"))
        // A caption naming an option that is still offered is not evidence (Maps layer sheet, measured).
        val sheet = Observation(listOf(Control(Operation.TAP, "Default", true), Control(Operation.TAP, "Satellite")),
            listOf("Map type", "Satellite"))
        assertFalse(LoopPrompts.verdict("choose the Satellite map type", "EVIDENCE: Satellite\nVERDICT: DONE", sheet, start))
        val chosen = Observation(listOf(Control(Operation.TAP, "Default"), Control(Operation.TAP, "Satellite", true)),
            listOf("Map type", "Satellite"))
        assertTrue(LoopPrompts.verdict("choose the Satellite map type", "EVIDENCE: Satellite [on]\nVERDICT: DONE", chosen, start))
    }

    @Test fun offeredGoalVerbMeansNotDone() {
        val o = Observation(listOf(Control(Operation.TAP, "Start"), Control(Operation.TAP, "Timer")), emptyList())
        assertEquals("Start", LoopPrompts.pending("start the stopwatch", o))
        assertEquals("Start", LoopPrompts.pending("запусти секундомер", o))
        assertNull(LoopPrompts.pending("show the Timer tab", o))
        assertNull(LoopPrompts.pending("start the stopwatch", o.copy(controls = listOf(Control(Operation.TAP, "Start", true)))))
    }

    @Test fun goalNamedItemsAreHinted() {
        val o = Observation(listOf(Control(Operation.TAP, "Start"), Control(Operation.TAP, "Stopwatch"), Control(Operation.TAP, "Timer", true)), emptyList())
        assertEquals(listOf("Stopwatch"), LoopPrompts.named("start the stopwatch", o))
        assertTrue(LoopPrompts.act("start the stopwatch", emptyList(), emptyList(), o, null).contains("Hint: the goal names Stopwatch"))
        assertTrue(LoopPrompts.named("show the timer", o).isEmpty())   // already selected
    }

    @Test fun restatementIsOneShortLine() {
        assertEquals("Start the stopwatch.", LoopPrompts.restate("GOAL: Start the stopwatch.\n1. Tap"))
        assertNull(LoopPrompts.restate("1. Tap Stopwatch"))
        assertEquals(100, LoopPrompts.restate("GOAL: " + "a".repeat(300))!!.length)
    }

    @Test fun planIsShortAndInert() {
        val plan = LoopPrompts.cleanPlan("Sure!\n1. Tap Timer\n2. Tap ‮Start\n" + (3..9).joinToString("\n") { "$it. step" })
        assertEquals(5, plan.size)
        assertEquals("2. Tap Start", plan[1])
        assertTrue(LoopPrompts.cleanPlan(null).isEmpty())
    }

    /** A driver that plays fixed decisions, to test the loop alone. */
    private class Fixed(vararg val answers: Decision, override val checksEachStep: Boolean = false) : Driver {
        val notes = mutableListOf<String?>()
        var turn = 0
        override suspend fun plan(request: String, o: Observation) = request to emptyList<String>()
        override suspend fun next(goal: String, plan: List<String>, steps: List<Step>, o: Observation, note: String?, doneRejected: Boolean): Decision {
            notes.add(note)
            return answers.getOrElse(turn++) { Decision.GiveUp }
        }
        override suspend fun verify(request: String, o: Observation, start: Observation, steps: List<Step>, progress: (Progress) -> Unit) = true
    }

    @Test fun batchStopsWhenTheNextControlIsGone() = runBlocking {
        val clock = FakeClock()
        // Each item is offered again, unselected, when its turn comes, so the whole batch runs.
        val driver = Fixed(Decision.Act(listOf(Move(3), Move(2), Move(3))), Decision.Reached)
        assertEquals(Outcome.DONE, AgentLoop().run("go", clock, driver).outcome)
        assertEquals(listOf("Stopwatch", "Timer", "Stopwatch"), clock.performed.map { it.label })
        val other = FakeClock()
        val late = Fixed(Decision.Act(listOf(Move(3), Move(1))), Decision.Reached)
        AgentLoop().run("go", other, late)
        // Alarm was "selected" on the menu the model saw. That item is gone after the first tap.
        assertEquals(listOf("Stopwatch"), other.performed.map { it.label })
        assertTrue(late.notes[1]!!.contains("did not run"))
    }

    @Test fun oneBadNumberRejectsTheWholeBatch() = runBlocking {
        val clock = FakeClock()
        val result = AgentLoop().run("go", clock, Fixed(Decision.Act(listOf(Move(3), Move(99))), Decision.Act(emptyList()), Decision.Reached))
        assertEquals(Outcome.DONE, result.outcome)
        assertTrue(clock.performed.isEmpty())
    }

    @Test fun batchCannotPassTheActionLimit() = runBlocking {
        val clock = FakeClock()
        val result = AgentLoop(maxActions = 1).run("go", clock, Fixed(Decision.Act(listOf(Move(3), Move(2)))))
        assertEquals(Outcome.LIMIT, result.outcome)
        assertEquals(1, clock.performed.size)
    }

    @Test fun screenThatChangedWhileChoosingIsReadAgain() = runBlocking {
        val clock = FakeClock()
        var moved = false
        val port = object : ScreenPort by clock {
            override suspend fun perform(number: Int, seen: Observation): Boolean? {
                if (!moved) { moved = true; clock.tab = "Timer" }
                return clock.perform(number, seen)
            }
        }
        val driver = Fixed(Decision.Choose(3), Decision.Choose(3), Decision.Reached)
        assertEquals(Outcome.DONE, AgentLoop().run("go", port, driver).outcome)
        assertEquals(listOf("Stopwatch"), clock.performed.map { it.label })
        assertTrue(driver.notes[1]!!.contains("did not run"))
    }

    @Test fun screenThatNeverHoldsStillOrDeniesIsStopped() = runBlocking {
        var n = 0
        val restless = object : ScreenPort {
            override suspend fun observe() = Observation(listOf(Control(Operation.TAP, "Go")), listOf("${n++}"))
            override suspend fun perform(number: Int, seen: Observation): Boolean? = null
        }
        val many = Array<Decision>(20) { Decision.Choose(1) }
        assertEquals("denied before action", AgentLoop().run("go", restless, Fixed(*many)).reason)
        assertTrue(n < 10)
        val denied = object : ScreenPort by FakeClock() { override suspend fun perform(number: Int, seen: Observation): Boolean? = null }
        val once = Fixed(*many)
        assertEquals("denied before action", AgentLoop().run("go", denied, once).reason)
        assertEquals(1, once.turn)
    }

    @Test fun localPortRefusesTextWrittenByTheModel() = runBlocking {
        val port = object : ScreenPort {
            override suspend fun observe() = Observation(listOf(Control(Operation.TYPE, "Search", text = "Bach")), emptyList())
            override suspend fun perform(number: Int, seen: Observation): Boolean? = error("must not run")
        }
        assertEquals(Outcome.STOPPED, AgentLoop().run("find Bach", port, Fixed(Decision.Act(listOf(Move(1, "other"))))).outcome)
    }
}
