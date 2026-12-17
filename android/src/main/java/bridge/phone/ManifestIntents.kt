package bridge.phone

import android.content.Context
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.content.res.XmlResourceParser
import org.xmlpull.v1.XmlPullParser

/**
 * Intent filters of an installed app, read from the app's own AndroidManifest.xml on this phone.
 * PackageManager tells which components exist and are exported, but not their filters, so the phone
 * opens the compiled manifest of the app's APK and reads every <intent-filter> of its activities,
 * activity aliases, services and receivers. Extras are never declared in a manifest.
 */
class ManifestIntents(private val context: Context) {

    data class Filter(val actions: List<String>, val categories: List<String>, val data: List<String>)
    data class Component(val type: String, val name: String, val title: String?, val permission: String?, val filters: List<Filter>)

    /** Exported components of [pkg] that declare at least one filter, at most [MAX_COMPONENTS]. Empty when unreadable. */
    fun read(pkg: String): List<Component> = runCatching { parse(pkg) }.getOrDefault(emptyList())

    private fun parse(pkg: String): List<Component> {
        val pm = context.packageManager
        @Suppress("DEPRECATION")
        val info = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES
            or PackageManager.GET_RECEIVERS)
        val known = HashMap<String, Pair<String, ComponentInfo>>()
        info.activities.orEmpty().forEach { known[it.name] = "activity" to it }
        info.services.orEmpty().forEach { known[it.name] = "service" to it }
        info.receivers.orEmpty().forEach { known[it.name] = "receiver" to it }

        val app = context.createPackageContext(pkg, 0)
        val parser = app.assets.openXmlResourceParser("AndroidManifest.xml")
        val out = mutableListOf<Component>()
        parser.use { p ->
            var current: String? = null
            var filters = mutableListOf<Filter>()
            var actions = mutableListOf<String>(); var categories = mutableListOf<String>(); var data = mutableListOf<String>()
            var inFilter = false
            while (true) {
                val event = p.next()
                if (event == XmlPullParser.END_DOCUMENT) break
                if (event == XmlPullParser.START_TAG) when (p.name) {
                    "manifest" -> if (p.getAttributeValue(null, "package").let { it != null && it != pkg }) return emptyList()
                    "activity", "activity-alias", "service", "receiver" -> {
                        current = attr(p, app, "name")?.let { full(pkg, it) }; filters = mutableListOf()
                    }
                    "intent-filter" -> if (current != null) {
                        inFilter = true; actions = mutableListOf(); categories = mutableListOf(); data = mutableListOf()
                    }
                    "action" -> if (inFilter) attr(p, app, "name")?.let(actions::add)
                    "category" -> if (inFilter) attr(p, app, "name")?.let(categories::add)
                    "data" -> if (inFilter) data(p, app)?.let(data::add)
                }
                if (event == XmlPullParser.END_TAG) when (p.name) {
                    "intent-filter" -> if (inFilter) { inFilter = false; filters.add(Filter(actions, categories, data)) }
                    "activity", "activity-alias", "service", "receiver" -> {
                        val name = current; current = null
                        val (type, ci) = known[name] ?: continue
                        if (!ci.exported || filters.isEmpty() || out.size >= MAX_COMPONENTS) continue
                        val title = ci.loadLabel(pm).toString().filterNot { it.isISOControl() }.trim().take(60)
                            .takeIf { it.isNotBlank() && ci.labelRes != 0 }
                        val permission = (ci as? android.content.pm.ServiceInfo)?.permission
                            ?: (ci as? android.content.pm.ActivityInfo)?.permission
                        out.add(Component(if (p.name == "activity-alias") "activity" else type, name!!, title, permission, filters))
                    }
                }
            }
        }
        return out
    }

    /** One <data> element, written compactly: scheme://host:port/path, with * for a prefix and ~ for a pattern. */
    private fun data(p: XmlResourceParser, app: Context): String? {
        val scheme = attr(p, app, "scheme"); val host = attr(p, app, "host"); val port = attr(p, app, "port")
        val path = attr(p, app, "path") ?: attr(p, app, "pathPrefix")?.let { "$it*" }
            ?: attr(p, app, "pathSuffix")?.let { "*$it" } ?: attr(p, app, "pathPattern")?.let { "~$it" }
            ?: attr(p, app, "pathAdvancedPattern")?.let { "~$it" }
        val mime = attr(p, app, "mimeType")
        val uri = buildString {
            if (scheme != null) append(scheme).append(':')
            if (host != null) append("//").append(host)
            if (port != null) append(':').append(port)
            if (path != null) append(path)
        }
        return listOfNotNull(uri.ifEmpty { null }, mime?.let { "mime:$it" }).joinToString(" ").ifEmpty { null }
    }

    /** An android: attribute by name, with string references resolved in the app's resources. */
    private fun attr(p: XmlResourceParser, app: Context, name: String): String? {
        for (i in 0 until p.attributeCount) {
            val byName = p.getAttributeName(i) == name && (p.getAttributeNamespace(i) == ANDROID || p.getAttributeNamespace(i).isNullOrEmpty())
            if (!byName && p.getAttributeNameResource(i) != ATTRS[name]) continue
            val raw = p.getAttributeValue(i) ?: return null
            if (raw.startsWith("@")) {
                val id = p.getAttributeResourceValue(i, 0)
                return if (id == 0) null else runCatching { app.resources.getString(id) }.getOrNull()
            }
            return raw
        }
        return null
    }

    private fun full(pkg: String, name: String) = when {
        name.startsWith(".") -> pkg + name
        '.' !in name -> "$pkg.$name"
        else -> name
    }

    companion object {
        const val MAX_COMPONENTS = 300
        private const val ANDROID = "http://schemas.android.com/apk/res/android"
        private val ATTRS = mapOf(
            "name" to android.R.attr.name, "scheme" to android.R.attr.scheme, "host" to android.R.attr.host,
            "port" to android.R.attr.port, "path" to android.R.attr.path, "pathPrefix" to android.R.attr.pathPrefix,
            "pathPattern" to android.R.attr.pathPattern, "mimeType" to android.R.attr.mimeType,
            "pathSuffix" to android.R.attr.pathSuffix, "pathAdvancedPattern" to android.R.attr.pathAdvancedPattern)

        /** Compact form for list_intents. Components are written relative to the package when they can be. */
        fun describe(pkg: String, components: List<Component>): List<Map<String, Any?>> = components.map { c ->
            linkedMapOf<String, Any?>("type" to c.type,
                "component" to if (c.name.startsWith("$pkg.")) c.name.removePrefix(pkg) else c.name).apply {
                c.title?.let { put("title", it) }
                c.permission?.let { put("permission", it) }
                put("filters", c.filters.map { f ->
                    linkedMapOf<String, Any?>().apply {
                        if (f.actions.isNotEmpty()) put("actions", f.actions)
                        if (f.categories.isNotEmpty()) put("categories", f.categories)
                        if (f.data.isNotEmpty()) put("data", f.data)
                    }
                })
            }
        }
    }
}
