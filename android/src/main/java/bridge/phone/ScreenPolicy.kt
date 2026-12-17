package bridge.phone

data class ScreenTarget(val key: String, val label: String)
data class ScreenTask(val target: ScreenTarget, val request: String)
enum class Operation { TAP, FORWARD, BACKWARD, TYPE, BACK }
// text is set only for TYPE and always comes from the requester, never from the screen or the model.
// kind is the short view class, such as Button or Switch. Laya reads it; the text prompts do not.
// selected means on in any way (selected tab or checked switch); checked is only the checkable state.
// detail is the rest of a row's child texts after its title, such as "100%" after Battery. Laya reads it
// as part of the name, as in training; the text prompts and the goal checks use the title alone.
data class Control(val op: Operation, val label: String, val selected: Boolean = false, val text: String? = null,
                   val kind: String = "", val checked: Boolean = false, val detail: String = "",
                   val checkable: Boolean = false) {
    val fullName: String get() = if (detail.isEmpty()) label else "$label $detail"
}

/**
 * Names for screen elements, the way Laya Android saw them in training: an element's own text, description
 * or hint, else the texts of its descendants. Like DroidRun, an element with no text falls back to its
 * resource id, made readable: com.app:id/layers_fab_button becomes "layers button".
 */
object ElementName {
    const val LIMIT = 60
    private val split = Regex("""[_\-.\s]+|(?<=[a-z])(?=[A-Z])|(?<=[A-Za-z])(?=\d)""")
    // Words that only say how a view is built, not what it does.
    private val noise = setOf("id", "iv", "tv", "img", "image", "view", "layout", "container", "wrapper", "root",
        "holder", "frame", "content", "item", "widget", "fab", "ll", "rl", "cl", "vg", "group", "cell")
    private val words = mapOf("btn" to "button", "ic" to "icon", "nav" to "navigation", "pref" to "setting",
        "prefs" to "settings", "msg" to "message", "del" to "delete", "fav" to "favorite", "img" to "image")

    fun fromId(id: String?): String {
        val name = id?.substringAfterLast(":id/")?.substringAfterLast('/')?.trim().orEmpty()
        val parts = name.split(split).map { it.lowercase() }.filter { it.isNotEmpty() && !it.all(Char::isDigit) }
        // Obfuscated ids such as "a0b" or "x" carry no meaning.
        if (parts.isEmpty() || parts.all { it.length <= 2 && it !in words }) return ""
        val kept = parts.mapNotNull { words[it] ?: it.takeIf { w -> w !in noise } }.distinct()
        return kept.joinToString(" ").take(LIMIT)
    }

    /** The first text names a row; the others, joined, are its detail. */
    fun split(parts: List<String>): Pair<String, String> {
        val all = join(parts)
        val title = parts.firstOrNull()?.let { join(listOf(it)) }.orEmpty()
        return title to all.removePrefix(title).trim()
    }

    /** Joins descendant texts in reading order, up to [LIMIT] characters, as the reference extractor does. */
    fun join(parts: List<String>): String {
        val out = StringBuilder()
        for (p in parts) {
            val t = p.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")
            if (t.isEmpty() || out.split(' ').containsAll(t.split(' '))) continue
            if (out.isNotEmpty()) out.append(' ')
            out.append(t)
            if (out.length >= LIMIT) break
        }
        return out.toString().take(LIMIT).trim()
    }
}

object ScreenPolicy {
    private val prefix = Regex("""^(?:in|в приложении|в)\s+""", RegexOption.IGNORE_CASE)
    fun targeted(text: String) = prefix.containsMatchIn(text.trim())
    fun parse(text: String, apps: List<ScreenTarget>): ScreenTask? {
        val raw = text.trim()
        if (!targeted(raw) || raw.length > 320 || raw.any(Char::isISOControl)) return null
        val body = raw.replaceFirst(prefix, "")
        val app = apps.singleOrNull { target ->
            target.label.isNotBlank() && body.startsWith(target.label, true) &&
                body.getOrNull(target.label.length) in listOf(' ', ',', ':')
        } ?: return null
        val request = body.drop(app.label.length).trimStart(' ', ',', ':')
        return if (request.isBlank()) null else ScreenTask(app, request)
    }

    // A small model may keep acting after success. Give each requested step one action.
    fun steps(request: String): List<String> {
        val parts = request.split(Regex("""(?:,?\s+)(?:and then|then|затем|потом)\s+""",RegexOption.IGNORE_CASE))
        if (parts.size > 6 || parts.any { it.isBlank() || it.count { c -> c in "\"«»" } % 2 != 0 }) return emptyList()
        return parts
    }

    // Only the requester supplies input. The model cannot copy text between fields.
    fun literal(request: String): String? {
        val quoted = Regex("""["«]([^"»]+)["»]""").findAll(request).toList()
        val value = if (quoted.isNotEmpty()) quoted.singleOrNull()?.groupValues?.get(1)
            else Regex("""^(?:search for|find|type|enter|найди|введи) (.+)$""", RegexOption.IGNORE_CASE)
                .matchEntire(request)?.groupValues?.get(1)
        return value?.takeIf { it.isNotBlank() && it.length <= 160 && it.none(Char::isISOControl) }
    }

    // Every literal the requester supplied for the whole goal. Quoted values win over the
    // unquoted "type X" form. The model can pick among them but never compose new text.
    fun literals(goal: String): List<String> {
        if (goal.count { it in "\"«»" } % 2 != 0) return emptyList()
        val quoted = Regex("""["«]([^"»]+)["»]""").findAll(goal).map { it.groupValues[1] }.toList()
        val values = quoted.ifEmpty {
            goal.split(Regex("""(?:,?\s+)(?:and then|then|and|затем|потом|и)\s+""", RegexOption.IGNORE_CASE))
                .mapNotNull { literal(it.trim().trimEnd('.', '!')) }
        }
        return values.filter { it.isNotBlank() && it.length <= 160 && it.none(Char::isISOControl) }.distinct().take(3)
    }

    fun direct(request: String, menu: List<Control>): Int? {
        val command = request.trimEnd('.', '!').lowercase()
        val tap = Regex("""^(?:tap|open|select|нажми|открой) (.+)$""").matchEntire(command)?.groupValues?.get(1)
        return menu.indices.singleOrNull { i ->
            when (menu[i].op) {
                Operation.TAP -> tap == menu[i].label.lowercase()
                Operation.FORWARD -> command in listOf("scroll down", "прокрути вниз")
                Operation.BACKWARD -> command in listOf("scroll up", "прокрути вверх")
                Operation.TYPE -> command.startsWith("type ") || command.startsWith("введи ")
                Operation.BACK -> command in listOf("go back", "назад")
            }
        }?.plus(1)
    }

    fun permitted(target: ScreenTarget, active: String, unlocked: Boolean, live: Boolean,
                  until: Long, now: Long, approved: Boolean, grant: Set<String>?): Boolean =
        unlocked && live && now < until && active == target.key && approved &&
            (grant == null || active in grant)

    fun stable(number: Int, before: List<Control>, after: List<Control>): Boolean {
        val selected = before.getOrNull(number-1) ?: return false
        return after.getOrNull(number-1) == selected && after.count { it == selected } == 1
    }

    fun choose(menu: List<Control>, calls: List<Proposal>): Int? {
        val call = calls.singleOrNull() ?: return null
        if (call.name != "choose_control" || call.args.keys != setOf("number")) return null
        val number = (call.args["number"] as? Number)?.toDouble() ?: return null
        if (number !in 0.0..menu.size.toDouble() || number % 1.0 != 0.0) return null
        return number.toInt().takeIf { n -> n == 0 || menu.count { it == menu[n-1] } == 1 }
    }
}
