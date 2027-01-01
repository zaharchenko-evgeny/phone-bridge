package bridge.phone

import android.content.Context
import java.text.DateFormat
import java.util.Date

/** Private on-device receipts. No prompts, app content, OAuth tokens or arbitrary exception messages. */
class AgentHistory(context: Context) {
    private val prefs = context.getSharedPreferences("agent-history-v1", Context.MODE_PRIVATE)

    companion object {
        private val uuid = Regex("[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}")
        private val tools = setOf("device_status","navigate","set_timer","list_intents","call_intent","local_task","run_scenario",
            RemoteRequest.VIEW,RemoteRequest.ACT)
        private val outcomes = setOf("ok","error","skipped","completed","launched","failed","denied",
            "timed_out","cancelled","stopped","unavailable","expired","invalid","replay","running","interrupted")
        fun key(id: String) = id.takeIf(uuid::matches) ?: "unknown"
        fun tool(name: String) = name.takeIf { it in tools } ?: "unknown"
        fun summary(rows: List<*>) = rows.take(12).mapIndexed { index, value ->
            val row = value as? Map<*, *>
            val tool = row?.get("tool") as? String
            val label = if (tool == "screen_task" || tool == "wait") tool else AgentHistory.tool(tool.orEmpty())
            val outcome = (row?.get("outcome") ?: row?.get("status")) as? String
            val ms = (row?.get("ms") as? Number)?.toLong()?.coerceIn(0, 180000)
            "${index+1}. $label · ${outcome?.takeIf { it in outcomes } ?: "unknown"} · ${ms ?: 0} ms"
        }.joinToString("\n")
    }

    // The service and this screen both access preferences on the main thread.
    fun start(id: String, caller: String, name: String): Entry {
        val slot = prefs.getInt("cursor",0)
        val entry = Entry(slot, key(id), key(caller).take(8), tool(name))
        prefs.edit().putInt("cursor",(slot+1)%50).apply()
        entry.record("running")
        return entry
    }

    inner class Entry(private val slot: Int, val id: String, caller: String, tool: String) {
        private val start = android.os.SystemClock.elapsedRealtime()
        private val header = DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.MEDIUM).format(Date()) +
            " · $tool\nAgent $caller · $id"
        val elapsed get() = android.os.SystemClock.elapsedRealtime() - start
        private var closed = false
        fun record(status: String, receipt: TaskReceipt? = null, rows: List<*> = emptyList<Any>()) {
            if (closed) return
            val existing = prefs.getString("row.$slot",null)
            if (status != "running" && existing?.startsWith(header) != true) return
            closed = status != "running"
            val line = buildString {
                append(header).append("\n").append(status.takeIf { it in outcomes } ?: "unknown")
                if (closed) append(" · $elapsed ms")
                if (receipt != null) {
                    append(" · ").append(receipt.reason.replace('_',' '))
                    if (receipt.steps > 0) append(" · ${receipt.steps} " + if (receipt.steps == 1) "step" else "steps")
                }
                if (rows.isNotEmpty()) append("\n").append(summary(rows))
            }
            prefs.edit().putString("row.$slot",line).apply()
        }
    }

    fun interruptUnfinished() {
        val editor = prefs.edit()
        for ((key,value) in prefs.all) if (key.startsWith("row.") && value is String && value.endsWith("\nrunning"))
            editor.putString(key,value.removeSuffix("running")+"interrupted · outcome unknown")
        editor.apply()
    }

    fun clear() = prefs.edit().clear().apply()
    fun read(): String {
        val cursor = prefs.getInt("cursor",0)
        return (1..50).mapNotNull { prefs.getString("row.${(cursor+50-it)%50}",null) }
            .joinToString("\n\n").ifBlank { "No requests recorded on this phone." }
    }
}
