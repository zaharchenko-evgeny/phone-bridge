package bridge.phone

/**
 * Waits until a screen stops changing, using the time of the last accessibility event of the target app
 * instead of a fixed delay. Pure Kotlin: the clock, the pause and the event time come from the caller.
 */
class Settle(
    private val now: () -> Long,
    private val pause: suspend (Long) -> Unit,
    /** When the last event of the target arrived, on the same clock. */
    private val lastEvent: () -> Long
) {
    /**
     * Returns once no event came for [quiet] ms after at least one event since [since], or after [idle] ms
     * without any event. A screen that never rests, such as a running stopwatch, ends at [cap].
     */
    suspend fun await(since: Long, quiet: Long = QUIET, idle: Long = IDLE, cap: Long = CAP) {
        while (true) {
            val t = now()
            val event = lastEvent()
            if (t - since >= cap) return
            if (event >= since) { if (t - event >= quiet) return } else if (t - since >= idle) return
            pause(TICK)
        }
    }

    companion object {
        const val TICK = 20L
        const val QUIET = 120L
        const val IDLE = 250L
        const val CAP = 1200L
        /** How long an action may take to show its first effect before it counts as "no visible change". */
        const val EFFECT = 900L
        /** How long to wait for an app that shows no controls yet, such as during a cold start. */
        const val EMPTY = 3000L
    }
}
