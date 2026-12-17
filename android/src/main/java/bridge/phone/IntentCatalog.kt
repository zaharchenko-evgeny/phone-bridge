package bridge.phone

import android.app.KeyguardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings

/**
 * Intents of enabled apps. An app is enabled when it is approved under Apps, either for its direct
 * actions or for screen controls. Each app offers the standard kinds it handles, every exported,
 * unprotected screen this phone finds in it, and "<package>/intent": any intent the caller describes,
 * pinned to that package. The intent filters each app declares are read from its manifest.
 */
class IntentCatalog(private val context: Context, private val catalog: ToolCatalog = ToolCatalog(context)) {
    private val pm = context.packageManager
    private val screens = ScreenApps(context)
    private val manifests = ManifestIntents(context)

    /** Declared intent filters of [pkg], compact, for list_intents with an app. */
    fun filters(pkg: String): List<Map<String, Any?>> = ManifestIntents.describe(pkg, manifests.read(pkg))

    data class Entry(val id: String, val app: String, val pkg: String, val kind: IntentKind, val title: String = kind.title)

    /** Enabled apps by package, with the label the user sees. */
    fun enabledApps(): Map<String, String> {
        val direct = catalog.apps().filter(catalog::approved).associate { it.target to it.name }
        val screen = screens.installed().filter(screens::approved).associate { it.key to it.label }
        return direct + screen
    }

    private val settingsPages = mapOf(
        "main" to Settings.ACTION_SETTINGS, "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS, "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS, "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "battery" to Intent.ACTION_POWER_USAGE_SUMMARY, "notifications" to Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS,
        "apps" to Settings.ACTION_APPLICATION_SETTINGS, "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "date" to Settings.ACTION_DATE_SETTINGS, "language" to Settings.ACTION_LOCALE_SETTINGS,
        "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS, "security" to Settings.ACTION_SECURITY_SETTINGS,
        "network" to Settings.ACTION_WIRELESS_SETTINGS, "airplane" to Settings.ACTION_AIRPLANE_MODE_SETTINGS,
        "nfc" to Settings.ACTION_NFC_SETTINGS, "data_usage" to Settings.ACTION_DATA_USAGE_SETTINGS)

    /** Exported screens of [pkg] that need no permission, by class name, with their labels. */
    fun screens(pkg: String): Map<String, String> = runCatching {
        pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES).activities.orEmpty()
            .filter { it.exported && it.enabled && it.permission == null }
            .associate { a ->
                a.name to (a.loadLabel(pm).toString().filterNot { it.isISOControl() }.trim().take(60)
                    .takeIf { it.isNotBlank() && a.labelRes != 0 } ?: a.name.substringAfterLast('.'))
            }
    }.getOrDefault(emptyMap())

    private fun build(pkg: String, kind: IntentKind, args: Map<String, Any> = emptyMap(), screen: String? = null): Intent? = when (kind.kind) {
        "set_timer" -> Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, ((args["minutes"] as? Int) ?: 1) * 60)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            (args["label"] as? String)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        }
        "set_alarm" -> Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, (args["hour"] as? Int) ?: 0)
            putExtra(AlarmClock.EXTRA_MINUTES, (args["minutes"] as? Int) ?: 0)
            putExtra(AlarmClock.EXTRA_SKIP_UI, true)
            (args["label"] as? String)?.let { putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        }
        "show_alarms" -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
        "show_timers" -> Intent(AlarmClock.ACTION_SHOW_TIMERS)
        "web_search" -> Intent(Intent.ACTION_WEB_SEARCH).putExtra("query", (args["query"] as? String) ?: "")
        "new_event" -> Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, (args["title"] as? String) ?: "")
        "take_photo" -> Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
        "open_app" -> pm.getLaunchIntentForPackage(pkg)
        "share_text" -> Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, (args["text"] as? String) ?: "x")
        "send_sms" -> Intent(Intent.ACTION_SENDTO, Uri.fromParts("smsto", (args["to"] as? String) ?: "1", null))
            .apply { (args["text"] as? String)?.let { putExtra("sms_body", it) } }
        "send_email" -> Intent(Intent.ACTION_SENDTO, Uri.fromParts("mailto", (args["to"] as? String) ?: "a@b.c", null)).apply {
            (args["subject"] as? String)?.let { putExtra(Intent.EXTRA_SUBJECT, it) }
            (args["text"] as? String)?.let { putExtra(Intent.EXTRA_TEXT, it) }
        }
        "dial" -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", (args["number"] as? String) ?: "1", null))
        "open_url" -> Intent(Intent.ACTION_VIEW, Uri.parse((args["url"] as? String) ?: "https://example.org"))
            .addCategory(Intent.CATEGORY_BROWSABLE)
        "show_map" -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=" + Uri.encode((args["query"] as? String) ?: "x")))
        "add_contact" -> Intent(ContactsContract.Intents.Insert.ACTION).setType(ContactsContract.RawContacts.CONTENT_TYPE).apply {
            putExtra(ContactsContract.Intents.Insert.NAME, (args["name"] as? String) ?: "")
            (args["phone"] as? String)?.let { putExtra(ContactsContract.Intents.Insert.PHONE, it) }
        }
        "play_music" -> Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH)
            .putExtra(android.app.SearchManager.QUERY, (args["query"] as? String) ?: "")
        "record_video" -> Intent(MediaStore.INTENT_ACTION_VIDEO_CAMERA)
        "open_settings" -> settingsPages[(args["page"] as? String) ?: "main"]?.let(::Intent)
        IntentKinds.SCREEN -> screen?.takeIf { it in screens(pkg) }?.let { Intent(Intent.ACTION_MAIN).setComponent(ComponentName(pkg, it)) }
        else -> null
    }?.setPackage(pkg)

    private fun resolves(intent: Intent, pkg: String) =
        intent.resolveActivity(pm)?.packageName == pkg

    /**
     * Every standard kind each enabled app handles, optionally only apps passing [allowed]. With
     * [withScreens] also every exported screen, at most [MAX_SCREENS] per app.
     */
    fun list(allowed: (String) -> Boolean = { true }, withScreens: Boolean = false): List<Entry> = enabledApps()
        .filterKeys(allowed)
        .flatMap { (pkg, label) ->
            val kinds = IntentKinds.all.values.filter { it.kind != IntentKinds.SCREEN && it.kind != IntentKinds.RAW }.mapNotNull { kind ->
                build(pkg, kind)?.takeIf { resolves(it, pkg) }?.let { Entry("$pkg/${kind.kind}", label, pkg, kind) }
            }
            val screenKind = IntentKinds.all.getValue(IntentKinds.SCREEN)
            val raw = Entry("$pkg/${IntentKinds.RAW}", label, pkg, IntentKinds.all.getValue(IntentKinds.RAW))
            kinds + raw + if (!withScreens) emptyList() else screens(pkg).entries.sortedBy { it.value.lowercase() }.take(MAX_SCREENS)
                .map { (name, title) -> Entry("$pkg/${IntentKinds.SCREEN}:$name", label, pkg, screenKind, title) }
        }

    /** Compact listing. Screens carry no args. Without screens, the count of screens per app is given. */
    fun describe(entries: List<Entry>, screenCounts: Map<String, Int> = emptyMap()): MutableMap<String, Any?> = linkedMapOf<String, Any?>(
        "intents" to entries.map {
            if (it.kind.kind == IntentKinds.SCREEN) linkedMapOf("id" to it.id, "app" to it.app, "title" to it.title)
            else linkedMapOf("id" to it.id, "app" to it.app, "title" to it.title, "effect" to it.kind.effect, "args" to it.kind.schema())
        }).apply {
        if (screenCounts.isNotEmpty()) {
            put("screens", screenCounts)
            put("hint", "Call list_intents with app set to see each app's screens as open_screen intents and the intent filters it declares, for its <package>/intent id")
        }
    }

    /** Validate and launch. Launched means Android accepted the intent, not that the app finished the work. */
    fun call(id: String, rawArgs: Map<String, Any?>, allowed: (String) -> Boolean, launcher: Context = context): ToolResult {
        val (pkg, kind, screen) = IntentKinds.split(id)
            ?: return ToolResult.fail("not_found", "Unknown intent id '$id'. Call list_intents for valid ids")
        if (!allowed(pkg) || pkg !in enabledApps())
            return ToolResult.fail("not_allowed", "App $pkg is not enabled for this caller. Enable it under Apps")
        val (args, problem) = IntentKinds.check(kind, rawArgs)
        if (problem != null) return ToolResult(false, problem = problem)
        if (kind.kind == IntentKinds.RAW) return start(id, pkg, args!!.getValue(IntentKinds.RAW) as RawIntent, launcher)
        val intent = build(pkg, kind, args!!, screen)?.takeIf { resolves(it, pkg) }
            ?: return ToolResult.fail("not_supported",
                if (screen != null) "${enabledApps()[pkg]} has no open screen $screen. Call list_intents with app set"
                else "${enabledApps()[pkg]} does not handle ${kind.kind}")
        return try {
            launcher.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            ToolResult(true, mapOf("status" to "launched", "intent" to id, "app" to enabledApps()[pkg]))
        } catch (e: Exception) {
            ToolResult.fail("launch_failed", "Android refused to start ${kind.kind}: ${e.javaClass.simpleName}")
        }
    }

    /** Build [spec] for [pkg] and hand it to Android. Android alone decides whether it may start. */
    private fun start(id: String, pkg: String, spec: RawIntent, launcher: Context): ToolResult {
        val intent = try { build(pkg, spec) } catch (e: Exception) {
            return ToolResult.fail("bad_args", e.message ?: "The intent could not be built")
        }
        val app = enabledApps()[pkg]
        return try {
            val started = when (spec.target) {
                RawIntent.SERVICE -> launcher.startService(intent)?.flattenToShortString()
                RawIntent.BROADCAST -> { launcher.sendBroadcast(intent); null }
                else -> {
                    val target = intent.resolveActivity(pm)?.flattenToShortString()
                    launcher.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); target
                }
            }
            if (spec.target == RawIntent.SERVICE && started == null)
                return ToolResult.fail("not_supported", "$app has no service for this intent")
            ToolResult(true, linkedMapOf<String, Any?>("status" to "launched", "intent" to id, "app" to app, "target" to spec.target)
                .apply { started?.let { put("component", it) } })
        } catch (e: android.content.ActivityNotFoundException) {
            ToolResult.fail("not_supported", "$app has no activity for this intent. Call list_intents with app set to see its filters")
        } catch (e: SecurityException) {
            ToolResult.fail("denied_by_android", "Android refused the intent: ${e.message?.take(300)}")
        } catch (e: IllegalStateException) {
            ToolResult.fail("denied_by_android", "Android refused to start the ${spec.target} now: ${e.message?.take(300)}")
        } catch (e: Exception) {
            ToolResult.fail("launch_failed", "Android refused the intent: ${e.javaClass.simpleName}")
        }
    }

    private fun build(pkg: String, spec: RawIntent): Intent = Intent().apply {
        spec.action?.let { action = it }
        val uri = spec.data?.let(Uri::parse)
        when {
            uri != null && spec.type != null -> setDataAndType(uri, spec.type)
            uri != null -> data = uri
            spec.type != null -> type = spec.type
        }
        spec.categories.forEach(::addCategory)
        setPackage(pkg)
        spec.component?.let { component = ComponentName(pkg, if (it.startsWith(".")) pkg + it else it) }
        for ((key, extra) in spec.extras) {
            @Suppress("UNCHECKED_CAST")
            when (extra.type) {
                "string" -> putExtra(key, extra.value as String)
                "uri" -> putExtra(key, Uri.parse(extra.value as String))
                "int" -> putExtra(key, extra.value as Int)
                "long" -> putExtra(key, extra.value as Long)
                "float" -> putExtra(key, extra.value as Float)
                "double" -> putExtra(key, extra.value as Double)
                "boolean" -> putExtra(key, extra.value as Boolean)
                "string_array" -> putExtra(key, (extra.value as List<String>).toTypedArray())
                "string_list" -> putStringArrayListExtra(key, ArrayList(extra.value as List<String>))
                "int_array" -> putExtra(key, (extra.value as List<Int>).toIntArray())
                "long_array" -> putExtra(key, (extra.value as List<Long>).toLongArray())
            }
        }
        for (flag in spec.flags) addFlags(when (flag) {
            is Int -> flag
            else -> runCatching { Intent::class.java.getField(flag as String).getInt(null) }
                .getOrElse { throw IllegalArgumentException("Unknown intent flag $flag") }
        })
    }

    companion object { const val MAX_SCREENS = 80 }
}
