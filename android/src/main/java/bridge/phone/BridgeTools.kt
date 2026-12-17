package bridge.phone

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * The tools a scenario may use on this phone. Local and remote callers share this class.
 * [apps] limits which enabled packages the caller may touch: everything for the owner,
 * the client's app grant for a remote agent. [live] is rechecked before every tool call.
 */
class BridgeTools(
    /** The current host screen. A scenario can outlive one instance, for example when the theme changes. */
    private val host: () -> android.content.Context,
    private val catalog: ToolCatalog,
    private val intents: IntentCatalog,
    private val agent: LocalAgent,
    private val apps: (String) -> Boolean,
    private val capabilities: () -> Set<Capability>,
    private val expires: Long,
    private val live: () -> Boolean,
    private val onProgress: (String) -> Unit = {},
    private val screenApps: (String) -> Boolean = apps,
    private val delegate: () -> Boolean = { true }
) : ScenarioTools {

    override suspend fun run(tool: String, args: Map<String, Any?>): ToolResult {
        currentCoroutineContext().ensureActive()
        interruption()?.let { return it }
        return when (tool) {
            "device_status" -> ToolResult(true, mapOf("platform" to "android",
                "maps" to (Capability.NAVIGATE in capabilities()), "screen_service" to ScreenService.ready))
            "list_intents" -> {
                val filter = (args["app"] as? String)?.trim()?.lowercase()
                val entries = intents.list({ apps(it) && (filter == null || it == filter ||
                    intents.enabledApps()[it]?.lowercase() == filter) }, withScreens = filter != null)
                if (filter != null && entries.isEmpty())
                    ToolResult.fail("not_allowed", "No enabled app matches the filter. Call list_intents without app to see available apps")
                else ToolResult(true, intents.describe(entries, if (filter != null) emptyMap()
                    else entries.map { it.pkg }.distinct().associateWith { intents.screens(it).size.coerceAtMost(IntentCatalog.MAX_SCREENS) })
                    .apply { if (filter != null) put("filters", entries.map { it.pkg }.distinct().associateWith(intents::filters)) })
            }
            "call_intent" -> {
                @Suppress("UNCHECKED_CAST")
                val inner = (args["args"] as? Map<String, Any?>) ?: emptyMap()
                intents.call(args["intent"] as String, inner, { interruption() == null && apps(it) }, ScreenService.context ?: host())
            }
            "screen_task" -> screen(args["app"] as String, args["goal"] as String)
            "local_task" -> local(args["text"] as String)
            "wait" -> wait((args["seconds"] as Number).toInt() * 1000L)
            else -> ToolResult.fail("unknown_tool", "Unknown tool '$tool'")
        }
    }

    private fun interruption(): ToolResult? = when {
        System.currentTimeMillis() >= expires -> ToolResult.fail("timeout", "The scenario deadline elapsed")
        !live() -> ToolResult.fail("stopped", "The caller's access or session ended")
        else -> null
    }

    private suspend fun wait(duration: Long): ToolResult {
        // A wait cannot hold the scenario past its deadline or an observed grant change.
        val until = android.os.SystemClock.elapsedRealtime() + duration
        while (true) {
            interruption()?.let { return it }
            val remaining = until - android.os.SystemClock.elapsedRealtime()
            if (remaining <= 0) return ToolResult(true)
            delay(minOf(remaining, 250L))
        }
    }

    private suspend fun screen(label: String, goal: String): ToolResult {
        if (!ScreenService.ready) return ToolResult.fail("screen_off", "Enable Phone Bridge · App controls in Android Accessibility settings")
        val target = ScreenApps(host()).targets().filter { screenApps(it.key) }.singleOrNull { it.label.equals(label.trim(), true) }
            ?: return ToolResult.fail("not_allowed", "No matching app has screen controls for this caller")
        return screen(ScreenTask(target, goal))
    }

    private suspend fun screen(task: ScreenTask, requiresDelegation: Boolean = false): ToolResult {
        val target = task.target
        interruption()?.let { return it }
        AlwaysOn.wake(host())
        interruption()?.let { return it }
        var loop: LoopResult? = null
        var attempted = 0
        val status = suspendCancellableCoroutine { cont ->
            val started = ScreenService.start(host(), task, agent, expires,
                { if (cont.isActive && interruption() == null && screenApps(target.key) &&
                    (!requiresDelegation || delegate())) setOf(target.key) else emptySet() }, { p ->
                    when (p) {
                        is Progress.Acting -> {
                            attempted = p.turn
                            if (cont.isActive) onProgress("Running screen action ${p.turn}…") else Unit
                        }
                        is Progress.Checking -> if (cont.isActive) onProgress("Checking screen task…") else Unit
                        else -> Unit
                    }
                }, scenario = true, onLoopResult = { loop = it }) {
                if (cont.isActive) cont.resume(it)
            }
            if (!started && cont.isActive) cont.resume("start_failed")
        }
        if (status == "start_failed") interruption()?.let { return it }
        return scenarioScreenResult(status, loop, attempted)
    }

    private suspend fun local(text: String): ToolResult {
        if (!delegate()) return ToolResult.fail("not_allowed", "This caller may not delegate text to the local model")
        if (ScreenPolicy.targeted(text)) {
            if (!ScreenService.ready) return ToolResult.fail("screen_off", "Enable Phone Bridge · App controls in Android Accessibility settings")
            val task = ScreenPolicy.parse(text, ScreenApps(host()).targets().filter { screenApps(it.key) })
                ?: return ToolResult.fail("not_allowed", "Use the name of an app that has screen controls for this caller")
            return screen(task, requiresDelegation = true)
        }
        val tools = capabilities()
        val (_, action) = withContext(Dispatchers.Default) { agent.ask(text, tools) }
        interruption()?.let { return it }
        if (!delegate()) return ToolResult.fail("not_allowed", "This caller may not delegate text to the local model")
        action ?: return ToolResult.fail("no_action", "The local model found no allowed action for this text")
        val status = suspendCancellableCoroutine { cont ->
            catalog.execute(host(), action, expires, {
                if (cont.isActive && interruption() == null && delegate()) capabilities().intersect(tools) else emptySet()
            }) {
                if (cont.isActive) cont.resume(it)
            }
        }
        return when (status) {
            "ok", "launched" -> ToolResult(true, mapOf("status" to status, "action" to action.capability.tool))
            "expired" -> ToolResult.fail("timeout", "The deadline passed before Android accepted the action")
            "denied" -> ToolResult.fail("denied", "The action was not authorized")
            else -> ToolResult.fail("dispatch_failed", "Android could not launch the action")
        }
    }
}
