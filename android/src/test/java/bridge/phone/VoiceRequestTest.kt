package bridge.phone

import org.junit.Assert.*
import org.junit.Test

class VoiceRequestTest {
    @Test fun onlyFirstFinalResultOnce() {
        val session = VoiceRequest()
        assertTrue(session.begin(10))
        assertFalse(session.begin(20))
        assertEquals("Set a timer for five minutes",session.complete(true, listOf(" Set a timer for five minutes ", "other"), 900))
        assertNull(session.complete(true, listOf("repeat"), 950))
    }

    @Test fun cancelledStaleEmptyAndUnsolicitedResultsAreIgnored() {
        val session = VoiceRequest()
        assertNull(session.complete(true,listOf("unexpected"),0))
        for (result in listOf(null, emptyList(), listOf("   "), listOf("x".repeat(321)), listOf("a\nb"))) {
            assertTrue(session.begin(0))
            assertNull(session.complete(true,result,1))
        }
        session.begin(1)
        assertNull(session.complete(false,listOf("cancelled"),100))
        session.begin(1)
        assertNull(session.complete(true,listOf("late"),60002))
    }
}
