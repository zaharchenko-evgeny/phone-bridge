package bridge.phone

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import kotlinx.coroutines.delay

/**
 * Optional "Always on" mode for hands-free agent work. While the agent connection runs, the screen stays on,
 * so it does not time out and lock. When a screen task arrives with the screen off, the phone wakes it and
 * dismisses a keyguard that needs no credential (no secure lock, or Smart Lock keeps the phone unlocked).
 * It never bypasses a secure lock: when Android reports the device as locked, screen tasks still fail.
 */
object AlwaysOn {
    private const val KEY = "always_on"
    private fun prefs(context: Context) = context.getSharedPreferences("access", Context.MODE_PRIVATE)
    fun enabled(context: Context) = prefs(context).getBoolean(KEY, false)

    fun set(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(KEY, on).apply()
        refresh(context)
    }

    /** Keep the screen on only while the owner's agent connection is running and the mode is on. */
    fun refresh(context: Context) {
        ScreenService.keepScreenOn = enabled(context) && AgentLink.running
    }

    private fun locked(context: Context) = context.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false
    private fun usable(context: Context) = !locked(context) &&
        context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    /**
     * Make the screen usable for Accessibility before a screen task. Returns quickly when it already is,
     * when the mode is off or when a secure lock is in place. Waits at most [WAIT_MS] for the wake to finish.
     */
    suspend fun wake(context: Context): Boolean {
        if (usable(context)) return true
        if (!enabled(context) || locked(context)) return false
        if (!ScreenService.launch(Intent(context, WakeActivity::class.java))) return false
        val until = System.currentTimeMillis() + WAIT_MS
        while (System.currentTimeMillis() < until) {
            delay(100)
            if (usable(context)) {
                delay(300) // let the previous app return to the front before the task looks at it
                return true
            }
        }
        return usable(context)
    }

    private const val WAIT_MS = 3000L
}

/** A transparent screen that turns the display on, dismisses an insecure keyguard and closes itself. */
class WakeActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val keyguard = getSystemService(KeyguardManager::class.java)
        // Only dismiss when no credential is needed. A secure lock would show the bouncer, which we never do.
        if (keyguard != null && keyguard.isKeyguardLocked && !keyguard.isDeviceLocked) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() = finish()
                override fun onDismissError() = finish()
                override fun onDismissCancelled() = finish()
            })
            main.postDelayed({ finish() }, 2500)
        } else main.postDelayed({ finish() }, 300)
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
