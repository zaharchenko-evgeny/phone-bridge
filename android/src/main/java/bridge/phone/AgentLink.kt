package bridge.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** What each approved agent may use. Shared by the agent link and the Agents screen. */
class Grants(private val context: Context, private val catalog: ToolCatalog) {
    val prefs = context.getSharedPreferences("access", Context.MODE_PRIVATE)
    // An agent approved with "all" follows the Apps tab: it gets whatever the owner allows there, now and later.
    fun followsApps(id: String) = prefs.getBoolean("all.$id", false)
    fun screens(id: String) = if (followsApps(id)) ScreenApps(context).targets().map { it.key }.toSet()
        else prefs.getStringSet("screen.$id", emptySet()).orEmpty()
    fun intents(id: String) = if (followsApps(id)) IntentCatalog(context, catalog).enabledApps().keys
        else prefs.getStringSet("intents.$id", emptySet()).orEmpty()
    private fun apps(id: String) = if (followsApps(id)) catalog.apps().filter { catalog.approved(it) }.map { it.target }.toSet()
        else prefs.getStringSet("apps.$id", emptySet()).orEmpty()
    fun authorized(id: String) = prefs.getLong("until.$id", 0) > System.currentTimeMillis()
    fun extras(id: String) = prefs.getStringSet("extra.$id", emptySet()).orEmpty()
    fun rights(id: String): Set<Capability> {
        if (!prefs.getBoolean("enabled", false) || !authorized(id)) return emptySet()
        return catalog.allowed().filterTo(mutableSetOf()) { cap ->
            when (cap) {
                Capability.STOPWATCH -> false
                Capability.STATUS -> true
                Capability.NAVIGATE -> prefs.getBoolean("maps.$id", false)
                else -> cap.tool in extras(id) && catalog.apps().any { cap in it.actions && it.target in apps(id) }
            }
        }
    }
    fun revoke(id: String) {
        prefs.edit().remove("until.$id").remove("maps.$id").remove("extra.$id").remove("apps.$id")
            .remove("screen.$id").remove("intents.$id").remove("all.$id").commit()
    }
}

/**
 * Keeps this phone connected to the owner's gateway while access is on, with the screen off or another app
 * in front, so agents work hands-free. A persistent notification shows the connection and turns it off.
 */
class AgentLink : Service() {
    interface Ui {
        fun status(text: String)
        fun agents(message: JSONObject)
        fun invited()
        fun consent(message: JSONObject)
        fun forgotten()
    }

    companion object {
        const val STRUCTURED_TOOLS = "list_intents,call_intent,run_scenario"
        private const val CHANNEL = "agents"
        private const val STOP = "bridge.phone.STOP_AGENTS"
        var ui: Ui? = null
            set(value) { field = value; value?.status(state) }
        private var instance: AgentLink? = null
        private var state = "Access off"
        val connected get() = instance?.socket != null && state == "Gateway connected"
        val running get() = instance != null

        fun start(context: Context) {
            context.startForegroundService(Intent(context, AgentLink::class.java))
        }
        fun stop(context: Context) { context.stopService(Intent(context, AgentLink::class.java)) }
        /** A model was installed: tell the gateway whether local_task can run now. */
        fun modelChanged() { instance?.let { link -> link.socket?.let(link::checkModel) } }
        fun send(json: String) = instance?.socket?.send(json) == true
    }

    private val catalog by lazy { ToolCatalog(applicationContext) }
    private val grants by lazy { Grants(applicationContext, catalog) }
    private val gemma by lazy { Gemma(applicationContext, catalog) }
    private val agent by lazy { LocalAgent(Nano(catalog), gemma, gemma.supported, Laya(applicationContext)) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().followRedirects(false).pingInterval(30, TimeUnit.SECONDS).build()
    private val prefs get() = grants.prefs
    private val structured = STRUCTURED_TOOLS.split(",")
    private var socket: WebSocket? = null
    private val history by lazy { AgentHistory(applicationContext) }
    private var pending: AgentHistory.Entry? = null
    override fun onCreate() {
        super.onCreate()
        history.interruptUnfinished()
    }
    private var running: Job? = null
    private var ready = false
    private var lastSeq = 0L
    private var retry = 1000L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            prefs.edit().putBoolean("enabled", false).apply()
            stopSelf()
            return START_NOT_STICKY
        }
        val manager = requireNotNull(getSystemService(NotificationManager::class.java))
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Agent connection", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val off = PendingIntent.getService(this, 1, Intent(this, AgentLink::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Agents connected")
            .setContentText("Approved agents can use the apps you allowed")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Disconnect", off).build())
            .setOngoing(true).build()
        if (android.os.Build.VERSION.SDK_INT >= 34)
            startForeground(7, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(7, notification)
        instance = this
        AlwaysOn.refresh(this)
        connect()
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        AlwaysOn.refresh(this)
        close()
        scope.cancel()
        main.removeCallbacksAndMessages(null)
        publish("Access off")
        super.onDestroy()
    }

    private fun publish(text: String) {
        state = text
        main.post { ui?.status(text) }
    }

    private fun close() {
        pending?.record("interrupted", TaskReceipt("cancelled","connection_lost"))
        pending = null
        running?.cancel()
        socket?.close(1000, "off")
        socket = null
        main.removeCallbacks(reconnect)
    }

    private val reconnect = Runnable { connect() }

    private fun connect() {
        if (socket != null || !prefs.getBoolean("enabled", false)) return
        val url = prefs.getString("origin", "") ?: ""
        val token = runCatching { DeviceKey.open(url, prefs.getString("secret", "")!!) }.getOrNull()
        if (url.isEmpty() || token == null) return stopSelf()
        lastSeq = prefs.getLong("seq", 0)
        publish("Connecting…")
        val request = Request.Builder().url("$url/device").header("Authorization", "Bearer $token").build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (socket !== webSocket) return@post
                    retry = 1000
                    publish("Gateway connected")
                    upgrade(url)
                    ready = false
                    report(webSocket)
                    webSocket.send("""{"type":"list"}""")
                    checkModel(webSocket)
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                main.post {
                    if (socket !== webSocket || text.length > 32768) return@post
                    val frame = runCatching { JSONObject(text) }.getOrNull() ?: return@post
                    handle(webSocket, frame)
                }
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                lost(webSocket, code == 1000)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                lost(webSocket, response?.code == 401)
            }
        })
    }

    private fun lost(ws: WebSocket, revoked: Boolean) {
        main.post {
            if (socket !== ws) return@post
            close()
            if (revoked) {
                // The gateway no longer knows this phone. Drop its key and stop.
                prefs.edit().clear().commit()
                getSharedPreferences("cloudflare", MODE_PRIVATE).edit().clear().apply()
                ui?.forgotten()
                stopSelf()
            } else {
                publish("Reconnecting…")
                main.postDelayed(reconnect, retry)
                retry = (retry * 2).coerceAtMost(30000)
            }
        }
    }

    /** Bring the deployed gateway up to the version bundled in this app, using the owner's stored token. */
    private fun upgrade(url: String) {
        val store = getSharedPreferences("cloudflare", MODE_PRIVATE)
        val sealed = store.getString("token", null) ?: return
        Thread {
            runCatching {
                val setup = CloudflareSetup(applicationContext)
                val version = setup.bundled()
                if (store.getString("version", null) == version) return@Thread
                setup.update(DeviceKey.open(MainActivity.CLOUDFLARE, sealed), url)
                store.edit().putString("version", version).commit()
                android.util.Log.i("BridgeGateway", "gateway updated")
            }.onFailure { android.util.Log.w("BridgeGateway", "update failed: ${it.javaClass.simpleName}") }
        }.start()
    }

    private fun checkModel(ws: WebSocket) {
        scope.launch {
            val state = withContext(Dispatchers.IO) { agent.availability() }
            if (socket === ws) { ready = state.ready; report(ws) }
        }
    }

    private fun report(ws: WebSocket) {
        val names = catalog.allowed().filter { it != Capability.STOPWATCH }.map { it.tool }.toMutableList()
        if (ready && names.isNotEmpty()) names.add("local_task")
        if (IntentCatalog(this, catalog).enabledApps().isNotEmpty()) names.addAll(structured)
        // Offered with every app that has screen controls. Each call still needs that app's own switch.
        if (ScreenApps(this).targets().isNotEmpty()) names.addAll(RemoteRequest.TOOLS)
        ws.send(JSONObject().put("type", "catalog").put("tools", JSONArray(names)).toString())
    }

    private fun delegated(id: String) = ready && "local_task" in grants.extras(id)

    private fun toJson(v: Any?): Any? = when (v) {
        is Map<*, *> -> JSONObject().apply { v.forEach { (k, x) -> put(k.toString(), toJson(x) ?: JSONObject.NULL) } }
        is Iterable<*> -> JSONArray().apply { v.forEach { put(toJson(it) ?: JSONObject.NULL) } }
        else -> v
    }
    private fun fromJson(v: Any?): Any? = when (v) {
        is JSONObject -> v.keys().asSequence().associateWith { fromJson(v.opt(it)) }
        is JSONArray -> (0 until v.length()).map { fromJson(v.opt(it)) }
        JSONObject.NULL -> null
        else -> v
    }

    private fun handle(ws: WebSocket, c: JSONObject) {
        when (c.optString("type")) {
            "agents" -> return main.post { ui?.agents(c) }.let { }
            "invited" -> return main.post { ui?.invited() }.let { }
            "consent" -> return main.post { ui?.consent(c) }.let { }
        }
        val id = c.optString("id")
        if (AgentHistory.key(id) == "unknown") return
        val client = c.optString("agent")
        val name = c.optString("name")
        val task = name == "local_task"
        val entry = history.start(id,client,name)
        val expires = c.optLong("expires",0)
        val seq = c.optLong("seq",0)
        val window = when (name) { "run_scenario" -> 125000L; "local_task" -> 95000L; in RemoteRequest.TOOLS -> 35000L; else -> 25000L }
        fun fresh() = expires - System.currentTimeMillis() in 1L..window
        val response = JSONObject().put("id",id)
        var finished = false
        fun finish(receipt: TaskReceipt, data: Map<String,Any?>? = null, image: String? = null) {
            if (finished) return
            finished = true
            if (pending === entry) pending = null
            val version = c.optInt("result_version",0)
            val payload = if (task && version == 1) receipt.fields(entry.elapsed) else data
            response.put("status", if (task) receipt.wireStatus(version) else receipt.status)
            if (payload != null) response.put("result",toJson(payload))
            var frame = response.toString()
            if (frame.length > if (name in RemoteRequest.TOOLS) 60000 else 16000) {
                response.put("status","error").put("result",toJson(mapOf("status" to "error",
                    "error" to mapOf("code" to "too_large","message" to "Result too large. Filter by app."))))
                frame = response.toString()
            }
            if (image != null) frame = response.put("image",image).toString()
            val sent = socket === ws && ws.send(frame)
            entry.record(if (sent) receipt.status else "interrupted", receipt, data?.get("steps") as? List<*> ?: emptyList<Any>())
        }
        fun fail(status: String, reason: String) = finish(TaskReceipt(status,reason))
        fun timeout() = fail(if (task) "timed_out" else "expired","deadline_exceeded")
        if (!fresh()) return timeout()
        if (seq <= lastSeq) return fail("replay","replay")
        if (!prefs.getBoolean("enabled",false) || !grants.authorized(client))
            return fail("denied","permission_denied")
        if (pending != null) return fail("unavailable","busy")
        if (!prefs.edit().putLong("seq",seq).commit()) return fail("unavailable","internal_error")
        lastSeq = seq
        val args = c.optJSONObject("args") ?: return fail("denied","invalid_arguments")
        pending = entry
        fun live() = socket === ws && pending === entry && lastSeq == seq && fresh() &&
            prefs.getBoolean("enabled",false) && grants.authorized(client)
        running = scope.launch {
            try {
                val rights = grants.rights(client)
                fun current(): Set<Capability> {
                    if (!live() || (task && !delegated(client))) return emptySet()
                    return rights.intersect(grants.rights(client))
                }
                if (name in structured) {
                    fun valid() = live() && name in grants.extras(client)
                    if (!valid()) return@launch fail("denied","permission_denied")
                    val tools = BridgeTools({ this@AgentLink },catalog,IntentCatalog(this@AgentLink,catalog),
                        agent,{ valid() && it in grants.intents(client) },::current,expires,::valid,
                        screenApps = { valid() && it in grants.screens(client) }, delegate = { delegated(client) })
                    if (name == "run_scenario") {
                        val (scenario, problems) = Scenarios.parse(args.getString("scenario"))
                        if (scenario == null) return@launch finish(TaskReceipt("invalid","invalid_arguments"),Scenarios.invalid(problems))
                        val report = Scenarios.run(scenario,tools,{ !fresh() })
                        val ok = report["status"] == "completed"
                        val count = (report["steps"] as? List<*>)?.count { (it as? Map<*,*>)?.get("status") != "skipped" } ?: 0
                        finish(TaskReceipt(if (ok) "completed" else "failed",if (ok) "steps_completed" else "failed",count),report)
                    } else {
                        @Suppress("UNCHECKED_CAST")
                        val r = tools.run(name,fromJson(args) as Map<String,Any?>)
                        val receipt = if (r.ok) TaskReceipt.dispatch(if (name == "call_intent") "launched" else "ok")
                            else TaskReceipt("error",if (r.problem?.code == "not_allowed") "permission_denied" else "dispatch_failed")
                        finish(receipt,r.data + listOfNotNull(r.problem?.let { "error" to it.toMap() }))
                    }
                    return@launch
                }

                if (name in RemoteRequest.TOOLS) {
                    fun valid() = live() && name in grants.extras(client)
                    if (!valid()) return@launch fail("denied","permission_denied")
                    @Suppress("UNCHECKED_CAST")
                    val ask = RemoteRequest.parse(name,fromJson(args) as Map<String,Any?>)
                        ?: return@launch fail("denied","invalid_arguments")
                    if (!ScreenService.ready) return@launch fail("unavailable","target_unavailable")
                    val store = ScreenApps(this@AgentLink)
                    fun visible() = store.targets().filter { it.key in grants.screens(client) && store.shared(it) }
                    val apps = visible()
                    if (ask.app == null) return@launch finish(TaskReceipt("ok","status_read"),mapOf("apps" to apps.map { it.label }))
                    val target = apps.singleOrNull { it.key == ask.app || it.label.equals(ask.app,true) }
                        ?: return@launch finish(TaskReceipt("error","permission_denied"),mapOf("error" to mapOf("code" to "not_allowed",
                            "message" to "The owner does not show this app to agents. Call view_screen without app for the list, or ask the owner to turn on Show screen to agents for it in Apps.")))
                    AlwaysOn.wake(this@AgentLink)
                    if (!live()) return@launch if (fresh()) fail("denied","permission_denied") else timeout()
                    var answer: RemoteReply? = null
                    val started = ScreenService.remote(this@AgentLink,target,client,ask,expires,
                        { if (valid() && store.shared(target)) grants.screens(client) else emptySet() },{ answer = it }) { status ->
                        val got = answer
                        if (pending === entry) when {
                            status == "expired" -> timeout()
                            got == null -> fail("unavailable","target_unavailable")
                            else -> finish(TaskReceipt(if (got.stopped == null) "ok" else "error",
                                if (got.stopped == null) "action_dispatched" else "stopped",got.done),got.data,got.image)
                        }
                    }
                    if (!started) fail("unavailable","busy")
                    return@launch
                }

                fun dispatch(action: Action?) {
                    if (!fresh()) return timeout()
                    if (action == null) return fail(if (task) "failed" else "denied","unsupported")
                    catalog.execute(this@AgentLink,action,expires,::current) { status ->
                        if (status == "ok") response.put("platform","android").put("maps",Capability.NAVIGATE in current())
                        finish(TaskReceipt.dispatch(status))
                    }
                }
                if (!task) return@launch dispatch(Proposal(name,args.keys().asSequence().associateWith { args.opt(it) }).validate())
                val text = args.opt("text") as? String
                if (text.isNullOrBlank() || text.length > 320 || args.length() != 1)
                    return@launch fail("denied","invalid_arguments")
                if (current().isEmpty()) return@launch fail("denied","permission_denied")
                if (!ScreenPolicy.targeted(text)) {
                    val action = withContext(Dispatchers.Default) { agent.ask(text,rights).second }
                    dispatch(action)
                    return@launch
                }
                if (!ScreenService.ready) return@launch fail("unavailable","target_unavailable")
                val target = ScreenPolicy.parse(text,ScreenApps(this@AgentLink).targets().filter { it.key in grants.screens(client) })
                    ?: return@launch fail("denied","permission_denied")
                AlwaysOn.wake(this@AgentLink)
                if (!live()) return@launch if (fresh()) fail("denied","permission_denied") else timeout()
                var loop: LoopResult? = null
                var attempted = 0
                val started = ScreenService.start(this@AgentLink,target,agent,expires,{
                    if (live() && delegated(client)) grants.screens(client) else emptySet()
                },onProgress = { if (it is Progress.Acting) attempted = it.turn },
                    onLoopResult = { loop = it }) { status ->
                    if (pending === entry) finish(TaskReceipt.screen(status,loop,attempted))
                }
                if (!started) fail("denied","stopped")
            } catch (e: CancellationException) {
                if (pending === entry) fail(if (task) "cancelled" else "unavailable","caller_cancelled")
                throw e
            } catch (_: LinkageError) {
                fail("unavailable","model_unavailable")
            } catch (_: Exception) {
                fail("unavailable","internal_error")
            }
        }
    }
}
