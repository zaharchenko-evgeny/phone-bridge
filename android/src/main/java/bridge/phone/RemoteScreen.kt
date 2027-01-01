package bridge.phone

// What a connected agent may see and do in an app whose screen the owner shares with agents.
// No Android types here, so parsing, coordinates and the size limits run in unit tests.

/** A rectangle in screen pixels. Right and bottom are exclusive. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
}

sealed interface RemoteAction {
    data class Tap(val element: Int) : RemoteAction
    data class TapAt(val x: Int, val y: Int) : RemoteAction
    data class Type(val element: Int, val text: String, val submit: Boolean) : RemoteAction
    data class Scroll(val element: Int?, val down: Boolean) : RemoteAction
    data class Swipe(val x: Int, val y: Int, val toX: Int, val toY: Int) : RemoteAction
    data object Back : RemoteAction
    data class Wait(val seconds: Int) : RemoteAction
}

data class RemoteRequest(val app: String?, val view: String?, val actions: List<RemoteAction>, val screenshot: Boolean) {
    companion object {
        const val VIEW = "view_screen"
        const val ACT = "act_on_screen"
        val TOOLS = listOf(VIEW, ACT)
        const val MAX_ACTIONS = 10
        const val MAX_TEXT = 1000

        private fun int(value: Any?, range: IntRange = 0..10000): Int? {
            val number = (value as? Number)?.toDouble() ?: return null
            return if (number % 1.0 == 0.0 && number >= range.first && number <= range.last) number.toInt() else null
        }

        /** Null for anything that does not match the tool's schema exactly. */
        fun parse(tool: String, args: Map<String, Any?>): RemoteRequest? {
            val known = if (tool == VIEW) setOf("app", "screenshot") else setOf("app", "view", "actions", "screenshot")
            if (tool !in TOOLS || !known.containsAll(args.keys)) return null
            val app = args["app"]
            if (app != null && (app !is String || app.isBlank() || app.length > 160)) return null
            val shot = args["screenshot"] ?: (tool == VIEW)
            if (shot !is Boolean) return null
            if (tool == VIEW) return RemoteRequest(app?.trim(), null, emptyList(), shot)
            val view = args["view"] as? String ?: return null
            val rows = args["actions"] as? List<*> ?: return null
            if (app == null || rows.size !in 1..MAX_ACTIONS) return null
            return RemoteRequest(app.trim(), view, rows.map { action(it) ?: return null }, shot)
        }

        private fun action(row: Any?): RemoteAction? {
            val a = row as? Map<*, *> ?: return null
            fun only(vararg keys: String) = (keys.toSet() + "action").containsAll(a.keys)
            val element = int(a["element"], 1..999)
            return when (a["action"]) {
                "tap" -> if ("element" in a) { if (only("element")) element?.let(RemoteAction::Tap) else null }
                    else if (only("x", "y")) RemoteAction.TapAt(int(a["x"]) ?: return null, int(a["y"]) ?: return null) else null
                "type" -> {
                    val text = a["text"] as? String ?: return null
                    val submit = a["submit"] ?: false
                    if (!only("element", "text", "submit") || element == null || text.length > MAX_TEXT || submit !is Boolean ||
                        text.any { it.isISOControl() && it != '\n' }) null else RemoteAction.Type(element, text, submit)
                }
                "scroll" -> if (!only("element", "direction") || ("element" in a && element == null)) null else when (a["direction"]) {
                    "down" -> RemoteAction.Scroll(element, true)
                    "up" -> RemoteAction.Scroll(element, false)
                    else -> null
                }
                "swipe" -> if (!only("x", "y", "to_x", "to_y")) null else RemoteAction.Swipe(int(a["x"]) ?: return null,
                    int(a["y"]) ?: return null, int(a["to_x"]) ?: return null, int(a["to_y"]) ?: return null)
                "back" -> if (only()) RemoteAction.Back else null
                "wait" -> if (only("seconds")) int(a["seconds"], 1..5)?.let(RemoteAction::Wait) else null
                else -> null
            }
        }
    }
}

/**
 * Agents use the pixels of the picture they get. It shows the app's window [box], scaled down so that its
 * long side is at most [LONG_SIDE]. The same space is used without a screenshot.
 */
data class ViewSpace(val box: Box) {
    private val scale = minOf(1f, LONG_SIDE / maxOf(box.width, box.height, 1).toFloat())
    val factor get() = scale
    val width = maxOf(1, Math.round(box.width * scale))
    val height = maxOf(1, Math.round(box.height * scale))
    /** The middle of picture pixel [x],[y] on the screen, or null outside the window. */
    fun toScreen(x: Int, y: Int): Pair<Float, Float>? {
        if (x !in 0 until width || y !in 0 until height) return null
        val px = box.left + (x + 0.5f) / scale
        val py = box.top + (y + 0.5f) / scale
        return if (box.contains(px, py)) px to py else null
    }
    fun center(b: Box): List<Int> = listOf(
        (((b.left + b.right) / 2f - box.left) * scale).toInt().coerceIn(0, width - 1),
        (((b.top + b.bottom) / 2f - box.top) * scale).toInt().coerceIn(0, height - 1))
    companion object { const val LONG_SIDE = 1280 }
}

/** One thing on the screen that an agent can act on. [can] holds tap, type or scroll. */
data class ViewElement(val name: String, val kind: String, val on: Boolean, val can: List<String>, val box: Box)

/**
 * The smallest button or field under a point. Tells whether a coordinate still means what the agent saw there.
 * Lists are left out: they are named by their first items, which change with every scroll.
 */
fun List<ViewElement>.under(x: Float, y: Float): ViewElement? =
    filter { (it.can != listOf("scroll")) && it.box.contains(x, y) }.minByOrNull { it.box.width.toLong() * it.box.height }

object RemoteReport {
    /** Characters of names and texts in one answer. Keeps a frame inside the gateway's limit. */
    private const val NAMES = 5000
    private const val TEXTS = 3000
    private const val PASSED = 6000

    /** Fixed explanations. They never contain anything from the screen. */
    val problems = mapOf(
        "stale_view" to "This view is no longer valid. Use the new view below.",
        "no_such_element" to "The view has no element with this number.",
        "not_supported" to "This element does not support the action. See its 'can' list.",
        "changed" to "The screen changed here since the view. Nothing was touched by this action. Look at the new view.",
        "outside" to "The point is outside the app's window.",
        "unclear" to "The phone cannot tell what covers this point now. Use an element number.",
        "covered" to "Another window, such as the keyboard or a notification, covers this point.",
        "protected" to "This is a password or protected field. Only the owner can use it.",
        "nothing_scrolls" to "The view has no scrollable element. Try swipe.",
        "not_submitted" to "The text was entered, but this field has no submit action. Use the app's own button.",
        "rejected" to "Android or the app did not accept the action.",
        "left_app" to "The app is no longer in front, the phone is locked, or access ended. Nothing else ran."
    )

    fun view(app: String, id: String, space: ViewSpace, elements: List<ViewElement>, texts: List<String>): MutableMap<String, Any?> {
        var cut = false
        /** Lets items through until [room] is used up. Names and texts have their own room. */
        fun limit(room: Int): (Int) -> Boolean { var left = room; return { size -> (left >= size).also { if (it) left -= size else cut = true } } }
        val name = limit(NAMES)
        val text = limit(TEXTS)
        // Numbers follow the full list, so a shortened answer never renumbers anything.
        val rows = elements.withIndex().filter { (_, e) -> name(e.name.length + 40) }.map { (i, e) ->
            buildMap {
                put("n", i + 1)
                put("name", e.name)
                if (e.kind.isNotEmpty()) put("kind", e.kind)
                put("can", e.can)
                if (e.on) put("on", true)
                put("at", space.center(e.box))
            }
        }
        val shown = texts.filter { text(it.length + 4) }
        return linkedMapOf<String, Any?>("app" to app, "view" to id, "size" to listOf(space.width, space.height),
            "elements" to rows, "text" to shown).apply { if (cut) put("shortened", true) }
    }

    /** What scrolled by between two views: every new name and text once, in reading order. */
    fun passed(seen: List<Observation>, first: Observation, last: Observation): List<String> {
        fun words(o: Observation) = o.controls.map { it.fullName } + o.text
        val known = (words(first) + words(last)).toSet()
        var left = PASSED
        return seen.flatMap(::words).distinct().filter { it.isNotEmpty() && it !in known }
            .takeWhile { left -= it.length + 4; left >= 0 }
    }

    fun stopped(index: Int, code: String) = mapOf("action" to index + 1, "code" to code, "message" to problems.getValue(code))
}
