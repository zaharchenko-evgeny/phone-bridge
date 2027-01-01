package bridge.phone

import android.content.Context

/**
 * Owner settings of Live mode: an OpenAI key sealed by Android Keystore, a model name, and one switch per app
 * (in [ScreenApps], pinned to the same installed app as its approval). Off until the owner sets all of them.
 */
class LiveMode(context: Context) : LiveAccess {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("live-v1", Context.MODE_PRIVATE)

    val hasKey get() = prefs.contains("key")
    val model get() = prefs.getString("model", null) ?: LiveDriver.MODEL

    fun setKey(key: String): Boolean = KEY.matches(key) &&
        runCatching { prefs.edit().putString("key", DeviceKey.seal(LiveDriver.ORIGIN, key)).commit() }.getOrDefault(false)
    fun setModel(name: String): Boolean = NAME.matches(name) && prefs.edit().putString("model", name).commit()
    fun forget() { prefs.edit().remove("key").commit() }

    private fun key() = prefs.getString("key", null)?.let { runCatching { DeviceKey.open(LiveDriver.ORIGIN, it) }.getOrNull() }

    override fun configured() = hasKey && ScreenApps(app).let { apps -> apps.installed().any(apps::live) }

    override fun driver(target: ScreenTarget): Driver? {
        if (!hasKey || !ScreenApps(app).live(target)) return null
        return key()?.let { LiveDriver(it, model, target.label) }
    }

    companion object {
        val KEY = Regex("sk-[A-Za-z0-9_-]{20,300}")
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{1,80}")
        const val DISCLOSURE = "In Live mode a cloud model works in this app. During a task, everything the app shows " +
            "(names, messages, one-time codes, field contents) is sent to OpenAI with your key, and you pay for it. " +
            "Password fields are never read. The model may write its own text, and may press buttons that send, buy or " +
            "delete. Agents you connected use Live in this app too."
    }
}
