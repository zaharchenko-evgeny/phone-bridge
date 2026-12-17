package bridge.phone

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Text side of the Laya Android selector, with no Android types so that it runs in desktop checks.
// Laya reads a goal, the last actions and the actionable elements, and scores fixed options. It
// writes no text: the loop maps its choice back to one of the menu entries the phone built.

/**
 * The model's byte-fallback BPE tokenizer (tokenizer.json of mmBERT), read from the compact file that
 * model-lab/laya/export_bridge.py writes. Matches the Hugging Face fast tokenizer without special tokens.
 */
class LayaTokenizer(input: InputStream) {
    private val tokens: Array<String>
    private val vocab: HashMap<String, Int>
    private val mergeKeys: LongArray
    private val mergeValues: IntArray
    private val mergeResult: IntArray
    private val added: Map<Char, List<Pair<String, Int>>>
    private val bytes = IntArray(256)
    val cls: Int
    val sep: Int
    val mask: Int
    val pad: Int

    init {
        val data = DataInputStream(input.buffered(1 shl 16))
        val magic = ByteArray(8).also { data.readFully(it) }
        require(String(magic, Charsets.US_ASCII) == "LAYATOK1") { "tokenizer format" }
        val small = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        fun int(): Int { small.clear(); data.readFully(small.array(), 0, 4); return small.getInt(0) }
        fun short(): Int { small.clear(); data.readFully(small.array(), 0, 2); return small.getShort(0).toInt() and 0xffff }
        fun text(): String { val b = ByteArray(short()); data.readFully(b); return String(b, Charsets.UTF_8) }
        val count = int()
        tokens = Array(count) { text() }
        vocab = HashMap(count * 2)
        tokens.forEachIndexed { i, t -> vocab[t] = i }
        val merges = int()
        var capacity = Integer.highestOneBit(merges * 2) * 2
        mergeKeys = LongArray(capacity) { -1L }
        mergeValues = IntArray(capacity)
        mergeResult = IntArray(merges)
        val block = ByteArray(12 * 4096)
        var read = 0
        while (read < merges) {
            val n = minOf(4096, merges - read)
            data.readFully(block, 0, 12 * n)
            val buffer = ByteBuffer.wrap(block, 0, 12 * n).order(ByteOrder.LITTLE_ENDIAN)
            repeat(n) {
                val a = buffer.getInt(); val b = buffer.getInt(); val r = buffer.getInt()
                val rank = read + it
                mergeResult[rank] = r
                val key = key(a, b)
                var slot = slot(key)
                while (mergeKeys[slot] != -1L && mergeKeys[slot] != key) slot = (slot + 1) and (mergeKeys.size - 1)
                // The first listed merge of a pair has the highest priority.
                if (mergeKeys[slot] == -1L) { mergeKeys[slot] = key; mergeValues[slot] = rank }
            }
            read += n
        }
        capacity = int()
        added = (0 until capacity).map { val id = int(); text() to id }
            .filter { it.first.isNotEmpty() }.sortedByDescending { it.first.length }.groupBy { it.first[0] }
        cls = int(); sep = int(); mask = int(); pad = int()
        // The vocabulary has no <0x09>: a tab is its own token and never falls back to bytes.
        val unknown = vocab.getValue("<unk>")
        for (b in 0 until 256) bytes[b] = vocab["<0x%02X>".format(java.util.Locale.ROOT, b)] ?: unknown
    }

    private fun key(a: Int, b: Int) = (a.toLong() shl 32) or (b.toLong() and 0xffffffffL)
    private fun slot(key: Long) = ((key * -7046029254386353131L) ushr 40).toInt() and (mergeKeys.size - 1)
    private fun rank(a: Int, b: Int): Int {
        val key = key(a, b)
        var slot = slot(key)
        while (true) {
            val k = mergeKeys[slot]
            if (k == -1L) return Int.MAX_VALUE
            if (k == key) return mergeValues[slot]
            slot = (slot + 1) and (mergeKeys.size - 1)
        }
    }

    fun encode(text: String): List<Int> {
        val out = ArrayList<Int>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val match = added[text[i]]?.firstOrNull { text.startsWith(it.first, i) }
            if (match == null) { i++; continue }
            segment(text.substring(start, i), out)
            out.add(match.second)
            i += match.first.length
            start = i
        }
        segment(text.substring(start), out)
        return out
    }

    // Replace normalizer, then Metaspace(prepend always, split): each piece starts at a ▁.
    private fun segment(raw: String, out: MutableList<Int>) {
        if (raw.isEmpty()) return
        var text = raw.replace(' ', '▁')
        if (!text.startsWith('▁')) text = "▁$text"
        var from = 0
        for (j in 1..text.length) {
            if (j == text.length || text[j] == '▁') {
                word(text.substring(from, j), out)
                from = j
            }
        }
    }

    private fun word(word: String, out: MutableList<Int>) {
        vocab[word]?.let { out.add(it); return }
        val symbols = ArrayList<Int>()
        var i = 0
        while (i < word.length) {
            val n = Character.charCount(word.codePointAt(i))
            val ch = word.substring(i, i + n)
            val id = vocab[ch]
            if (id != null) symbols.add(id) else ch.toByteArray(Charsets.UTF_8).forEach { symbols.add(bytes[it.toInt() and 0xff]) }
            i += n
        }
        while (symbols.size > 1) {
            var best = Int.MAX_VALUE
            var at = -1
            for (j in 0 until symbols.size - 1) {
                val r = rank(symbols[j], symbols[j + 1])
                if (r < best) { best = r; at = j }
            }
            if (at < 0) break
            symbols[at] = mergeResult[best]
            symbols.removeAt(at + 1)
        }
        out.addAll(symbols)
    }
}

/** One element Laya can target, rendered like the reference option_label, and the menu entries it stands for. */
data class LayaCandidate(val label: String, val entries: List<Int>)

data class LayaRow(val ids: IntArray, val markers: IntArray, val qtype: Int)

/** Probabilities over the operations and over the candidates, both in option order. */
data class LayaScores(val operations: Map<String, Double>, val targets: List<Double>)

object LayaInput {
    // Operation definitions and questions from Byun11/laya-android, src/serialization.py.
    val OPERATIONS = linkedMapOf(
        "CLICK" to "tap a UI element", "LONG_PRESS" to "long-press a UI element",
        "SCROLL_UP" to "scroll up", "SCROLL_DOWN" to "scroll down", "SCROLL_LEFT" to "scroll left",
        "SCROLL_RIGHT" to "scroll right", "OPEN_APP" to "launch an app by name",
        "INPUT_TEXT" to "type text into the focused field", "BACK" to "press the system back button",
        "HOME" to "go to the home screen", "WAIT" to "wait for the screen to update",
        "DONE" to "the goal is complete; stop")
    const val Q_OPERATION = "Which operation should be performed next?"
    const val Q_TARGET = "Which UI element should be targeted?"
    private const val MAX_LEN = 3072
    private const val HEAD_MAX_LEN = 1536
    /** Temperature of choice questions in the checkpoint's rl_agent_config.json. */
    const val CHOICE_TEMPERATURE = 1.1609286069869995

    /** Python json.dumps(value, ensure_ascii=False) for strings, lists and string maps. */
    fun json(value: Any?): String = buildString { write(value) }
    private fun StringBuilder.write(value: Any?) {
        when (value) {
            is String -> {
                append('"')
                for (c in value) when (c) {
                    '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r")
                    '\t' -> append("\\t"); '\b' -> append("\\b"); '\u000c' -> append("\\f")
                    else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
                }
                append('"')
            }
            is Map<*, *> -> {
                append('{')
                value.entries.forEachIndexed { i, (k, v) -> if (i > 0) append(", "); write(k as String); append(": "); write(v) }
                append('}')
            }
            is List<*> -> { append('['); value.forEachIndexed { i, v -> if (i > 0) append(", "); write(v) }; append(']') }
            else -> error("unsupported")
        }
    }

    fun state(goal: String, history: List<String>, candidates: List<String>) = json(linkedMapOf(
        "goal" to goal, "history" to history, "ui" to candidates.mapIndexed { i, c -> "[$i] $c" }))

    /** The token rows of the operation and target questions for one screen, as laya.common.build_sequence makes them. */
    fun rows(tok: LayaTokenizer, goal: String, history: List<String>, candidates: List<String>): List<LayaRow> {
        val state = tok.encode(state(goal, history, candidates).replace("<mask>", " "))
        val operations = OPERATIONS.map { (k, v) -> "$k: $v" }
        val targets = candidates.mapIndexed { i, c -> "$i: $c" }
        return listOf(row(tok, Q_OPERATION, operations, state), row(tok, Q_TARGET, targets, state))
    }

    private fun row(tok: LayaTokenizer, instructions: String, options: List<String>, state: List<Int>): LayaRow {
        var head = tok.encode("choice question: " + instructions.replace("<mask>", " "))
        var opts = options.map { listOf(tok.mask) + tok.encode(" " + it.replace("<mask>", " ")).take(48) }
        var budget = HEAD_MAX_LEN - opts.sumOf { it.size }
        if (budget < 16) {
            val per = maxOf(4, (HEAD_MAX_LEN - 16) / maxOf(1, opts.size))
            opts = opts.map { it.take(per) }
            budget = HEAD_MAX_LEN - opts.sumOf { it.size }
        }
        head = head.take(maxOf(8, budget))
        val ids = ArrayList<Int>()
        ids.add(tok.cls); ids.addAll(head); ids.add(tok.sep)
        val markers = ArrayList<Int>()
        for (o in opts) { markers.add(ids.size); ids.addAll(o) }
        ids.add(tok.sep)
        val room = maxOf(0, MAX_LEN - ids.size - 1)
        ids.addAll(state.take(room)); ids.add(tok.sep)
        val kept = ids.take(MAX_LEN)
        return LayaRow(kept.toIntArray(), markers.filter { it < MAX_LEN }.toIntArray(), 0)
    }

    fun probabilities(logits: FloatArray): List<Double> {
        val z = logits.map { it / CHOICE_TEMPERATURE }
        val max = z.max()
        val e = z.map { Math.exp(it - max) }
        val sum = e.sum()
        return e.map { it / sum }
    }

    private val toggles = Regex("switch|checkbox|toggle|radio", RegexOption.IGNORE_CASE)

    /**
     * Candidates in menu order, rendered as "<label> (<class>) <flags>". A field with several requester
     * literals is one element, and so is a container that scrolls both ways. System Back is an operation.
     */
    fun candidates(controls: List<Control>): List<LayaCandidate> {
        val out = mutableListOf<LayaCandidate>()
        var i = 0
        while (i < controls.size) {
            val c = controls[i]
            if (c.op == Operation.BACK) { i++; continue }
            val same = mutableListOf(i)
            val scroll = c.op == Operation.FORWARD || c.op == Operation.BACKWARD
            while (i + same.size < controls.size) {
                val n = controls[i + same.size]
                val joins = n.label == c.label && n.kind == c.kind &&
                    ((c.op == Operation.TYPE && n.op == Operation.TYPE) || (scroll && (n.op == Operation.FORWARD || n.op == Operation.BACKWARD)))
                if (!joins) break
                same.add(i + same.size)
            }
            val kind = c.kind.ifEmpty { when (c.op) { Operation.TYPE -> "EditText"; Operation.TAP -> "Button"; else -> "View" } }
            val flags = listOfNotNull(
                "edit".takeIf { c.op == Operation.TYPE }, "scroll".takeIf { scroll },
                // Reference flags: on is the checked state, selected is selection, such as the current tab.
                (if (c.checked || toggles.containsMatchIn(kind)) "on" else "selected").takeIf { c.selected })
            out.add(LayaCandidate((listOf(c.fullName.take(40).ifEmpty { "-" }, "($kind)") + flags).joinToString(" "), same))
            i += same.size
        }
        return out
    }

    /**
     * A search request is complete when the requester's typed text shows up in new results. Laya does not
     * mark a search as done, so this mirrors the rule the text verifier applies to cited evidence.
     */
    fun searched(goal: String, now: Observation, start: Observation, steps: List<Step>): Boolean {
        if (!LoopPrompts.searchGoal(goal) || LoopPrompts.wantsDetails(goal)) return false
        val typed = steps.lastOrNull { it.control.op == Operation.TYPE }?.control?.text ?: return false
        val before = (start.text + start.controls.map { it.label }).toSet()
        val fresh = (now.text + now.controls.filter { it.op == Operation.TAP }.map { it.label }).filter { it !in before }
        return fresh.any { it.contains(typed, true) }
    }

    /**
     * The option Laya chose became selected or on, such as Satellite in a map type sheet or a switch. Laya picked
     * that element for the goal, in any language, and the screen confirms the choice took effect. The loop has
     * already rejected screens that still offer the goal's own verb, such as Start after opening the Stopwatch tab.
     */
    fun selectedByLastStep(now: Observation, steps: List<Step>): Boolean {
        val last = steps.lastOrNull()?.control?.takeIf { it.op == Operation.TAP && !it.selected } ?: return false
        return now.controls.any { it.op == Operation.TAP && it.selected && it.label == last.label && it.kind == last.kind }
    }

    /** A step as the reference history writes it: CLICK <label>, INPUT_TEXT "<text>", SCROLL_DOWN … */
    fun history(control: Control) = when (control.op) {
        Operation.TAP -> "CLICK " + control.fullName
        Operation.TYPE -> "INPUT_TEXT \"${control.text}\""
        Operation.FORWARD -> "SCROLL_DOWN"
        Operation.BACKWARD -> "SCROLL_UP"
        Operation.BACK -> "BACK"
    }
}

/** Runs the policy graph. The Android app and the desktop check each provide one. */
interface LayaRuntime {
    suspend fun available(): Boolean
    suspend fun <T> session(block: suspend () -> T): T = block()
    /** Option logits for each row, unpadded. */
    suspend fun logits(rows: List<LayaRow>): List<FloatArray>
    val tokenizer: LayaTokenizer
}

/**
 * Laya Android as a screen driver. It has no plan and no free-text check: its DONE operation is the
 * completion signal, and the loop's own deterministic checks still apply on top.
 */
class LayaDriver(
    private val runtime: LayaRuntime,
    private val app: String,
    private val rows: (String, List<String>, List<String>) -> List<LayaRow> = { g, h, c -> LayaInput.rows(runtime.tokenizer, g, h, c) }
) : Driver {
    private var cached: Pair<Key, LayaScores>? = null
    private data class Key(val goal: String, val history: List<String>, val candidates: List<String>)
    // The reference model saw a median of 15 and a 99th percentile of 65 elements per screen.
    override val limit = 48
    var calls = 0
        private set
    var millis = 0L
        private set

    override suspend fun <T> session(block: suspend () -> T): T = runtime.session(block)

    override suspend fun plan(request: String, o: Observation) = request to emptyList<String>()

    private fun history(steps: List<Step>): List<String> {
        val done = steps.map { LayaInput.history(it.control) }
        // Reference episodes start by opening the app, as the compare probe did.
        return (listOf("OPEN_APP $app") + done).takeLast(3)
    }

    private suspend fun scores(goal: String, steps: List<Step>, candidates: List<LayaCandidate>): LayaScores {
        val key = Key(goal, history(steps), candidates.map { it.label })
        cached?.takeIf { it.first == key }?.let { return it.second }
        val started = System.nanoTime()
        val logits = runtime.logits(rows(key.goal, key.history, key.candidates))
        millis += (System.nanoTime() - started) / 1_000_000
        calls++
        val ops = LayaInput.probabilities(logits[0])
        val scores = LayaScores(LayaInput.OPERATIONS.keys.zip(ops).toMap(),
            if (candidates.isEmpty()) emptyList() else LayaInput.probabilities(logits[1]))
        cached = key to scores
        return scores
    }

    override suspend fun next(goal: String, plan: List<String>, steps: List<Step>, o: Observation, note: String?,
                              doneRejected: Boolean): Decision {
        val candidates = LayaInput.candidates(o.controls)
        if (candidates.isEmpty() && o.controls.none { it.op == Operation.BACK }) return Decision.GiveUp
        val s = scores(goal, steps, candidates)
        if (!doneRejected && (s.operations["DONE"] ?: 0.0) >= DONE_THRESHOLD && open(goal, o) == null && shown(goal, o))
            return Decision.Reached
        // A selected tab or a switch that is already on is where the task is, not a step. An action that
        // changed nothing is not repeated, because the same input gives the same choice.
        // All actions that changed nothing since the screen last changed are out, or Laya cycles among them.
        val stale = steps.takeLastWhile { it.effect == AgentLoop.NO_CHANGE || it.effect == AgentLoop.FAILED_ACTION }
            .map { it.control }.toSet()
        // Tapping A, then B, then A again undoes the last tap, such as Start and Pause on a stopwatch or two
        // items that open each other. The element tapped two steps ago does not compete right after another tap.
        val undo = steps.takeLast(2).takeIf { it.size == 2 && it.all { s -> s.control.op == Operation.TAP } &&
            !same(it[0].control, it[1].control) }?.first()?.control
        // Actions the phone would refuse for this goal, such as navigation during a place lookup, never compete.
        val looped = tried[o.signature].orEmpty()
        fun usable(i: Int) = o.controls[i].let { c -> c !in stale && c !in looped && !(c.op == Operation.TAP && c.selected) &&
            !(undo != null && same(c, undo)) && LoopPrompts.actionAllowed(goal, c) }
        fun entries(op: Operation) = candidates.indices.filter { c -> candidates[c].entries.any { o.controls[it].op == op && usable(it) } }
        // Only operations this screen can carry out compete. Opening apps, Home and long presses are outside a task.
        val usable = buildMap<String, List<Int>> {
            entries(Operation.TAP).takeIf { it.isNotEmpty() }?.let { put("CLICK", it) }
            entries(Operation.TYPE).takeIf { it.isNotEmpty() }?.let { put("INPUT_TEXT", it) }
            entries(Operation.FORWARD).takeIf { it.isNotEmpty() }?.let { put("SCROLL_DOWN", it) }
            entries(Operation.BACKWARD).takeIf { it.isNotEmpty() }?.let { put("SCROLL_UP", it) }
        }
        val back = o.controls.indexOfFirst { it.op == Operation.BACK }.takeIf { it >= 0 && usable(it) } ?: -1
        val options = s.operations.filterKeys { it in usable || (it == "BACK" && back >= 0) }
        val op = options.maxByOrNull { it.value }?.key ?: return Decision.GiveUp
        if (op == "BACK") return Decision.Choose(back + 1).also { remember(o, back) }
        val wanted = when (op) {
            "CLICK" -> Operation.TAP; "INPUT_TEXT" -> Operation.TYPE
            "SCROLL_DOWN" -> Operation.FORWARD; else -> Operation.BACKWARD
        }
        val target = usable.getValue(op).maxBy { s.targets[it] }
        // A field with several literals: type the first one not typed yet.
        val typed = steps.mapNotNull { it.control.text.takeIf { _ -> it.control.op == Operation.TYPE } }.toSet()
        val entry = candidates[target].entries.filter { o.controls[it].op == wanted && usable(it) }
            .let { e -> e.firstOrNull { o.controls[it].text !in typed } ?: e.first() }
        remember(o, entry)
        return Decision.Choose(entry + 1)
    }

    private fun remember(o: Observation, index: Int) { tried.getOrPut(o.signature) { mutableSetOf() }.add(o.controls[index]) }

    private fun same(a: Control, b: Control) = a.op == b.op && a.label == b.label && a.kind == b.kind

    private val cyrillic = Regex("\\p{IsCyrillic}")
    private val filler = setOf("the", "a", "an", "to", "of", "in", "on", "for", "and", "my", "show", "open", "turn", "switch",
        "start", "go", "find", "view", "screen", "page", "settings", "app", "please", "new")

    /**
     * Laya's DONE probability also counts only when a word of the goal is on the screen, such as Downloads for
     * "open the Downloads folder". It reached 0.51 on the Wallpaper page for "show the Android version". A goal in
     * another script than the screen, such as Russian on an English phone, has no words to find and is exempt.
     */
    private fun shown(goal: String, o: Observation): Boolean {
        val screen = o.text + o.controls.map { it.fullName }
        if (cyrillic.containsMatchIn(goal) != screen.any { cyrillic.containsMatchIn(it) }) return true
        val g = goal.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 3 && it !in filler }
        if (g.isEmpty()) return true
        val w = screen.flatMap { it.lowercase().split(Regex("[^\\p{L}\\p{N}]+")) }.toSet()
        return g.any { it in w || (it.length > 4 && w.any { x -> x.startsWith(it.dropLast(1)) }) }
    }

    /** Something the goal names is still to do here: an offered row it names, or a switch it turns on that is off. */
    private fun open(goal: String, o: Observation) = LoopPrompts.named(goal, o).firstOrNull() ?: LoopPrompts.switchOff(goal, o)

    // What was chosen on each screen. The same choice on the same screen again is a loop, such as Today,
    // December and Month in turn in a calendar, so it does not compete.
    private val tried = mutableMapOf<String, MutableSet<Control>>()

    override suspend fun verify(request: String, o: Observation, start: Observation, steps: List<Step>,
                                progress: (Progress) -> Unit): Boolean {
        val s = scores(request, steps, LayaInput.candidates(o.controls))
        val p = s.operations["DONE"] ?: 0.0
        // A details page is checked on its own terms: detail actions and the requested name on screen.
        if (LoopPrompts.wantsDetails(request)) return LoopPrompts.detailsShown(request, o, start).also {
            progress(Progress.Verdict("details page", it))
        }
        // A row the goal names is still offered, such as Dark theme on the Display page: not done yet, however
        // sure Laya is. A row named "Display Dark theme, font size" looks finished to it.
        val done = (p >= DONE_THRESHOLD && open(request, o) == null && shown(request, o)) || LoopPrompts.reached(request, o, start) != null ||
            (p >= SELECTED_FLOOR && LayaInput.selectedByLastStep(o, steps)) || LayaInput.searched(request, o, start, steps)
        progress(Progress.Verdict("Laya DONE %.2f".format(java.util.Locale.ROOT, p), done))
        return done
    }

    companion object {
        /**
         * Laya rarely ranks DONE first. Its probability was 0.26–0.88 on finished synthetic screens and up to
         * 0.25 on unfinished ones, but 0.45 on an unrelated Settings page for "show the Android version" on the
         * emulator, so it counts only from 0.5; named selections and search results cover the rest
         * (docs/feasibility.md, Laya Android).
         */
        const val DONE_THRESHOLD = 0.5
        /**
         * A chosen option that became selected also needs a little DONE probability: 0.10–0.15 after the
         * Satellite and Timer choices, 0.01 after the Clock tab for an unrelated goal (synthetic screens).
         */
        const val SELECTED_FLOOR = 0.05
    }
}
