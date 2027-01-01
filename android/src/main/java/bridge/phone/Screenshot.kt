package bridge.phone

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.util.Base64
import android.view.Display
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume

/** A picture of one app window. It stays in memory only: never in a file, a log or the history. */
object Screenshot {
    /** With Base64 and the element list, one answer stays below 1 MiB, a common WebSocket message limit. */
    private const val MAX_BYTES = 600_000

    /** The display as Android shows it. Windows that forbid screenshots are black in it. Null when Android refuses. */
    @RequiresApi(Build.VERSION_CODES.R)
    suspend fun take(service: AccessibilityService): Bitmap? {
        repeat(3) {
            var error = 0
            val shot = suspendCancellableCoroutine<AccessibilityService.ScreenshotResult?> { cont ->
                service.takeScreenshot(Display.DEFAULT_DISPLAY, service.mainExecutor, object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(result: AccessibilityService.ScreenshotResult) {
                        if (cont.isActive) cont.resume(result) else result.hardwareBuffer.close()
                    }
                    override fun onFailure(code: Int) { error = code; if (cont.isActive) cont.resume(null) }
                })
            }
            if (shot != null) return withContext(Dispatchers.Default) {
                shot.hardwareBuffer.use { buffer ->
                    val hardware = Bitmap.wrapHardwareBuffer(buffer, shot.colorSpace)
                    hardware?.copy(Bitmap.Config.ARGB_8888, false).also { hardware?.recycle() }
                }
            }
            // Android allows about three screenshots per second.
            if (error != AccessibilityService.ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) return null
            delay(350)
        }
        return null
    }

    /** Cuts out the app's window, scales it into [space], paints [hidden] black and returns a Base64 JPEG. */
    suspend fun encode(display: Bitmap, space: ViewSpace, hidden: List<Box>): String? = withContext(Dispatchers.Default) {
        val out = Bitmap.createBitmap(space.width, space.height, Bitmap.Config.ARGB_8888)
        try {
            Canvas(out).apply {
                drawColor(Color.BLACK)
                scale(space.factor, space.factor)
                translate(-space.box.left.toFloat(), -space.box.top.toFloat())
                drawBitmap(display, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
                val black = Paint().apply { color = Color.BLACK }
                for (b in hidden) drawRect(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat(), black)
            }
            for (quality in listOf(70, 40, 20)) {
                val bytes = ByteArrayOutputStream().also { out.compress(Bitmap.CompressFormat.JPEG, quality, it) }
                if (bytes.size() <= MAX_BYTES) return@withContext Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP)
            }
            null
        } finally { out.recycle() }
    }
}
