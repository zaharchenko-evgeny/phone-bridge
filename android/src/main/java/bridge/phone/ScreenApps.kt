package bridge.phone

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Base64
import java.security.MessageDigest

/**
 * Only foreground launcher components approved locally can become session targets. Any launcher app
 * can be approved, system apps included, except Phone Bridge itself: an agent must never reach the
 * screens where its own grants are approved. System apps are marked sensitive and need a confirmation.
 */
class ScreenApps(private val context: Context) {
    private val pm = context.packageManager
    private val prefs = context.getSharedPreferences("screen-v1", Context.MODE_PRIVATE)
    private val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    private val excluded = setOf(context.packageName)
    /** System apps and apps that can call, message, pay, install or change device settings. */
    fun sensitive(pkg: String): Boolean = pkg in SENSITIVE || runCatching {
        pm.getApplicationInfo(pkg, 0).flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0 &&
            pkg.startsWith("com.android.") && pkg != "com.android.deskclock" && pkg != "com.android.calculator2"
    }.getOrDefault(false)
    private fun identity(pkg: String): String? = runCatching {
        val info = pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
        val signatures = info.signingInfo?.apkContentsSigners ?: return null
        if (signatures.isEmpty()) return null
        val hash = signatures.map { Base64.encodeToString(MessageDigest.getInstance("SHA-256")
            .digest(it.toByteArray()), Base64.NO_WRAP) }.sorted().joinToString(".")
        "${info.firstInstallTime}:$hash"
    }.getOrNull()
    fun installed(): List<ScreenTarget> {
        return pm.queryIntentActivities(launcher, 0).filter {
            val a = it.activityInfo
            a.exported && a.enabled && a.applicationInfo.enabled && a.packageName !in excluded && a.permission == null
        }.map {
            val name = it.loadLabel(pm).toString().filterNot { c -> c.isISOControl() || c.category == CharCategory.FORMAT }.trim().take(64)
            ScreenTarget(it.activityInfo.packageName, name)
        }.distinctBy { it.key }.filter { it.label.isNotBlank() }
    }
    fun approved(target: ScreenTarget): Boolean {
        val stored = prefs.getString(target.key, null) ?: return false
        return stored == identity(target.key)
    }
    fun targets() = if (ScreenService.ready) installed().filter(::approved) else emptyList()
    fun set(target: ScreenTarget, on: Boolean): Boolean {
        val stamp = if (on) identity(target.key) ?: return false else null
        // Turning screen access off also stops sharing, so allowing the app again starts private.
        if (!prefs.edit().putString(target.key, stamp).apply { if (!on) remove(SHARED + target.key) }.commit()) return false
        if (!on) ScreenService.stopFor(target.key)
        return true
    }
    /** Whether agents may see this app's screen. Pinned to the installed app like the approval itself. */
    fun shared(target: ScreenTarget): Boolean {
        val stored = prefs.getString(SHARED + target.key, null) ?: return false
        return approved(target) && stored == identity(target.key)
    }
    fun setShared(target: ScreenTarget, on: Boolean): Boolean {
        if (on && !approved(target)) return false
        val stamp = if (on) identity(target.key) ?: return false else null
        if (!prefs.edit().putString(SHARED + target.key, stamp).commit()) return false
        if (!on) ScreenService.stopFor(target.key)
        return true
    }
    fun entry(target: ScreenTarget): Intent? {
        if (!approved(target) || target !in installed()) return null
        val info = pm.queryIntentActivities(Intent(launcher).setPackage(target.key), 0).firstOrNull {
            it.activityInfo.exported && it.activityInfo.enabled && it.activityInfo.permission == null
        }?.activityInfo ?: return null
        return Intent.makeMainActivity(ComponentName(target.key,info.name))
    }

    companion object {
        private const val SHARED = "shared:"
        const val DISCLOSURE = "Agents you connected can then see this app: its texts, field contents and screenshots, " +
            "including names, messages and one-time codes. All of it goes through your gateway to the agent and its provider. " +
            "The agent can also tap, swipe and write its own text here, and so send, buy or delete things. " +
            "Password fields are blacked out."
        val SENSITIVE = setOf("com.android.settings", "com.android.systemui", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.packageinstaller", "com.google.android.packageinstaller",
            "com.android.stk", "com.android.phone", "com.android.dialer", "com.google.android.dialer", "com.android.emergency",
            "com.android.vending", "com.android.messaging", "com.google.android.apps.messaging", "com.android.mms",
            "com.google.android.apps.walletnfcrel", "com.google.android.gms")
    }
}
