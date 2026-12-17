package bridge.phone

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.widget.Toast

// Diagnostic capture only. No image leaves the reader or enters the model.
class ProjectionProbe : Service() {
    companion object {
        var outcome: String? = null
            private set
    }
    private val handler = Handler(Looper.getMainLooper())
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var received = false
    override fun onBind(intent: Intent?) = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val token = intent?.getParcelableExtra<Intent>("data")
        if (token == null || projection != null || android.os.Build.VERSION.SDK_INT < 34) {
            stopSelf()
            return START_NOT_STICKY
        }
        outcome = null
        try {
            val id = "screen-test"
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(
                NotificationChannel(id, "Screen capture test", NotificationManager.IMPORTANCE_LOW))
            val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionProbe::class.java),
                PendingIntent.FLAG_IMMUTABLE)
            val note = Notification.Builder(this, id).setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("Screen capture test · up to 10 seconds")
                .setContentText("Tap to stop").setContentIntent(stop).setOngoing(true).build()
            startForeground(23, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            val capture = getSystemService(MediaProjectionManager::class.java)
                ?.getMediaProjection(Activity.RESULT_OK, token) ?: error("No projection")
            projection = capture
            capture.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { stopSelf() }
            }, handler)
            val images = ImageReader.newInstance(240, 480, PixelFormat.RGBA_8888, 2)
            reader = images
            images.setOnImageAvailableListener({ source ->
                if (source !== reader) return@setOnImageAvailableListener
                source.acquireLatestImage()?.use { received = true }
            }, handler)
            display = capture.createVirtualDisplay("Phone Bridge", 240, 480,
                resources.displayMetrics.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                images.surface, null, handler)
            handler.postDelayed({ stopSelf() }, 10000)
        } catch (_: RuntimeException) { stopSelf() }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        display?.release()
        reader?.close()
        reader = null
        projection?.stop()
        outcome = if (received) "Frame received. Capture stopped." else "Stopped without receiving a frame."
        Toast.makeText(this, outcome, Toast.LENGTH_LONG).show()
        super.onDestroy()
    }
}
