package bridge.phone

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor

// Scenarios: a short list of tool calls written in JSON or YAML (JSON is valid YAML).
// The whole document is validated before the first step runs, every step reports a status,
// and errors carry a stable code, a readable message and the path of the offending field.
//
// steps:
//   - id: timer
//     tool: call_intent
//     args: { intent: com.android.deskclock/set_timer, args: { minutes: 5 } }
//   - tool: screen_task
//     args: { app: Clock, goal: start the stopwatch }
//     on_error: continue

data class ScenarioStep(val index: Int, val id: String, val tool: String, val args: Map<String, Any?>, val continueOnError: Boolean)
data class Scenario(val name: String?, val steps: List<ScenarioStep>)

data class ToolResult(val ok: Boolean, val data: Map<String, Any?> = emptyMap(), val problem: Problem? = null) {
    companion object {
        fun fail(code: String, message: String) = ToolResult(false, problem = Problem(code, message))
    }
}

interface ScenarioTools {
    suspend fun run(tool: String, args: Map<String, Any?>): ToolResult
}

internal fun scenarioScreenResult(signal: String, loop: LoopResult?, attempted: Int): ToolResult {
    val receipt = when (signal) {
        "start_failed" -> TaskReceipt("unavailable", "dispatch_failed")
        "cancelled" -> TaskReceipt("cancelled", "cancelled", attempted)
        else -> TaskReceipt.screen(signal, loop, attempted)
    }
    // Keep diagnostic counts and codes. Plans, labels, typed text and effects belong on the device.
    val verified = receipt.status == "completed" && receipt.reason == "verified"
    val result = mapOf("status" to if (verified) "done_verified" else receipt.status,
        "steps" to receipt.steps, "reason" to receipt.reason, "goal_achieved" to true.takeIf { verified })
    val problem = when (receipt.status) {
        "completed" -> null
        "timed_out" -> Problem("timeout", "The deadline passed during the screen task")
        "denied" -> Problem("stopped", "Screen task stopped because access, lock or foreground context changed")
        "cancelled" -> Problem("cancelled", "The screen task was cancelled")
        "unavailable" -> if (receipt.reason == "dispatch_failed")
            Problem("dispatch_failed", "The screen task could not start or another screen task is active")
            else Problem("screen_unavailable", "The screen or local model was unavailable")
        else -> Problem("not_done", "The goal was not reached or could not be confirmed on screen")
    }
    return ToolResult(problem == null, result, problem)
}

object Scenarios {
    const val MAX_STEPS = 12
    const val MAX_CHARS = 8000
    private val idPattern = Regex("[A-Za-z0-9_-]{1,32}")
    private val fieldPattern = Regex("[A-Za-z_][A-Za-z0-9_]{0,31}")

    private class Spec(val required: Map<String, String>, val optional: Map<String, String> = emptyMap())
    // Argument types per tool: "string", "int", "object".
    private val tools = mapOf(
        "device_status" to Spec(emptyMap()),
        "list_intents" to Spec(emptyMap(), mapOf("app" to "string")),
        "call_intent" to Spec(mapOf("intent" to "string"), mapOf("args" to "object")),
        "screen_task" to Spec(mapOf("app" to "string", "goal" to "string")),
        "local_task" to Spec(mapOf("text" to "string")),
        "wait" to Spec(mapOf("seconds" to "int")),
    )
    val toolNames get() = tools.keys

    private fun yaml() = Yaml(SafeConstructor(LoaderOptions().apply {
        maxAliasesForCollections = 5
        isAllowDuplicateKeys = false
        codePointLimit = MAX_CHARS
        nestingDepthLimit = 8
    }))

    /** Parse and validate. Returns the scenario or every problem found, so the author can fix them at once. */
    fun parse(text: String): Pair<Scenario?, List<Problem>> {
        if (text.length > MAX_CHARS) return null to listOf(Problem("too_large", "Scenario is longer than $MAX_CHARS characters"))
        val doc = try { yaml().load<Any?>(text) } catch (_: Exception) {
            return null to listOf(Problem("parse_error", "Invalid JSON or YAML"))
        }
        val problems = mutableListOf<Problem>()
        val root = doc as? Map<*, *> ?: return null to listOf(Problem("bad_scenario", "Top level must be an object with a 'steps' list"))
        root.keys.filter { it !in setOf("name", "steps") }.forEach {
            problems.add(Problem("bad_scenario", "Unknown top-level field. Use name or steps", field(it)))
        }
        val name = (root["name"] as? String)?.takeIf { it.length <= 64 && it.none(Char::isISOControl) }
        if ("name" in root && name == null) problems.add(Problem("bad_scenario", "'name' must be text up to 64 characters", "name"))
        val raw = root["steps"] as? List<*>
        if (raw == null || raw.isEmpty() || raw.size > MAX_STEPS) {
            problems.add(Problem("bad_scenario", "'steps' must be a list of 1 to $MAX_STEPS steps", "steps"))
            return null to problems
        }
        val ids = mutableSetOf<String>()
        val steps = raw.mapIndexedNotNull { i, item ->
            val at = "steps[$i]"
            val step = item as? Map<*, *> ?: run { problems.add(Problem("bad_step", "Each step must be an object with 'tool'", at)); return@mapIndexedNotNull null }
            step.keys.filter { it !in setOf("id", "tool", "args", "on_error") }
                .forEach { problems.add(Problem("bad_step", "Unknown step field. Use id, tool, args or on_error", field(it, at))) }
            val tool = step["tool"] as? String
            val spec = tools[tool]
            if (spec == null) {
                problems.add(Problem("unknown_tool", "Unknown tool. Available tools are ${tools.keys.joinToString()}", "$at.tool"))
                return@mapIndexedNotNull null
            }
            val id = if ("id" in step) step["id"] as? String else "step${i + 1}"
            if (id == null || !idPattern.matches(id) || !ids.add(id))
                problems.add(Problem("bad_step", "'id' must be unique, 1 to 32 letters, digits, _ or -", "$at.id"))
            val onError = if ("on_error" in step) step["on_error"] else "stop"
            if (onError !in setOf("stop", "continue")) problems.add(Problem("bad_step", "'on_error' must be stop or continue", "$at.on_error"))
            val args = when (val a = step["args"]) {
                null -> if ("args" !in step) emptyMap() else {
                    problems.add(Problem("bad_args", "'args' must be an object", "$at.args"))
                    return@mapIndexedNotNull null
                }
                is Map<*, *> -> stringFields(a) ?: run {
                    problems.add(Problem("bad_args", "'args' keys must be text", "$at.args"))
                    return@mapIndexedNotNull null
                }
                else -> { problems.add(Problem("bad_args", "'args' must be an object", "$at.args")); return@mapIndexedNotNull null }
            }
            checkArgs(tool!!, spec, args, "$at.args", problems)
            ScenarioStep(i, id.orEmpty(), tool, args, onError == "continue")
        }
        return if (problems.isEmpty()) Scenario(name, steps) to emptyList() else null to problems
    }

    private fun field(key: Any?, parent: String? = null): String? =
        (key as? String)?.takeIf(fieldPattern::matches)?.let { if (parent == null) it else "$parent.$it" } ?: parent

    private fun stringFields(fields: Map<*, *>): Map<String, Any?>? {
        if (fields.keys.any { it !is String }) return null
        @Suppress("UNCHECKED_CAST")
        return fields as Map<String, Any?>
    }

    private fun checkArgs(tool: String, spec: Spec, args: Map<String, Any?>, at: String, problems: MutableList<Problem>) {
        val allowed = spec.required + spec.optional
        args.keys.filter { it !in allowed }.forEach {
            problems.add(Problem("bad_args", "Unknown argument for $tool. Allowed arguments are ${allowed.keys.ifEmpty { setOf("none") }.joinToString()}", field(it, at)))
        }
        spec.required.keys.filter { it !in args }.forEach {
            problems.add(Problem("bad_args", "Missing required argument '$it' for $tool", "$at.$it"))
        }
        for ((key, type) in allowed) {
            if (key !in args) continue
            val v = args[key]
            val ok = when (type) {
                "string" -> v is String && v.isNotBlank() && v.length <= 300 && v.none { it.isISOControl() }
                "int" -> v is Number && v.toDouble() % 1.0 == 0.0
                else -> v is Map<*, *>
            }
            if (!ok) problems.add(Problem("bad_args", "'$key' must be ${if (type == "object") "an object" else if (type == "int") "a whole number" else "text up to 300 characters"}", "$at.$key"))
        }
        if (tool == "wait") (args["seconds"] as? Number)?.toDouble()?.takeIf { it !in 1.0..10.0 }?.let {
            problems.add(Problem("bad_args", "'seconds' must be from 1 to 10", "$at.seconds"))
        }
        if (tool == "call_intent") (args["intent"] as? String)?.let { id ->
            val parsed = IntentKinds.split(id)
            if (parsed == null) problems.add(Problem("bad_args", "'intent' must be an id from list_intents, such as com.android.deskclock/set_timer", "$at.intent"))
            else {
                val raw = args["args"] as? Map<*, *> ?: emptyMap<Any?, Any?>()
                val inner = stringFields(raw)
                if (inner == null) {
                    problems.add(Problem("bad_args", "Intent argument keys must be text", "$at.args"))
                } else if (parsed.kind.kind != IntentKinds.RAW && inner.keys.any { key -> parsed.kind.params.none { it.name == key } }) {
                    problems.add(Problem("bad_args", "Unexpected argument for the selected intent", "$at.args"))
                } else {
                    IntentKinds.check(parsed.kind, inner).second?.let { problems.add(it.copy(path = "$at.${it.path}")) }
                }
            }
        }
    }

    /** Run a validated scenario. Cancellation interrupts the runner and is propagated to the caller. */
    suspend fun run(scenario: Scenario, tools: ScenarioTools, expired: () -> Boolean = { false },
                    clock: () -> Long = { System.nanoTime() / 1_000_000 }): Map<String, Any?> {
        val began = clock()
        val results = mutableListOf<Map<String, Any?>>()
        var stopped: String? = null
        var failures = 0
        for (step in scenario.steps) {
            currentCoroutineContext().ensureActive()
            val row = linkedMapOf<String, Any?>("id" to step.id, "tool" to step.tool)
            if (stopped != null) {
                row["status"] = "skipped"
                row["outcome"] = "skipped"
                row["reason"] = stopped
                results.add(row)
                continue
            }
            val start = clock()
            val outcome = if (expired()) ToolResult.fail("timeout", "The scenario deadline passed before this step")
                else try { tools.run(step.tool, step.args) } catch (e: CancellationException) { throw e }
                     catch (_: Exception) { ToolResult.fail("internal", "The step could not run") }
            currentCoroutineContext().ensureActive()
            val verified = outcome.ok && outcome.data["goal_achieved"] == true
            val duration = (clock() - start).coerceAtLeast(0)
            row["status"] = if (outcome.ok) "ok" else "error"
            row["outcome"] = when {
                outcome.ok -> if (outcome.data["status"] == "launched") "launched" else "completed"
                else -> when (outcome.problem?.code) {
                    "timeout" -> "timed_out"
                    "cancelled" -> "cancelled"
                    "stopped" -> "stopped"
                    "not_allowed", "denied", "screen_off" -> "denied"
                    "screen_unavailable" -> "unavailable"
                    "dispatch_failed", "launch_failed" -> "dispatch_failed"
                    "bad_args" -> "invalid"
                    else -> "failed"
                }
            }
            row["goal_achieved"] = true.takeIf { verified }
            if (outcome.data.isNotEmpty()) row["result"] = outcome.data
            outcome.problem?.let { row["error"] = it.toMap() }
            row["ms"] = duration
            row["duration_ms"] = duration
            results.add(row)
            if (!outcome.ok) {
                failures++
                if (outcome.problem?.code in setOf("timeout", "stopped", "cancelled")) stopped = "deadline passed, access ended or the task was cancelled"
                else if (!step.continueOnError) stopped = "step '${step.id}' failed"
            }
        }
        val status = when {
            stopped != null -> "failed"
            failures > 0 -> "completed_with_errors"
            else -> "completed"
        }
        val actions = results.filter { it["tool"] in setOf("call_intent", "local_task", "screen_task") }
        val verified = status == "completed" && actions.isNotEmpty() && actions.all { it["goal_achieved"] == true }
        return linkedMapOf("scenario" to scenario.name, "status" to status, "steps" to results,
            "goal_achieved" to true.takeIf { verified }, "duration_ms" to (clock() - began).coerceAtLeast(0))
    }

    /** Minimal JSON writer for results, so the pure code needs no Android org.json. */
    fun json(v: Any?, indent: String? = null, level: Int = 0): String {
        val nl = if (indent == null) "" else "\n" + indent.repeat(level + 1)
        val end = if (indent == null) "" else "\n" + indent.repeat(level)
        val sep = if (indent == null) ":" else ": "
        return when (v) {
            null -> "null"
            is Boolean, is Int, is Long -> v.toString()
            is Number -> v.toDouble().let { if (it % 1.0 == 0.0 && kotlin.math.abs(it) < 1e15) it.toLong().toString() else it.toString() }
            is Map<*, *> -> if (v.isEmpty()) "{}" else v.entries.joinToString(",", "{", "$end}") { "$nl${json(it.key.toString())}$sep${json(it.value, indent, level + 1)}" }
            is Iterable<*> -> if (!v.iterator().hasNext()) "[]" else v.joinToString(",", "[", "$end]") { "$nl${json(it, indent, level + 1)}" }
            else -> buildString {
                append('"')
                for (c in v.toString()) when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c == '\n' -> append("\\n")
                    c < ' ' -> append("\\u%04x".format(c.code))
                    else -> append(c)
                }
                append('"')
            }
        }
    }

    fun invalid(problems: List<Problem>): Map<String, Any?> =
        linkedMapOf("status" to "invalid", "errors" to problems.map { it.toMap() })
}
