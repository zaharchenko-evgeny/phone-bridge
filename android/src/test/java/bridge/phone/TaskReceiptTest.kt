package bridge.phone

import org.junit.Assert.*
import org.junit.Test

class TaskReceiptTest {
    private val secret = "private node text"
    private val done = LoopResult(Outcome.DONE,listOf(secret),listOf(Step(Control(Operation.TAP,secret),secret)),"verified")

    @Test fun onlyVerifiedLoopCanClaimCompletion() {
        val checked = TaskReceipt.screen("launched",done)
        assertEquals("completed",checked.wireStatus(1))
        assertEquals("launched",checked.wireStatus(0))
        assertEquals(true,checked.fields(10)["goal_achieved"])
        assertFalse(checked.fields(10).toString().contains(secret))
        assertEquals(1,checked.steps)
        for (r in listOf(TaskReceipt.dispatch("launched"),TaskReceipt.screen("launched",null),
            TaskReceipt.screen("expired",done), TaskReceipt.screen("denied",done),
            TaskReceipt.screen("unavailable",done))) {
            assertNull(r.fields(10)["goal_achieved"])
            assertNotEquals("completed",r.status)
        }
    }

    @Test fun failureIsRedactedAndLegacyGatewayGetsKnownStatus() {
        val r = TaskReceipt.screen("unavailable",done.copy(outcome=Outcome.FAILED,reason=secret),2)
        assertEquals("failed",r.status)
        assertEquals("unavailable",r.wireStatus(0))
        assertEquals(2,r.steps)
        assertFalse(r.fields(10).toString().contains(secret))
        assertEquals("action_limit",TaskReceipt.screen("unavailable",done.copy(outcome=Outcome.LIMIT)).reason)
        assertEquals("expired",TaskReceipt.screen("expired",null).wireStatus(0))
    }

    @Test fun historyAcceptsOnlyKnownFields() {
        val summary = AgentHistory.summary(listOf(mapOf("tool" to "screen_task","ms" to 10,"result" to secret,
            "outcome" to "completed"),mapOf("tool" to secret, "status" to secret,"id" to secret)))
        assertTrue(summary.contains("screen_task · completed · 10 ms"))
        assertFalse(summary.contains(secret))
        assertEquals("unknown",AgentHistory.key(secret))
        assertEquals("unknown",AgentHistory.tool(secret))
        assertEquals(12,AgentHistory.summary(List(50) { null }).lines().size)
    }
}
