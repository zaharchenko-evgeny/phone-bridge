package bridge.phone

// Intent catalog. Ids are "<package>/<kind>" for standard Android actions the app handles,
// "<package>/open_screen:<activity>" for an exported screen that this phone found in the app, and
// "<package>/intent" for any intent the caller describes (see RawIntent). IntentCatalog builds the
// Intent for a locally enabled package and always pins it to that package.

enum class ParamType { INT, STRING, CHOICE }

data class Param(val name: String, val type: ParamType, val description: String, val required: Boolean = true,
                 val min: Int = 0, val max: Int = 0, val maxLength: Int = 0,
                 val pattern: Regex? = null, val choices: List<String> = emptyList())

/** A parsed intent id. [screen] is the activity class for open_screen. */
data class IntentRef(val pkg: String, val kind: IntentKind, val screen: String? = null)

data class IntentKind(val kind: String, val title: String, val params: List<Param> = emptyList(),
                      val effect: String) {
    fun schema(): Map<String, Any> = if (kind == IntentKinds.RAW) RawIntent.schema() else mapOf(
        "type" to "object",
        "properties" to params.associate { p ->
            p.name to when (p.type) {
                ParamType.INT -> mapOf("type" to "integer", "minimum" to p.min, "maximum" to p.max, "description" to p.description)
                ParamType.CHOICE -> mapOf("type" to "string", "enum" to p.choices, "description" to p.description)
                ParamType.STRING -> mapOf("type" to "string", "maxLength" to p.maxLength, "description" to p.description)
            }
        },
        "required" to params.filter { it.required }.map { it.name },
        "additionalProperties" to false)
}

/** A problem with a request, reported to the caller with a stable code and a readable message. */
data class Problem(val code: String, val message: String, val path: String? = null) {
    fun toMap(): Map<String, Any?> = linkedMapOf("code" to code, "message" to message).apply { if (path != null) put("path", path) }
}

object IntentKinds {
    const val SCREEN = "open_screen"
    const val RAW = "intent"
    private val PACKAGE = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z0-9_]+)+""")
    private val PHONE = Regex("""\+?[0-9][0-9 ()-]{1,18}""")
    private val EMAIL = Regex("""[^@\s,;<>]+@[^@\s,;<>]+\.[^@\s,;<>]+""")
    private val URL = Regex("""https?://[^\s]+""", RegexOption.IGNORE_CASE)
    /** Public Settings pages by short name. IntentCatalog maps them to Settings actions. */
    val SETTINGS = listOf("main", "wifi", "bluetooth", "display", "sound", "location", "battery", "notifications",
        "apps", "storage", "date", "language", "accessibility", "security", "network", "airplane", "nfc", "data_usage")
    val all = listOf(
        IntentKind("set_timer", "Start a countdown timer", listOf(
            Param("minutes", ParamType.INT, "Duration in whole minutes", min = 1, max = 60),
            Param("label", ParamType.STRING, "Optional timer label", required = false, maxLength = 40)),
            "Starts a timer without opening the app when the app supports it."),
        IntentKind("set_alarm", "Create an alarm", listOf(
            Param("hour", ParamType.INT, "Hour, 0 to 23", min = 0, max = 23),
            Param("minutes", ParamType.INT, "Minutes, 0 to 59", min = 0, max = 59),
            Param("label", ParamType.STRING, "Optional alarm label", required = false, maxLength = 40)),
            "Creates an alarm without opening the app when the app supports it."),
        IntentKind("show_alarms", "Show alarms", effect = "Opens the alarm list."),
        IntentKind("show_timers", "Show timers", effect = "Opens the timer list."),
        IntentKind("web_search", "Search the web", listOf(
            Param("query", ParamType.STRING, "Search text", maxLength = 160)), "Opens search results."),
        IntentKind("new_event", "Draft a calendar event", listOf(
            Param("title", ParamType.STRING, "Event title", maxLength = 80)),
            "Opens an event editor. The user saves it."),
        IntentKind("take_photo", "Open the camera", effect = "Opens the still camera. No photo is returned."),
        IntentKind("open_app", "Open the app", effect = "Opens the app's start screen."),
        IntentKind("share_text", "Share text", listOf(Param("text", ParamType.STRING, "Text to share", maxLength = 1000)),
            "Opens the app's share screen with the text. The user or a screen task sends it."),
        IntentKind("send_sms", "Draft a text message", listOf(
            Param("to", ParamType.STRING, "Phone number", maxLength = 20, pattern = PHONE),
            Param("text", ParamType.STRING, "Message text", required = false, maxLength = 1000)),
            "Opens a message draft. Nothing is sent until someone presses Send."),
        IntentKind("send_email", "Draft an email", listOf(
            Param("to", ParamType.STRING, "Email address", maxLength = 120, pattern = EMAIL),
            Param("subject", ParamType.STRING, "Subject", required = false, maxLength = 160),
            Param("text", ParamType.STRING, "Body", required = false, maxLength = 2000)),
            "Opens an email draft. Nothing is sent until someone presses Send."),
        IntentKind("dial", "Open the dialer with a number", listOf(
            Param("number", ParamType.STRING, "Phone number", maxLength = 20, pattern = PHONE)),
            "Fills in the number. The call starts only when someone presses Call."),
        IntentKind("open_url", "Open a web link", listOf(
            Param("url", ParamType.STRING, "An https or http address", maxLength = 500, pattern = URL)), "Opens the page."),
        IntentKind("show_map", "Search on a map", listOf(
            Param("query", ParamType.STRING, "Place or address", maxLength = 160)), "Shows the place. No route starts."),
        IntentKind("add_contact", "Draft a contact", listOf(
            Param("name", ParamType.STRING, "Name", maxLength = 80),
            Param("phone", ParamType.STRING, "Phone number", required = false, maxLength = 20, pattern = PHONE)),
            "Opens a contact editor. The user saves it."),
        IntentKind("play_music", "Play music by search", listOf(
            Param("query", ParamType.STRING, "Artist, album or song", maxLength = 160)), "Starts playback when the app supports it."),
        IntentKind("record_video", "Open the video camera", effect = "Opens video capture. No video is returned."),
        IntentKind("open_settings", "Open a settings page", listOf(
            Param("page", ParamType.CHOICE, "Settings page", choices = SETTINGS)), "Opens the page. Nothing changes until a control is used."),
        IntentKind(SCREEN, "Open a screen of the app", effect = "Opens an exported screen of the app found on this phone. No data is passed."),
        IntentKind(RAW, "Start any intent of the app", effect = "Starts the activity, service or broadcast you describe, pinned to this app. " +
            "list_intents with app set shows the app's declared intent filters. Extras are not declared anywhere; use the app's documentation."),
    ).associateBy { it.kind }

    /** Parse an id. Kinds and packages are checked here; whether the app is enabled is checked on the phone. */
    fun split(id: String): IntentRef? {
        val pkg = id.substringBefore('/', "")
        val rest = id.substringAfter('/', "")
        if (!PACKAGE.matches(pkg)) return null
        if (rest.startsWith("$SCREEN:")) {
            val screen = rest.removePrefix("$SCREEN:")
            if (screen.length > 200 || !Regex("""\.?[A-Za-z_][A-Za-z0-9_$]*(\.[A-Za-z0-9_$]+)*""").matches(screen)) return null
            return IntentRef(pkg, all.getValue(SCREEN), if (screen.startsWith(".")) pkg + screen else screen)
        }
        val kind = all[rest]?.takeIf { it.kind != SCREEN } ?: return null
        return IntentRef(pkg, kind)
    }

    /** Strictly checked arguments, or the first problem. Integers may arrive as whole doubles from JSON. */
    fun check(kind: IntentKind, args: Map<String, Any?>): Pair<Map<String, Any>?, Problem?> {
        if (kind.kind == RAW) return RawIntent.parse(args).let { (spec, problem) -> spec?.let { mapOf(RAW to it) } to problem }
        val known = kind.params.associateBy { it.name }
        args.keys.firstOrNull { it !in known }?.let {
            return null to Problem("bad_args", "Unknown argument '$it' for ${kind.kind}. Allowed: ${known.keys.ifEmpty { setOf("none") }.joinToString()}", "args.$it")
        }
        val out = linkedMapOf<String, Any>()
        for (p in kind.params) {
            val v = args[p.name]
            if (v == null) {
                if (p.required) return null to Problem("bad_args", "Missing required argument '${p.name}': ${p.description}", "args.${p.name}")
                continue
            }
            when (p.type) {
                ParamType.INT -> {
                    val d = (v as? Number)?.toDouble()
                    if (d == null || d % 1.0 != 0.0 || d < p.min || d > p.max)
                        return null to Problem("bad_args", "'${p.name}' must be a whole number from ${p.min} to ${p.max}", "args.${p.name}")
                    out[p.name] = d.toInt()
                }
                ParamType.STRING -> {
                    val s = (v as? String)?.trim()
                    if (s.isNullOrEmpty() || s.length > p.maxLength || s.any { it.isISOControl() && !(it == '\n' && p.maxLength >= 1000) })
                        return null to Problem("bad_args", "'${p.name}' must be text of 1 to ${p.maxLength} characters", "args.${p.name}")
                    if (p.pattern != null && !p.pattern.matches(s))
                        return null to Problem("bad_args", "'${p.name}' is not a valid ${p.description.lowercase()}", "args.${p.name}")
                    out[p.name] = s
                }
                ParamType.CHOICE -> {
                    if (v !is String || v !in p.choices)
                        return null to Problem("bad_args", "'${p.name}' must be one of: ${p.choices.joinToString()}", "args.${p.name}")
                    out[p.name] = v
                }
            }
        }
        return out to null
    }
}
