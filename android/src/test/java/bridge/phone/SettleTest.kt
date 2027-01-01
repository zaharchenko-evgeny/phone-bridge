package bridge.phone

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SettleTest {
    /** Runs one wait on a virtual clock. [events] are the times at which the app reports a change. */
    private fun wait(events: List<Long>): Long = runBlocking {
        var t = 1000L
        Settle({ t }, { t += it }, { events.map { 1000 + it }.filter { it <= t }.maxOrNull() ?: 0L }).await(1000L)
        t - 1000
    }

    @Test fun returnsSoonAfterTheLastChange() {
        assertEquals(140L, wait(listOf(10)))
        assertEquals(420L, wait(listOf(10, 100, 200, 290)))
    }
    @Test fun noChangeEndsEarly() = assertEquals(260L, wait(emptyList()))
    @Test fun restlessScreenEndsAtTheCap() = assertEquals(Settle.CAP, wait((0L..3000L step 50).toList()))
    @Test fun eventsBeforeTheActionDoNotCount() = assertEquals(260L, wait(listOf(-500)))
}
