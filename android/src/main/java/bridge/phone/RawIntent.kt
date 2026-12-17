package bridge.phone

/**
 * Any intent for an enabled app, as the caller describes it: the "<package>/intent" id of call_intent.
 * This class only checks that the arguments are well formed and converts extras to their types.
 * It adds no policy: the phone pins the intent to the enabled package and Android decides the rest.
 */
data class RawIntent(
    val target: String = ACTIVITY,
    val action: String? = null,
    val data: String? = null,
    val type: String? = null,
    val categories: List<String> = emptyList(),
    /** Class name in the enabled package, full or starting with a dot. */
    val component: String? = null,
    val extras: Map<String, Extra> = emptyMap(),
    /** Flag names of android.content.Intent, such as FLAG_ACTIVITY_CLEAR_TOP, or whole numbers. */
    val flags: List<Any> = emptyList(),
) {
    /** [value] has the Kotlin type of [type]: String, Int, Long, Float, Double, Boolean or a List of one of them. */
    data class Extra(val type: String, val value: Any)

    companion object {
        const val ACTIVITY = "activity"
        const val SERVICE = "service"
        const val BROADCAST = "broadcast"
        val TARGETS = listOf(ACTIVITY, SERVICE, BROADCAST)
        val EXTRA_TYPES = listOf("string", "int", "long", "float", "double", "boolean", "uri",
            "string_array", "int_array", "long_array", "string_list")
        val KEYS = listOf("target", "action", "data", "type", "categories", "component", "extras", "extra_types", "flags")
        private val CLASS = Regex("""\.?[A-Za-z_][A-Za-z0-9_$]*(\.[A-Za-z0-9_$]+)*""")
        private val FLAG = Regex("""FLAG_[A-Z0-9_]+""")

        /** JSON schema of the arguments, shown by list_intents. */
        fun schema(): Map<String, Any> = mapOf(
            "type" to "object",
            "properties" to linkedMapOf(
                "target" to mapOf("type" to "string", "enum" to TARGETS, "description" to "What to start. Default activity"),
                "action" to mapOf("type" to "string", "description" to "Intent action, such as android.intent.action.VIEW"),
                "data" to mapOf("type" to "string", "description" to "Data URI, such as google.navigation:q=Berlin"),
                "type" to mapOf("type" to "string", "description" to "MIME type"),
                "categories" to mapOf("type" to "array", "items" to mapOf("type" to "string")),
                "component" to mapOf("type" to "string", "description" to "Class in this app, full or starting with a dot"),
                "extras" to mapOf("type" to "object", "description" to "Extras by key: text, number, boolean or an array of them"),
                "extra_types" to mapOf("type" to "object", "description" to "Optional type per extra key: " + EXTRA_TYPES.joinToString()),
                "flags" to mapOf("type" to "array", "items" to mapOf("type" to listOf("string", "integer")),
                    "description" to "Intent flag names such as FLAG_ACTIVITY_CLEAR_TOP, or numbers")),
            "additionalProperties" to false)

        /** The parsed intent, or the first problem. Paths are relative to the args object. */
        fun parse(args: Map<String, Any?>): Pair<RawIntent?, Problem?> {
            fun bad(path: String, message: String) = null to Problem("bad_args", message, "args.$path")
            args.keys.firstOrNull { it !in KEYS }?.let { return bad(it, "Unknown argument '$it'. Allowed: ${KEYS.joinToString()}") }
            fun text(key: String, max: Int): Any? {
                val v = args[key] ?: return null
                if (v !is String || v.isEmpty() || v.length > max) return Problem("bad_args", "'$key' must be text of 1 to $max characters", "args.$key")
                return v
            }
            val fields = linkedMapOf<String, String?>()
            for ((key, max) in listOf("target" to 20, "action" to 300, "data" to 2000, "type" to 200, "component" to 300)) {
                when (val v = text(key, max)) { is Problem -> return null to v; else -> fields[key] = v as String? }
            }
            val target = fields["target"] ?: ACTIVITY
            if (target !in TARGETS) return bad("target", "'target' must be one of: ${TARGETS.joinToString()}")
            fields["component"]?.let { if (!CLASS.matches(it)) return bad("component", "'component' must be a class name of the app, such as .MainActivity") }

            val categories = when (val v = args["categories"]) {
                null -> emptyList()
                is List<*> -> v.map { (it as? String)?.takeIf { s -> s.isNotEmpty() && s.length <= 300 } ?: return bad("categories", "'categories' must be a list of texts") }
                else -> return bad("categories", "'categories' must be a list of texts")
            }
            val flags = when (val v = args["flags"]) {
                null -> emptyList()
                is List<*> -> v.map {
                    when {
                        it is String && FLAG.matches(it) -> it
                        it is Number && it.toDouble() % 1.0 == 0.0 && it.toDouble() in Int.MIN_VALUE.toDouble()..Int.MAX_VALUE.toDouble() -> it.toInt()
                        else -> return bad("flags", "'flags' must list Intent flag names such as FLAG_ACTIVITY_CLEAR_TOP, or whole numbers")
                    }
                }
                else -> return bad("flags", "'flags' must be a list")
            }
            val types = when (val v = args["extra_types"]) {
                null -> emptyMap<String, String>()
                is Map<*, *> -> v.entries.associate { (k, t) ->
                    if (k !is String || t !is String || t !in EXTRA_TYPES)
                        return bad("extra_types", "Each extra type must be one of: ${EXTRA_TYPES.joinToString()}")
                    k to t
                }
                else -> return bad("extra_types", "'extra_types' must be an object")
            }
            val raw = when (val v = args["extras"]) {
                null -> emptyMap<String, Any?>()
                is Map<*, *> -> v.entries.associate { (k, x) -> (k as? String ?: return bad("extras", "Extra keys must be text")) to x }
                else -> return bad("extras", "'extras' must be an object")
            }
            types.keys.firstOrNull { it !in raw }?.let { return bad("extra_types.$it", "No extra '$it' to give a type to") }
            val extras = linkedMapOf<String, Extra>()
            for ((key, value) in raw) {
                if (key.isEmpty() || key.length > 300) return bad("extras", "Extra keys must be text of 1 to 300 characters")
                extras[key] = extra(value, types[key]) ?: return bad("extras.$key",
                    if (types[key] != null) "Extra '$key' cannot be read as ${types[key]}" else "Extra '$key' must be text, a number, a boolean or an array of one of them")
            }
            return RawIntent(target, fields["action"], fields["data"], fields["type"], categories, fields["component"], extras, flags) to null
        }

        private fun whole(v: Any?): Long? = when (v) {
            is Number -> v.toDouble().takeIf { it % 1.0 == 0.0 && it in Long.MIN_VALUE.toDouble()..Long.MAX_VALUE.toDouble() }?.toLong()
            is String -> v.toLongOrNull()
            else -> null
        }
        private fun real(v: Any?): Double? = when (v) { is Number -> v.toDouble(); is String -> v.toDoubleOrNull(); else -> null }
        private fun int(v: Any?): Int? = whole(v)?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

        /** Convert one extra to [type], or infer the type when none is given. */
        internal fun extra(value: Any?, type: String?): Extra? = when (type) {
            null -> when (value) {
                is String -> Extra("string", value)
                is Boolean -> Extra("boolean", value)
                is Number -> int(value)?.let { Extra("int", it) } ?: whole(value)?.let { Extra("long", it) } ?: Extra("double", value.toDouble())
                is List<*> -> when {
                    value.all { it is String } -> Extra("string_array", value.map { it as String })
                    value.isNotEmpty() && value.all { it is Number && int(it) != null } -> Extra("int_array", value.map { int(it)!! })
                    value.isNotEmpty() && value.all { it is Number && whole(it) != null } -> Extra("long_array", value.map { whole(it)!! })
                    else -> null
                }
                else -> null
            }
            "string", "uri" -> (value as? String)?.let { Extra(type, it) }
            "int" -> int(value)?.let { Extra(type, it) }
            "long" -> whole(value)?.let { Extra(type, it) }
            "float" -> real(value)?.let { Extra(type, it.toFloat()) }
            "double" -> real(value)?.let { Extra(type, it) }
            "boolean" -> when (value) { is Boolean -> value; "true" -> true; "false" -> false; else -> null }?.let { Extra(type, it) }
            "string_array", "string_list" -> (value as? List<*>)?.takeIf { l -> l.all { it is String } }?.let { l -> Extra(type, l.map { it as String }) }
            "int_array" -> (value as? List<*>)?.map { int(it) ?: return null }?.let { Extra(type, it) }
            "long_array" -> (value as? List<*>)?.map { whole(it) ?: return null }?.let { Extra(type, it) }
            else -> null
        }
    }
}
