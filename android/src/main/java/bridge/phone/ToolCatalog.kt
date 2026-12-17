package bridge.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import org.json.JSONArray
import org.json.JSONObject

class ToolCatalog(private val context: Context) {
    private val prefs = context.getSharedPreferences("local", Context.MODE_PRIVATE)
    private val definitions = context.assets.open("tools.json").bufferedReader().use {
        val array = JSONArray(it.readText())
        (0 until array.length()).map(array::getJSONObject).associateBy { item -> item.getString("name") }
    }
    fun definition(cap: Capability) = if (cap == Capability.CONTROL) JSONObject(
        """{"name":"choose_control","description":"Choose the requested control by its one-based number from the supplied menu.","inputSchema":{"type":"object","properties":{"number":{"type":"integer","description":"One-based menu number, or zero to stop"}},"required":["number"]}}"""
    ) else definitions.getValue(cap.tool)
    private fun timerIntent(target: String) = Intent(AlarmClock.ACTION_SET_TIMER).setPackage(target)
    private fun clock() = listOf(ScreenService.TARGET, "com.google.android.deskclock").firstOrNull {
        timerIntent(it).resolveActivity(context.packageManager)?.packageName == it
    }
    fun hasClock() = runCatching {
        context.packageManager.getActivityInfo(android.content.ComponentName(ScreenService.TARGET, ScreenService.TARGET + ".DeskClock"), 0)
    }.isSuccess

    fun available(cap: Capability): Boolean = when (cap) {
        Capability.CONTROL -> false
        Capability.STATUS -> true
        Capability.NAVIGATE -> Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=0,0&mode=d"))
            .setPackage("com.google.android.apps.maps").resolveActivity(context.packageManager) != null
        Capability.STOPWATCH -> hasClock() && ScreenApps(context).targets().any { it.key == ScreenService.TARGET }
        Capability.TIMER -> clock() != null
    }
    data class App(val target: String, val name: String, val summary: String, val actions: Set<Capability>)
    fun apps() = buildList {
        clock()?.let { target ->
            val aosp = target == ScreenService.TARGET
            val tabs = aosp && hasClock()
            add(App(target, if (aosp) "Clock" else "Google Clock",
                "Timers from 1 to 60 minutes." + if (tabs) " Accessibility also enables the stopwatch tab locally." else "",
                if (tabs) setOf(Capability.TIMER, Capability.STOPWATCH) else setOf(Capability.TIMER)))
        }
        if (available(Capability.NAVIGATE)) add(App("com.google.android.apps.maps", "Google Maps",
            "Driving directions.", setOf(Capability.NAVIGATE)))
    }
    fun approved(app: App) = prefs.getBoolean("app.${app.target}", false)
    fun approve(app: App, value: Boolean) {
        prefs.edit().putBoolean("app.${app.target}", value).apply()
    }
    fun allowed() = apps().filter(::approved).flatMap { it.actions }
        .filterTo(mutableSetOf(Capability.STATUS), ::available)

    // Both entry points use this dispatcher. Never accept a raw Intent or a target from the caller.
    // Approving the app (and, for agents, the agent) is the only confirmation: actions run hands-free.
    fun execute(context: Context, action: Action, expires: Long, allowedNow: () -> Set<Capability>,
                respond: (String) -> Unit): AlertDialog? {
        fun permitted() = action.capability in allowedNow() && expires > System.currentTimeMillis() &&
            (context as? Activity)?.let { !it.isFinishing && !it.isDestroyed } != false
        if (!permitted()) {
            respond("denied")
            return null
        }
        fun start(intent: Intent) = ScreenService.launch(intent) ||
            runCatching { context.startActivity(Intent(intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
        val status = when {
            action == Action.Status -> "ok"
            action is Action.Navigate -> if (start(Intent(Intent.ACTION_VIEW,
                Uri.parse("google.navigation:q=${action.lat},${action.lon}&mode=d"))
                .setPackage("com.google.android.apps.maps"))) "launched" else "unavailable"
            action == Action.Stopwatch -> if (ScreenService.open(context)) "launched" else "unavailable"
            action is Action.Timer -> {
                val target = apps().firstOrNull { Capability.TIMER in it.actions && approved(it) }?.target
                if (target == null || target != clock()) "denied"
                else if (start(timerIntent(target).putExtra(AlarmClock.EXTRA_LENGTH, action.minutes * 60)
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true))) "launched" else "unavailable"
            }
            else -> "denied"
        }
        respond(status)
        return null
    }
}
