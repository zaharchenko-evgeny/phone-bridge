package bridge.phone

// Only fixed codes leave the executor. Never include a model answer or a node label.
fun LoopResult.reasonCode(): String = when (outcome) {
    Outcome.DONE -> "verified"
    Outcome.LIMIT -> "action_limit"
    Outcome.STOPPED -> when (reason) {
        "target not available" -> "target_unavailable"
        "context lost" -> "context_lost"
        else -> "stopped"
    }
    Outcome.FAILED -> when (reason) {
        "completion not confirmed" -> "completion_not_confirmed"
        "model gave up" -> "model_gave_up"
        "no valid decision" -> "invalid_decision"
        "repeated action without effect" -> "no_progress"
        "alternating between two actions" -> "loop_detected"
        else -> "failed"
    }
}

data class TaskReceipt(val status: String, val reason: String, val steps: Int = 0) {
    fun fields(elapsed: Long): Map<String, Any?> = mapOf(
        "goal_achieved" to if (status == "completed" && reason == "verified") true else null,
        "duration_ms" to elapsed.coerceIn(0,95000),
        "steps" to steps,
        "reason" to reason
    )

    fun wireStatus(version: Int) = if (version == 1) status else when (status) {
        "completed" -> "launched"
        "failed" -> "unavailable"
        "timed_out" -> "expired"
        "cancelled" -> "denied"
        else -> status
    }

    companion object {
        fun screen(signal: String, loop: LoopResult?, attempted: Int = 0): TaskReceipt {
            val count = maxOf(attempted, loop?.steps?.size ?: 0)
            return when {
                signal == "expired" -> TaskReceipt("timed_out", "deadline_exceeded", count)
                signal == "denied" -> TaskReceipt("denied", if (loop?.outcome == Outcome.STOPPED) loop.reasonCode() else "stopped", count)
                loop == null -> TaskReceipt("unavailable", "target_unavailable", count)
                loop.outcome == Outcome.DONE && signal == "launched" -> TaskReceipt("completed", "verified", count)
                loop.outcome == Outcome.STOPPED -> TaskReceipt("denied", loop.reasonCode(), count)
                else -> TaskReceipt("failed", if (loop.outcome == Outcome.DONE) "failed" else loop.reasonCode(), count)
            }
        }
        fun dispatch(signal: String) = when (signal) {
            "launched" -> TaskReceipt("launched", "action_dispatched", 1)
            "ok" -> TaskReceipt("ok", "status_read")
            "expired" -> TaskReceipt("timed_out", "deadline_exceeded")
            "denied" -> TaskReceipt("denied", "permission_denied")
            else -> TaskReceipt("unavailable", "dispatch_failed")
        }
    }
}
