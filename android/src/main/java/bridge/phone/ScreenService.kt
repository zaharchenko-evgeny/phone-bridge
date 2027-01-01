package bridge.phone

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.app.KeyguardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo as Node
import kotlinx.coroutines.*

class ScreenService : AccessibilityService() {
    companion object {
        const val TARGET = "com.android.deskclock"
        const val MAX_TASK_MS = 180_000L
        /** How long the target app may take to come to the front. */
        private const val START_MS = 4000L
        private var connected: ScreenService? = null
        val ready get() = connected != null
        fun stopFor(key: String) { connected?.takeIf { it.active == key }?.session?.cancel() }
        fun start(activity: android.content.Context, task: ScreenTask, agent: LocalAgent?, expires: Long,
                  grant: (() -> Set<String>)?, onProgress: ((Progress) -> Unit)? = null, scenario: Boolean = false,
                  onLoopResult: ((LoopResult) -> Unit)? = null, done: (String) -> Unit): Boolean {
            val service = connected ?: return false
            // A scenario was started from the foreground and may have opened other apps since then.
            // A screen it starts itself must still be usable; a background caller (the agent link) has no screen.
            val host = activity as? Activity
            if ((host != null && (host.isFinishing || host.isDestroyed || (!scenario && !host.hasWindowFocus()))) || service.active != null)
                return false
            service.progress = onProgress
            return service.begin(activity, task, agent, expires, grant, onLoopResult, done)
        }
        /** Start an intent from the bound service, which Android lets launch activities from the background. */
        fun launch(intent: Intent): Boolean = connected?.let { s ->
            runCatching { s.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess } == true
        val context: android.content.Context? get() = connected
        /** Always on: a tiny invisible accessibility overlay holds the screen on. Set by [AlwaysOn]. */
        var keepScreenOn = false
            set(value) { field = value; connected?.let { s -> s.scope.launch { s.applyKeepOn() } } }
        fun open(activity: android.content.Context): Boolean {
            val clock = ScreenApps(activity).targets().singleOrNull { it.key == TARGET } ?: return false
            return start(activity, ScreenTask(clock, "open Stopwatch"), null, System.currentTimeMillis()+5000, null) {}
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active: String? = null
    private var session: Job? = null
    private var progress: ((Progress) -> Unit)? = null
    private val apps by lazy { ScreenApps(this) }
    private var keeper: android.view.View? = null
    override fun onServiceConnected() { connected = this; AlwaysOn.refresh(this); applyKeepOn() }
    private fun applyKeepOn() {
        val wm = getSystemService(android.view.WindowManager::class.java) ?: return
        val want = keepScreenOn && connected === this
        if (want && keeper == null) {
            val params = android.view.WindowManager.LayoutParams(1, 1,
                android.view.WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                android.graphics.PixelFormat.TRANSLUCENT)
            val view = android.view.View(this)
            if (runCatching { wm.addView(view, params) }.isSuccess) keeper = view
        } else if (!want) keeper?.let { runCatching { wm.removeView(it) }; keeper = null }
    }
    /** When the target app last reported a change. The event itself is not read or kept. */
    @Volatile private var lastEvent = 0L
    /** How long one label may be during the current task. */
    private var chars = 48
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (active != null && event?.packageName == active) lastEvent = SystemClock.elapsedRealtime()
    }
    override fun onInterrupt() { session?.cancel() }
    private fun detach() {
        if (connected === this) connected = null
        applyKeepOn()
        session?.cancel()
    }
    override fun onUnbind(intent: Intent?): Boolean { detach(); return super.onUnbind(intent) }
    override fun onDestroy() { detach(); scope.cancel(); super.onDestroy() }

    private fun begin(activity: android.content.Context, task: ScreenTask, agent: LocalAgent?, expires: Long,
                      grant: (() -> Set<String>)?, onLoopResult: ((LoopResult) -> Unit)?, done: (String) -> Unit): Boolean {
        val target = task.target
        val intent = apps.entry(target) ?: return false
        val deadline = SystemClock.elapsedRealtime() + (expires - System.currentTimeMillis()).coerceIn(0,MAX_TASK_MS)
        fun expired() = System.currentTimeMillis() >= expires || SystemClock.elapsedRealtime() >= deadline
        fun allowed(pkg: String) = ScreenPolicy.permitted(target, pkg,
            getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false,
            connected === this && !expired(), deadline, SystemClock.elapsedRealtime(),
            apps.approved(target), grant?.invoke())
        if (!allowed(target.key)) return false
        active = target.key
        lastEvent = 0
        // Load the model while the app opens, so the first decision does not wait for it.
        if (agent != null) scope.launch(Dispatchers.Default) { runCatching { agent.warm(target) } }
        try {
            // Keep the current screen when the target is already in front, for example after an intent
            // opened one of its pages. Otherwise start it from its launcher entry.
            val inFront = rootInActiveWindow?.packageName == target.key
            serviceInfo = serviceInfo.apply { packageNames = arrayOf(target.key) }
            if (!inFront) startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            reset()
            return false
        }
        session = scope.launch {
            var result = "denied"
            try {
                // Wait for the target to come to the front. Until then only the package name in front is read.
                val opened = SystemClock.elapsedRealtime()
                while (SystemClock.elapsedRealtime() - opened < START_MS) {
                    delay(40)
                    if (!allowed(target.key)) break
                    if (rootInActiveWindow?.packageName != target.key) continue
                    result = operate(task, agent, ::allowed, onLoopResult)
                    break
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { debug(e); result = "unavailable" }
            catch (e: LinkageError) { debug(e); result = "unavailable" }
            finally {
                reset()
                done(if (expired()) "expired" else result)
            }
        }
        return true
    }

    private fun debug(e: Throwable) {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0)
            android.util.Log.d("BridgeLoop", "task failed: ${e.javaClass.simpleName} ${e.message?.take(120)}")
    }

    private fun reset() {
        active = null
        session = null
        progress = null
        chars = 48
        runCatching { serviceInfo = serviceInfo.apply { packageNames = arrayOf(packageName) } }
    }

    // node is null only for the system BACK entry.
    private data class Option(val control: Control, val node: Node?)
    private data class Snapshot(val options: List<Option>, val text: List<String>, val window: Int) {
        val observation get() = Observation(options.map { it.control }, text)
    }

    private fun clean(value: CharSequence?) = value?.toString()
        ?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }?.trim()?.take(chars).orEmpty()

    private fun own(node: Node) = clean(node.text ?: node.contentDescription ?: node.hintText)

    /**
     * Descendant texts of a container in reading order, joined up to 60 characters, and whether a child switch
     * is on. List rows are often clickable containers whose meaning lives in child texts, such as "Battery 85%".
     */
    private fun inner(node: Node): Triple<Pair<String, String>, Boolean, Boolean> {
        val parts = mutableListOf<String>()
        var checked = false
        var checkable = false
        var visited = 0
        fun walk(n: Node, depth: Int) {
            if (depth > 6) return
            for (i in 0 until n.childCount.coerceAtMost(16)) {
                if (++visited > 60) return
                val c = n.getChild(i) ?: continue
                if (c.isCheckable) checkable = true
                if (c.isCheckable && c.isChecked) checked = true
                if (!c.isEditable && !c.isPassword && parts.sumOf { it.length + 1 } < ElementName.LIMIT)
                    own(c).takeIf { it.isNotEmpty() }?.let(parts::add)
                walk(c, depth + 1)
            }
        }
        walk(node, 1)
        return Triple(ElementName.split(parts), checked, checkable)
    }

    private fun snapshot(root: Node, literals: List<String>, back: Boolean, limit: Int = 24, texts: Int = 24,
                         composes: Boolean = false): Snapshot {
        val result = mutableListOf<Option>()
        val text = mutableListOf<String>()
        var remaining = limit * 10
        fun walk(node: Node, depth: Int) {
            if (--remaining < 0 || depth > 16 || result.size >= limit || node.packageName != active ||
                node.windowId != root.windowId || node.isPassword ||
                (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)) return
            if (node.isVisibleToUser && node.isEnabled) {
                val actions = node.actionList.map { it.id }
                // A field's text is what was typed, so a field is named by its hint or description.
                val own = if (node.isEditable) clean(node.hintText ?: node.contentDescription) else own(node)
                // A clickable row is named by its child texts, such as "Use Dark theme" next to a switch. A list
                // is named by its first items. An element with no text at all falls back to its resource id.
                val inner = if (own.isEmpty() && (node.isClickable || node.isScrollable) && !node.isEditable) inner(node) else null
                val label = own.ifEmpty { inner?.first?.first.orEmpty() }.ifEmpty { ElementName.fromId(node.viewIdResourceName) }
                val detail = if (own.isEmpty()) inner?.first?.second.orEmpty() else ""
                val checked = node.isChecked || (node.isClickable && inner?.second == true)
                val checkable = node.isCheckable || (node.isClickable && inner?.third == true)
                val on = node.isSelected || checked
                fun add(op: Operation, literal: String? = null) {
                    result.add(Option(Control(op,label,on,literal,clean(node.className).substringAfterLast('.'),checked,detail,checkable),node))
                }
                if (node.isEditable) {
                    val variation = node.inputType and InputType.TYPE_MASK_VARIATION
                    if (Node.ACTION_SET_TEXT in actions && variation !in setOf(16, 128, 144, 224))
                        if (composes) {
                            add(Operation.TYPE)
                            // What the field holds now, so the model can see its own text arrive.
                            clean(node.text).takeIf { it.isNotEmpty() && !node.isShowingHintText && text.size < texts }
                                ?.let { text.add("${label.ifEmpty { "text field" }}: $it") }
                        } else literals.forEach { add(Operation.TYPE, it) }
                    return
                }
                val clickable = node.isClickable && label.isNotEmpty() && Node.ACTION_CLICK in actions
                if (clickable) add(Operation.TAP)
                if (clickable && !inner?.first?.first.isNullOrEmpty()) {
                    // The row is one control. Its switch state is state text, so turning it on is visible
                    // evidence. Its child texts are not repeated as state.
                    if (on && text.size < texts) "$label [on]".takeIf { t -> text.none { it.equals(t, true) } }?.let(text::add)
                    return
                }
                // Read-only visible text lets the model verify the outcome. It leaves the device only in Live mode.
                // Selection is state too, such as the current tab. Mark it the same way as selected controls.
                if (!clickable && text.size < texts) clean(node.text ?: node.contentDescription).takeIf { it.isNotEmpty() }
                    ?.let { it + if (node.isSelected || node.isChecked) " [on]" else "" }
                    ?.takeIf { t -> text.none { it.equals(t, true) } }?.let(text::add)
                if (node.isScrollable) {
                    if (Node.ACTION_SCROLL_FORWARD in actions) add(Operation.FORWARD)
                    if (Node.ACTION_SCROLL_BACKWARD in actions) add(Operation.BACKWARD)
                }
            }
            for (i in 0 until node.childCount.coerceAtMost(80)) {
                if (remaining <= 0 || result.size >= limit) break
                node.getChild(i)?.let { walk(it,depth+1) }
            }
        }
        walk(root,0)
        if (back && result.isNotEmpty()) result.add(Option(Control(Operation.BACK,"Back"),null))
        return Snapshot(result,text,root.windowId)
    }

    private suspend fun operate(task: ScreenTask, agent: LocalAgent?, allowed: (String) -> Boolean,
                                onLoopResult: ((LoopResult) -> Unit)?): String {
        fun current() = rootInActiveWindow?.takeIf { allowed(it.packageName.toString()) }
        if (agent == null) return shortcut(::current)
        val literals = ScreenPolicy.literals(task.request)
        val driver = agent.driver(task.target) ?: return "unavailable"
        chars = driver.chars
        fun read(root: Node) = snapshot(root,literals,true,driver.limit,driver.texts,driver.composes)
        var last: Snapshot? = null
        var acted = SystemClock.elapsedRealtime()
        val settle = Settle({ SystemClock.elapsedRealtime() }, { delay(it) }, { lastEvent })
        val port = object : ScreenPort {
            override suspend fun observe(): Observation? {
                val before = last?.observation
                while (true) {
                    settle.await(acted)
                    val snap = read(current() ?: return null)
                    val waited = SystemClock.elapsedRealtime() - acted
                    // An app that is still opening has nothing to choose from, and a slow app may show the
                    // effect of an action late. Give both a little more time, but never a fixed delay.
                    val pending = if (snap.options.none { it.node != null }) waited < Settle.EMPTY
                        else before == snap.observation && waited < Settle.EFFECT
                    if (!pending) { last = snap; return snap.observation }
                    delay(60)
                }
            }
            override suspend fun perform(number: Int, seen: Observation) = act(number, seen, null)
            override suspend fun type(number: Int, seen: Observation, text: String) =
                if (driver.composes && text.isNotEmpty() && text.length <= LiveDriver.MAX_TEXT) act(number, seen, text) else null

            private suspend fun act(number: Int, seen: Observation, written: String?): Boolean? {
                acted = SystemClock.elapsedRealtime()
                val before = last?.takeIf { it.observation == seen } ?: return null
                val fresh = current()?.takeIf { it.windowId == before.window } ?: return null
                val choices = read(fresh)
                if (!ScreenPolicy.stable(number,seen.controls,choices.observation.controls)) return null
                val (choice,node) = choices.options[number-1]
                if (!LoopPrompts.actionAllowed(task.request, choice)) return null
                if ((written != null || choice.text == null) && (written != null) != (choice.op == Operation.TYPE)) return null
                currentCoroutineContext().ensureActive()
                if (choice.op == Operation.BACK) return performGlobalAction(GLOBAL_ACTION_BACK)
                if (node == null || before.options[number-1].node != node || !node.refresh() || !node.isEnabled ||
                    !node.isVisibleToUser || node.isPassword ||
                    (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive) ||
                    node.packageName != active || current()?.windowId != before.window) return null
                acted = SystemClock.elapsedRealtime()
                return when (choice.op) {
                    Operation.TAP -> node.performAction(Node.ACTION_CLICK)
                    Operation.FORWARD -> node.performAction(Node.ACTION_SCROLL_FORWARD)
                    Operation.BACKWARD -> node.performAction(Node.ACTION_SCROLL_BACKWARD)
                    Operation.TYPE -> {
                        // Local models only pick the requester's own words. Live mode may write text itself.
                        val value = written ?: choice.text?.takeIf { it in literals }
                        val typed = value != null && node.performAction(Node.ACTION_SET_TEXT, Bundle().apply {
                            putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                        })
                        // Search fields often require an IME submission to replace suggestions with results.
                        // Only submit for an explicit search request and an advertised action.
                        val searchField = listOf(node.hintText, node.viewIdResourceName, choice.label)
                            .any { it?.toString()?.contains(Regex("search|поиск|suchen", RegexOption.IGNORE_CASE)) == true }
                        if (typed && searchField && Build.VERSION.SDK_INT >= 30 && LoopPrompts.searchGoal(task.request) &&
                            node.refresh() && node.packageName == active && node.isEnabled && node.isVisibleToUser &&
                            !node.isPassword && (Build.VERSION.SDK_INT < 34 || !node.isAccessibilityDataSensitive) &&
                            node.actionList.any { it.id == Node.AccessibilityAction.ACTION_IME_ENTER.id } &&
                            current()?.windowId == before.window) {
                            node.performAction(Node.AccessibilityAction.ACTION_IME_ENTER.id)
                        } else typed
                    }
                    Operation.BACK -> false
                }
            }
        }
        // Node access stays on the main thread. The model runs off it inside Gemma and Nano.
        val report = progress
        // Debuggable builds trace each loop to logcat for on-device model comparisons. Release builds log nothing.
        val trace = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val name = when (driver) { is LayaDriver -> "laya"; is LiveDriver -> "live"; else -> "llm" }
        val started = SystemClock.elapsedRealtime()
        val loop = if (driver is LiveDriver) AgentLoop(maxActions = LiveDriver.MAX_ACTIONS) else AgentLoop()
        val result = try { driver.session { loop.run(task.request, port, driver) { p ->
            if (trace) when (p) {
                is Progress.Acting -> android.util.Log.d("BridgeLoop", "$name ${p.turn}. " +
                    (if (driver is LiveDriver) "${p.control.op}" else LoopPrompts.describe(p.control)) + " at ${SystemClock.elapsedRealtime() - started} ms")
                is Progress.Verdict -> android.util.Log.d("BridgeLoop", "$name check ${p.accepted}" +
                    if (driver is LiveDriver) "" else ": ${p.answer.replace('\n', ' ')}")
                else -> {}
            }
            report?.invoke(p)
        } } } catch (e: LiveDriver.Failure) {
            // A fixed message, never an answer of the service.
            LoopResult(Outcome.FAILED, emptyList(), emptyList(), e.message.orEmpty())
        }
        if (trace) android.util.Log.d("BridgeLoop", "$name ${result.outcome} (${result.reason}) actions=${result.steps.size} " +
            "total=${SystemClock.elapsedRealtime() - started} ms" + ((driver as? LayaDriver)?.let { " calls=${it.calls} model=${it.millis} ms load=${Laya.loadMillis} ms" } ?: "") +
            ((driver as? LiveDriver)?.let { " calls=${it.calls} model=${it.millis} ms" } ?: ""))
        val final = if (result.outcome == Outcome.DONE && current() == null)
            result.copy(outcome = Outcome.STOPPED, reason = "context lost") else result
        onLoopResult?.invoke(final)
        return final.outcome.status
    }

    // The no-model stopwatch shortcut taps one exact label once.
    private suspend fun shortcut(current: () -> Node?): String {
        delay(650)
        val root = current() ?: return "denied"
        val snap = snapshot(root,emptyList(),false)
        val number = snap.options.indices.singleOrNull { snap.options[it].control.op == Operation.TAP &&
            snap.options[it].control.label in setOf("Stopwatch","Секундомер","Stoppuhr") } ?: return "denied"
        val node = snap.options[number].node ?: return "denied"
        if (!node.refresh() || node.packageName != active || current()?.windowId != snap.window) return "denied"
        return if (node.performAction(Node.ACTION_CLICK)) "launched" else "unavailable"
    }
}
