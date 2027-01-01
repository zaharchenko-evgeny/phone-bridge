package bridge.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LocalAgentTest {
    private val status = Proposal("device_status", emptyMap())
    private class Fake(val ready: Boolean, val reply: () -> List<Proposal>) : LocalModel {
        var requests = 0
        override suspend fun available() = ready
        override suspend fun propose(text: String, allowed: Set<Capability>): List<Proposal> {
            requests++
            return reply()
        }
    }

    @Test fun policyCheckedEvenIfModelIgnoresTools() = runBlocking {
        val nav = Proposal("navigate", mapOf("lat" to 10, "lon" to 12))
        val fake = Fake(true) { listOf(nav) }
        val agent = LocalAgent(fake, fake, true)
        assertNull(agent.ask("10, 12", emptySet()).second)
        assertEquals(0, fake.requests)
        assertNull(agent.ask("10, 12").second)
        assertEquals(Action.Navigate(10.0,12.0), agent.ask("10, 12", setOf(Capability.NAVIGATE)).second)
    }

    @Test fun screenActionNeedsLocalGrantAndExplicitRequest() = runBlocking {
        val proposal = Proposal("open_stopwatch", emptyMap())
        val fake = Fake(true) { listOf(proposal) }
        val agent = LocalAgent(fake, fake, true)
        val grant = setOf(Capability.STOPWATCH)
        assertNull(agent.ask("Открой секундомер").second)
        assertNull(agent.ask("Не открывай секундомер", grant).second)
        assertNull(agent.ask("Покажи статус", grant).second)
        assertNull(proposal.copy(args = mapOf("package" to "other")).validate())
        assertEquals(Action.Stopwatch, agent.ask("Открой секундомер.", grant).second)
    }

    @Test fun timerIsBoundedAndCannotSelectPackages() {
        val proposal = Proposal("set_timer", mapOf("minutes" to 5))
        assertEquals(Action.Timer(5), proposal.validate())
        assertNull(proposal.copy(args = proposal.args + ("package" to "other")).validate())
        for (invalid in listOf(0, -1, 61, 5.5, Double.NaN, "5")) {
            assertNull(Proposal("set_timer", mapOf("minutes" to invalid)).validate())
        }
    }

    @Test fun delegatedTextCannotExpandPermissionsOrInventDuration() = runBlocking {
        val fake = Fake(true) { listOf(Proposal("set_timer", mapOf("minutes" to 5.0))) }
        val agent = LocalAgent(fake, fake, true)
        val clock = setOf(Capability.TIMER, Capability.STATUS)
        for (text in listOf("Запусти таймер на пять минут.", "Таймер на 5 минут", "Set a timer for five minutes")) {
            assertEquals(Action.Timer(5), agent.ask(text, clock).second)
            assertNull(agent.ask(text, setOf(Capability.STATUS)).second)
        }
        // The phone reads a plain duration itself. A model that answers another number is refused.
        assertEquals(Action.Timer(6), agent.ask("Таймер на 6 минут", clock).second)
        assertNull(validateLocal("Таймер на 6 минут", listOf(Proposal("set_timer", mapOf("minutes" to 5.0)))))
        for (text in listOf("Не ставь таймер на 5 минут", "Таймер на 5 секунд", "5", "Таймер на 5 минут и ещё один на 7 минут")) {
            assertNull(agent.ask(text, clock).second)
        }
    }

    @Test fun gemmaFirst() = runBlocking {
        val nano = Fake(true) { error("must stay idle") }
        val agent = LocalAgent(nano, Fake(true) { listOf(status) }, true)
        assertEquals(Availability.GEMMA, agent.availability())
        assertEquals(Availability.GEMMA to Action.Status, agent.ask("status"))
        assertEquals(0, nano.requests)
    }

    @Test fun nanoWithoutGemma() = runBlocking {
        val missing = Fake(false) { error("must stay idle") }
        val agent = LocalAgent(Fake(true) { listOf(status) }, missing, true)
        assertEquals(Availability.NANO to Action.Status, agent.ask("status"))
    }

    @Test fun onlyFallbackForMissingRuntime() = runBlocking {
        val gemma = Fake(true) { listOf(status) }
        for (nano in listOf(Fake(false) { error("unsupported") }, Fake(true) { throw NanoUnavailable() })) {
            val agent = LocalAgent(nano, gemma, true)
            assertEquals(Availability.GEMMA to Action.Status, agent.ask("status"))
        }
        assertEquals(2, gemma.requests)
    }

    @Test fun noRetryOnRefusalOrBadCall() = runBlocking {
        val nano = Fake(true) { error("no retry") }
        for (calls in listOf(emptyList(), listOf(status, status), listOf(Proposal("other", emptyMap())))) {
            val agent = LocalAgent(nano, Fake(true) { calls }, true)
            assertEquals(Availability.GEMMA to null, agent.ask("status"))
        }
    }

    @Test fun missingModelDoesNotDownloadOrExecute() = runBlocking {
        val missing = Fake(false) { error("unavailable") }
        assertEquals(Availability.INSTALL, LocalAgent(missing, missing, true).availability())
        assertEquals(Availability.UNSUPPORTED, LocalAgent(missing, missing, false).availability())
    }

    @Test fun requireOriginalCoordinatesAndExactSchema() {
        val nav = Proposal("navigate", mapOf("lat" to 55.75, "lon" to 37.61))
        assertEquals(Action.Navigate(55.75,37.61), validateLocal("До 55.75, 37.61.", listOf(nav)))
        for (q in listOf("покажи статус", "до 37.61, 55.75", "до -55.75, 37.61", "до 55.75, 37.61 или 45, 50")) {
            assertNull(validateLocal(q, listOf(nav)))
        }
        assertNull(nav.copy(args = nav.args + ("lat" to 91)).validate())
        assertNull(nav.copy(args = nav.args + ("lon" to Double.NaN)).validate())
        assertNull(nav.copy(args = nav.args + ("package" to "other")).validate())
        assertNull(nav.copy(args = nav.args + ("lat" to "55.75")).validate())
        assertNull(status.copy(args = mapOf("extra" to false)).validate())
    }

    private class FakeLaya(val ready: Boolean) : LayaRuntime, Warmable {
        var warmed = 0
        override suspend fun available() = ready
        override suspend fun warm() { warmed++ }
        override suspend fun logits(rows: List<LayaRow>) = error("not used")
        override val tokenizer: LayaTokenizer get() = error("not used")
    }
    private val clock = ScreenTarget("com.clock", "Clock")
    private val chat = ScreenTarget("com.chat", "Chat")
    private fun liveFor(vararg on: ScreenTarget) = object : LiveAccess {
        override fun configured() = on.isNotEmpty()
        override fun driver(target: ScreenTarget) = if (target in on) LiveDriver("sk-test", "m", target.label) else null
    }

    @Test fun layaAloneRunsScreenTasksAndPlainRequestsWithoutALanguageModel() = runBlocking {
        val missing = Fake(false) { error("must stay idle") }
        val laya = FakeLaya(true)
        val agent = LocalAgent(missing, missing, true, laya)
        assertEquals(Availability.LAYA, agent.availability())
        assertTrue(agent.availability().ready)
        assertTrue(agent.driver(clock) is LayaDriver)
        agent.warm(clock)
        assertEquals(1, laya.warmed)
        val all = Capability.entries.toSet()
        assertEquals(Action.Timer(5), agent.ask("Set a timer for five minutes", all).second)
        assertEquals(Action.Navigate(48.137, 11.575), agent.ask("Navigate to 48.137, 11.575", all).second)
        assertEquals(Action.Status, agent.ask("Show device status", all).second)
        assertNull(agent.ask("Navigate to 98.137, 11.575", all).second)
        assertNull(agent.ask("Do not navigate to 48.137, 11.575", all).second)
        assertNull(agent.ask("Navigate to 48.137, 11.575", setOf(Capability.STATUS)).second)
    }

    @Test fun cloudModelWorksOnlyInAppsWithLiveOn() = runBlocking {
        val missing = Fake(false) { error("must stay idle") }
        val laya = FakeLaya(true)
        val agent = LocalAgent(missing, missing, true, laya, liveFor(chat))
        assertTrue(agent.driver(chat) is LiveDriver)
        assertTrue(agent.driver(clock) is LayaDriver)
        agent.warm(chat)
        assertEquals(0, laya.warmed)
        // No key or no app: nothing ever reaches the cloud driver, even without a local model.
        assertNull(LocalAgent(missing, missing, true, null, liveFor()).driver(chat))
        assertNull(LocalAgent(missing, missing, true, null, liveFor(chat)).driver(clock))
        assertEquals(Availability.INSTALL, LocalAgent(missing, missing, true, null, liveFor()).availability())
        assertEquals(Availability.LIVE, LocalAgent(missing, missing, true, null, liveFor(chat)).availability())
    }
}
