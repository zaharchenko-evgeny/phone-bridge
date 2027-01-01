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

/** The answer to one agent request. [stopped] is a code from [RemoteReport.problems] when an action did not run. */
class RemoteReply(val data: Map<String, Any?>, val image: String?, val done: Int, val stopped: String?)

class ScreenService : AccessibilityService() {
    companion object {
        const val TARGET = "com.android.deskclock"
        const val MAX_TASK_MS = 180_000L
        /** How long the target app may take to come to the front. */
        private const val START_MS = 4000L
        private var connected: ScreenService? = null
        val ready get() = connected != null
        fun stopFor(key: String) {
            connected?.takeIf { it.active == key }?.session?.cancel()
            connected?.let { if (it.shown?.target == key) it.shown = null }
        }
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
            // Load the model while the app opens, so the first decision does not wait for it.
            val warm: (suspend () -> Unit)? = agent?.let { a -> { a.warm() } }
            return service.begin(task.target, expires, grant, warm, done) { allowed, _ -> service.operate(task, agent, allowed, onLoopResult) }
        }
        /**
         * One request of a connected agent in an app that the owner shows to agents: run its actions, then read the
         * new screen. [reply] gets the answer before [done] reports the end. False when nothing was started.
         */
        fun remote(context: android.content.Context, target: ScreenTarget, client: String, request: RemoteRequest, expires: Long,
                   grant: () -> Set<String>, reply: (RemoteReply) -> Unit, done: (String) -> Unit): Boolean {
            val service = connected ?: return false
            if (service.active != null || !ScreenApps(context).shared(target)) return false
            return service.begin(target, expires, grant, null, done) { allowed, opened -> service.serve(target, client, request, allowed, opened, reply) }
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
    /** What an agent saw last. Its numbers and coordinates are valid only for that agent and this screen. */
    private class Shown(val id: String, val client: String, val target: String, val window: Int, val space: ViewSpace,
                        val elements: List<ViewElement>, val nodes: List<Node>, val seen: Observation)
    private var shown: Shown? = null
    /** How long one label may be during the current task. */
    private var chars = 48
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (active != null && event?.packageName == active) lastEvent = SystemClock.elapsedRealtime()
    }
    override fun onInterrupt() { session?.cancel() }
    private fun detach() {
        if (connected === this) connected = null
        applyKeepOn()
        shown = null
        session?.cancel()
    }
    override fun onUnbind(intent: Intent?): Boolean { detach(); return super.onUnbind(intent) }
    override fun onDestroy() { detach(); scope.cancel(); super.onDestroy() }

    /** Opens [target] and runs [work] while every check holds. [work] also learns whether the app was opened for it. */
    private fun begin(target: ScreenTarget, expires: Long, grant: (() -> Set<String>)?, warm: (suspend () -> Unit)?,
                      done: (String) -> Unit, work: suspend ((String) -> Boolean, Boolean) -> String): Boolean {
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
        if (warm != null) scope.launch(Dispatchers.Default) { runCatching { warm() } }
        // Keep the current screen when the target is already in front, for example after an intent
        // opened one of its pages. Otherwise start it from its launcher entry.
        val inFront = rootInActiveWindow?.packageName == target.key
        try {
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
                    if (!inFront) delay(40)
                    if (!allowed(target.key)) break
                    if (rootInActiveWindow?.packageName != target.key) { delay(40); continue }
                    result = work(::allowed, !inFront)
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

    private class Named(val own: String, val label: String, val detail: String,
                        val inner: Triple<Pair<String, String>, Boolean, Boolean>?)

    private fun named(node: Node): Named {
        // A field's text is what was typed, so a field is named by its hint or description.
        val own = if (node.isEditable) clean(node.hintText ?: node.contentDescription) else own(node)
        // A clickable row is named by its child texts, such as "Use Dark theme" next to a switch. A list
        // is named by its first items. An element with no text at all falls back to its resource id.
        val inner = if (own.isEmpty() && (node.isClickable || node.isScrollable) && !node.isEditable) inner(node) else null
        val label = own.ifEmpty { inner?.first?.first.orEmpty() }.ifEmpty { ElementName.fromId(node.viewIdResourceName) }
        return Named(own, label, if (own.isEmpty()) inner?.first?.second.orEmpty() else "", inner)
    }

    /** [open] is for agents that see this app: fields take any text, and their contents are part of the screen. */
    private fun snapshot(root: Node, literals: List<String>, back: Boolean, limit: Int = 24, texts: Int = 24,
                         open: Boolean = false): Snapshot {
        val result = mutableListOf<Option>()
        val text = mutableListOf<String>()
        var remaining = limit * 10
        fun walk(node: Node, depth: Int) {
            if (--remaining < 0 || depth > 16 || result.size >= limit || node.packageName != active ||
                node.windowId != root.windowId || node.isPassword ||
                (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)) return
            if (node.isVisibleToUser && node.isEnabled) {
                val actions = node.actionList.map { it.id }
                val name = named(node)
                val inner = name.inner
                val label = name.label
                val detail = name.detail
                val checked = node.isChecked || (node.isClickable && inner?.second == true)
                val checkable = node.isCheckable || (node.isClickable && inner?.third == true)
                val on = node.isSelected || checked
                fun add(op: Operation, literal: String? = null) {
                    result.add(Option(Control(op,label,on,literal,clean(node.className).substringAfterLast('.'),checked,detail,checkable),node))
                }
                if (node.isEditable) {
                    val variation = node.inputType and InputType.TYPE_MASK_VARIATION
                    if (Node.ACTION_SET_TEXT in actions && (if (open) !secret(node) else variation !in setOf(16, 128, 144, 224)))
                        if (open) {
                            add(Operation.TYPE)
                            // What the field holds now, so the agent can see its own text arrive.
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
                // Read-only visible text lets the model verify the outcome. It leaves the device only in
                // apps that the owner shows to agents.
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
        fun read(root: Node) = snapshot(root,literals,true,driver.limit)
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
            override suspend fun perform(number: Int, seen: Observation): Boolean? {
                acted = SystemClock.elapsedRealtime()
                val before = last?.takeIf { it.observation == seen } ?: return null
                val fresh = current()?.takeIf { it.windowId == before.window } ?: return null
                val choices = read(fresh)
                if (!ScreenPolicy.stable(number,seen.controls,choices.observation.controls)) return null
                val (choice,node) = choices.options[number-1]
                if (!LoopPrompts.actionAllowed(task.request, choice)) return null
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
                        // Local models only pick the requester's own words.
                        val value = choice.text?.takeIf { it in literals }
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
        val name = if (driver is LayaDriver) "laya" else "llm"
        val started = SystemClock.elapsedRealtime()
        val result = driver.session { AgentLoop().run(task.request, port, driver) { p ->
            if (trace) when (p) {
                is Progress.Acting -> android.util.Log.d("BridgeLoop", "$name ${p.turn}. ${LoopPrompts.describe(p.control)} at ${SystemClock.elapsedRealtime() - started} ms")
                is Progress.Verdict -> android.util.Log.d("BridgeLoop", "$name check ${p.accepted}: ${p.answer.replace('\n', ' ')}")
                else -> {}
            }
            report?.invoke(p)
        } }
        if (trace) android.util.Log.d("BridgeLoop", "$name ${result.outcome} (${result.reason}) actions=${result.steps.size} " +
            "total=${SystemClock.elapsedRealtime() - started} ms" + ((driver as? LayaDriver)?.let { " calls=${it.calls} model=${it.millis} ms load=${Laya.loadMillis} ms" } ?: ""))
        val final = if (result.outcome == Outcome.DONE && current() == null)
            result.copy(outcome = Outcome.STOPPED, reason = "context lost") else result
        onLoopResult?.invoke(final)
        return final.outcome.status
    }

    // ---- Agents that see the screen ----

    private fun box(node: Node) = android.graphics.Rect().also(node::getBoundsInScreen).let { Box(it.left, it.top, it.right, it.bottom) }

    /** Fields that no agent may read, fill or tap, and that are black in a screenshot. */
    private fun secret(node: Node): Boolean {
        if (node.isPassword || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)) return true
        if (!node.isEditable) return false
        val variation = node.inputType and InputType.TYPE_MASK_VARIATION
        return when (node.inputType and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    private class Surroundings(val window: Box, val above: List<Box>, val secrets: List<Box>)

    /**
     * The app's window, the windows of others on top of it and its protected fields. From other windows only the
     * package name and the bounds are read. Null when any of it cannot be told, so callers fail closed.
     */
    private fun surroundings(root: Node): Surroundings? {
        val all = runCatching { windows }.getOrNull().orEmpty()
        val own = all.firstOrNull { it.id == root.windowId } ?: return null
        fun bounds(w: android.view.accessibility.AccessibilityWindowInfo) =
            android.graphics.Rect().also(w::getBoundsInScreen).let { Box(it.left, it.top, it.right, it.bottom) }
        val window = bounds(own).takeIf { it.width > 0 && it.height > 0 } ?: return null
        val above = mutableListOf<Box>()
        val roots = mutableListOf(root)
        for (w in all) if (w.id != own.id && w.layer > own.layer) {
            val b = bounds(w)
            // The app's own popups belong to it. The 1x1 window is this service's keep-awake overlay.
            val top = w.root
            if (top?.packageName == active) roots.add(top) else if (b.width > 1 || b.height > 1) above.add(b)
        }
        val secrets = mutableListOf<Box>()
        var budget = 4000
        fun walk(node: Node, depth: Int): Boolean {
            if (--budget < 0 || depth > 60) return false
            if (secret(node)) { if (node.isVisibleToUser) secrets.add(box(node)); return true }
            for (i in 0 until node.childCount) { if (!walk(node.getChild(i) ?: continue, depth + 1)) return false }
            return true
        }
        return if (roots.all { walk(it, 0) }) Surroundings(window, above, secrets) else null
    }

    private fun elements(snap: Snapshot): Pair<List<ViewElement>, List<Node>> {
        val rows = mutableListOf<ViewElement>()
        val nodes = mutableListOf<Node>()
        // A node with several operations, such as a clickable list, is one element.
        for (o in snap.options) {
            val node = o.node ?: continue
            val can = when (o.control.op) { Operation.TAP -> "tap"; Operation.TYPE -> "type"; else -> "scroll" }
            if (nodes.lastOrNull() === node) {
                val last = rows.last()
                if (can !in last.can) rows[rows.lastIndex] = last.copy(can = last.can + can)
            } else {
                nodes.add(node)
                rows.add(ViewElement(o.control.fullName, o.control.kind, o.control.selected, listOf(can), box(node)))
            }
        }
        return rows to nodes
    }

    private suspend fun serve(target: ScreenTarget, client: String, request: RemoteRequest, allowed: (String) -> Boolean,
                              opened: Boolean, reply: (RemoteReply) -> Unit): String {
        chars = 160
        fun current() = rootInActiveWindow?.takeIf { allowed(it.packageName.toString()) }
        fun read(root: Node) = snapshot(root, emptyList(), false, 80, 80, open = true)
        val settle = Settle({ SystemClock.elapsedRealtime() }, { delay(it) }, { lastEvent })
        var acted = SystemClock.elapsedRealtime()
        var done = 0
        var problem: String? = null
        var before: Observation? = null
        // Several scrolls in one request would otherwise hide everything between the first and the last screen.
        val passed = mutableListOf<Observation>()
        if (request.actions.isNotEmpty()) {
            val view = shown?.takeIf { it.id == request.view && it.client == client && it.target == target.key && !opened }
            if (view == null) problem = "stale_view"
            else for (action in request.actions) {
                acted = SystemClock.elapsedRealtime()
                problem = perform(action, view, ::current, ::read)
                if (problem != null) break
                done++
                before = view.seen
                settle.await(acted)
                if (action is RemoteAction.Scroll || action is RemoteAction.Swipe)
                    current()?.takeIf { it.windowId == view.window }?.let { passed.add(read(it).observation) }
            }
        }
        fun lost(): String {
            reply(RemoteReply(mapOf("app" to target.label, "done" to done,
                "stopped" to RemoteReport.stopped(done, "left_app")), null, done, "left_app"))
            return "denied"
        }
        // Read the result. An app that is still opening, or that reacts late, gets a little more time.
        var snap: Snapshot
        while (true) {
            settle.await(acted)
            snap = read(current() ?: return lost())
            val waited = SystemClock.elapsedRealtime() - acted
            val empty = snap.options.isEmpty() && snap.text.isEmpty()
            val limit = when { empty && opened -> Settle.EMPTY; empty || before == snap.observation -> Settle.EFFECT; else -> 0L }
            if (waited >= limit) break
            delay(60)
        }
        val root = current()?.takeIf { it.windowId == snap.window } ?: return lost()
        val around = surroundings(root)
        // Without exact bounds there are no coordinates and no picture, but elements still work.
        val space = ViewSpace(around?.window ?: box(root))
        val (rows, nodes) = elements(snap)
        val id = java.util.UUID.randomUUID().toString().take(8)
        val data = RemoteReport.view(target.label, id, space, rows, snap.text)
        if (request.actions.isNotEmpty()) data["done"] = done
        before?.let { RemoteReport.passed(passed, it, snap.observation) }?.takeIf { it.isNotEmpty() }?.let { data["passed"] = it }
        problem?.let { data["stopped"] = RemoteReport.stopped(done, it) }
        var image: String? = null
        if (request.screenshot) {
            image = if (around != null) picture(around, space, ::current) else null
            if (image == null) data["screenshot"] = if (Build.VERSION.SDK_INT < 30) "Needs Android 11 or newer." else "Not available now."
        }
        // Access may have ended while the picture was taken.
        if (current() == null) return lost()
        shown = Shown(id, client, target.key, snap.window, space, rows, nodes, snap.observation)
        reply(RemoteReply(data, image, done, problem))
        return "ok"
    }

    /** A picture of the app's window. Everything on top of it and every protected field is black. */
    private suspend fun picture(before: Surroundings, space: ViewSpace, current: () -> Node?): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val display = Screenshot.take(this) ?: return null
        try {
            // The screen may move while Android takes the picture, so hide what was protected before and after it.
            val after = current()?.let(::surroundings)?.takeIf { it.window == before.window } ?: return null
            return Screenshot.encode(display, space, before.above + before.secrets + after.above + after.secrets)
        } finally { display.recycle() }
    }

    /** Runs one action of an agent. Null when Android accepted it, else a code from [RemoteReport.problems]. */
    private suspend fun perform(action: RemoteAction, view: Shown, current: () -> Node?, read: (Node) -> Snapshot): String? {
        currentCoroutineContext().ensureActive()
        val root = current() ?: return "left_app"

        fun run(number: Int, can: String, block: (Node) -> String?): String? {
            val element = view.elements.getOrNull(number - 1) ?: return "no_such_element"
            if (can !in element.can) return "not_supported"
            val node = view.nodes[number - 1]
            if (root.windowId != view.window || !node.refresh() || !node.isEnabled || !node.isVisibleToUser ||
                node.packageName != active || node.windowId != view.window) return "changed"
            if (secret(node)) return "protected"
            // Lists reuse their rows, so the same node may mean something else now. A list itself is named by
            // its first items, which change with every scroll.
            if (can != "scroll" && named(node).let { if (it.detail.isEmpty()) it.label else "${it.label} ${it.detail}" } != element.name) return "changed"
            return block(node)
        }
        fun accepted(ok: Boolean) = if (ok) null else "rejected"

        suspend fun touch(x: Int, y: Int, toX: Int = x, toY: Int = y, millis: Long = 50): String? {
            if (root.windowId != view.window) return "changed"
            val around = surroundings(root) ?: return "unclear"
            if (around.window != view.space.box) return "changed"
            val from = view.space.toScreen(x, y) ?: return "outside"
            val to = view.space.toScreen(toX, toY) ?: return "outside"
            if (around.above.any { it.contains(from.first, from.second) }) return "covered"
            if (around.secrets.any { it.contains(from.first, from.second) }) return "protected"
            // The point must still show what the agent saw there. Games and pictures have no elements to compare.
            if (view.elements.under(from.first, from.second)?.name != elements(read(root)).first.under(from.first, from.second)?.name)
                return "changed"
            val path = android.graphics.Path().apply { moveTo(from.first, from.second); if (from != to) lineTo(to.first, to.second) }
            val gesture = android.accessibilityservice.GestureDescription.Builder()
                .addStroke(android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, millis)).build()
            val ok = suspendCancellableCoroutine<Boolean> { cont ->
                val sent = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(g: android.accessibilityservice.GestureDescription?) { if (cont.isActive) cont.resumeWith(Result.success(true)) }
                    override fun onCancelled(g: android.accessibilityservice.GestureDescription?) { if (cont.isActive) cont.resumeWith(Result.success(false)) }
                }, null)
                if (!sent && cont.isActive) cont.resumeWith(Result.success(false))
            }
            return if (ok) null else "rejected"
        }

        return when (action) {
            is RemoteAction.Tap -> run(action.element, "tap") { accepted(it.performAction(Node.ACTION_CLICK)) }
            is RemoteAction.TapAt -> touch(action.x, action.y)
            is RemoteAction.Swipe -> touch(action.x, action.y, action.toX, action.toY, 300)
            is RemoteAction.Type -> run(action.element, "type") { node ->
                if (action.submit) node.performAction(Node.ACTION_FOCUS)
                when {
                    !node.performAction(Node.ACTION_SET_TEXT, Bundle().apply {
                        putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, action.text) }) -> "rejected"
                    !action.submit || (Build.VERSION.SDK_INT >= 30 && node.refresh() &&
                        node.performAction(Node.AccessibilityAction.ACTION_IME_ENTER.id)) -> null
                    else -> "not_submitted"
                }
            }
            is RemoteAction.Scroll -> {
                val number = action.element ?: (view.elements.indexOfFirst { "scroll" in it.can } + 1)
                if (number == 0) "nothing_scrolls" else run(number, "scroll") {
                    accepted(it.performAction(if (action.down) Node.ACTION_SCROLL_FORWARD else Node.ACTION_SCROLL_BACKWARD)) }
            }
            RemoteAction.Back -> if (performGlobalAction(GLOBAL_ACTION_BACK)) null else "rejected"
            is RemoteAction.Wait -> { delay(action.seconds * 1000L); null }
        }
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
