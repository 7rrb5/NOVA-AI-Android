package com.nova.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.WindowManager
import com.nova.ai.MainActivity
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.max

/**
 * User-consented, one-session Android screen capture.
 * Frames remain in the app-private cache and are never uploaded automatically.
 */
class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var workerHandler: Handler? = null
    private var callback: MediaProjection.Callback? = null
    private var cleaning = false
    private var lastFrameAt = 0L

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopCapture(stopProjection = true)
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = readResultData(intent)
        if (resultCode == 0 || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            startForegroundCompat()
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val activeProjection = manager.getMediaProjection(resultCode, resultData)
                ?: throw IllegalStateException("Android لم يمنح جلسة مشاركة الشاشة")
            projection = activeProjection
            worker = HandlerThread("NOVA-ScreenCapture").apply { start() }
            workerHandler = Handler(worker!!.looper)
            callback = object : MediaProjection.Callback() {
                override fun onStop() {
                    stopCapture(stopProjection = false)
                    stopSelf()
                }
            }
            activeProjection.registerCallback(callback!!, Handler(Looper.getMainLooper()))
            beginVirtualDisplay(activeProjection)
            isCapturing = true
        } catch (_: SecurityException) {
            stopCapture(stopProjection = true)
            stopSelf()
        } catch (_: Exception) {
            stopCapture(stopProjection = true)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun readResultData(intent: Intent?): Intent? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            intent.getParcelableExtra(EXTRA_RESULT_DATA)
        }
    }

    private fun beginVirtualDisplay(activeProjection: MediaProjection) {
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.getRealMetrics(metrics)
        val width = metrics.widthPixels.coerceAtLeast(1)
        val height = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.densityDpi.coerceAtLeast(1)
        val reader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ source -> captureLatestFrame(source, width, height) }, workerHandler)
        virtualDisplay = activeProjection.createVirtualDisplay(
            "NOVA Screen View",
            width,
            height,
            density,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            workerHandler
        )
    }

    private fun captureLatestFrame(source: ImageReader, width: Int, height: Int) {
        // Always drain ImageReader before rate limiting; otherwise its small queue can fill
        // and permanently stall future frame callbacks.
        var image: Image? = null
        try {
            image = source.acquireLatestImage() ?: return
            val now = SystemClock.elapsedRealtime()
            if (now - lastFrameAt < MIN_FRAME_INTERVAL_MS) return
            lastFrameAt = now
            val plane = image.planes.firstOrNull() ?: return
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            if (pixelStride <= 0 || rowStride < width * pixelStride) return
            val rowPadding = rowStride - pixelStride * width
            val paddedWidth = width + rowPadding / pixelStride
            val padded = Bitmap.createBitmap(paddedWidth, height, Bitmap.Config.ARGB_8888)
            val buffer: ByteBuffer = plane.buffer
            buffer.rewind()
            padded.copyPixelsFromBuffer(buffer)
            val cropped = Bitmap.createBitmap(padded, 0, 0, width, height)
            if (cropped !== padded) padded.recycle()
            val maxDimension = max(cropped.width, cropped.height)
            val output = if (maxDimension > MAX_DIMENSION) {
                val scale = MAX_DIMENSION.toFloat() / maxDimension.toFloat()
                Bitmap.createScaledBitmap(
                    cropped,
                    (cropped.width * scale).toInt().coerceAtLeast(1),
                    (cropped.height * scale).toInt().coerceAtLeast(1),
                    true
                ).also { if (it !== cropped) cropped.recycle() }
            } else cropped

            val bytes = ByteArrayOutputStream().use { stream ->
                output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
                stream.toByteArray()
            }
            output.recycle()
            if (bytes.size in 1..MAX_IMAGE_BYTES) writeLatestFrame(bytes)
        } catch (_: Exception) {
            // A transient frame error should not crash or restart the capture service.
        } finally {
            runCatching { image?.close() }
        }
    }

    private fun writeLatestFrame(bytes: ByteArray) {
        val folder = File(cacheDir, CACHE_FOLDER).apply { mkdirs() }
        val target = File(folder, CAPTURE_FILE)
        val temp = File(folder, "$CAPTURE_FILE.tmp")
        temp.writeBytes(bytes)
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: Exception) {
            if (target.exists()) target.delete()
            temp.renameTo(target)
        }
    }

    private fun startForegroundCompat() {
        val open = PendingIntent.getActivity(
            this, 520, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 521, Intent(this, ScreenCaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("NOVA يشاهد الشاشة")
            .setContentText("تُحفظ أحدث لقطة مؤقتًا على الجهاز. لا تُرسل إلى النموذج دون موافقتك.")
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "إيقاف المشاهدة", stop)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "NOVA Screen Capture", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Visible notice while the user-approved screen view is active." }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun stopCapture(stopProjection: Boolean) {
        if (cleaning) return
        cleaning = true
        isCapturing = false
        runCatching { imageReader?.setOnImageAvailableListener(null, null) }
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        val active = projection
        projection = null
        if (stopProjection && active != null) {
            runCatching { callback?.let { active.unregisterCallback(it) } }
            runCatching { active.stop() }
        }
        callback = null
        runCatching { worker?.quitSafely() }
        worker = null
        workerHandler = null
        runCatching { File(File(cacheDir, CACHE_FOLDER), CAPTURE_FILE).delete() }
        runCatching { File(File(cacheDir, CACHE_FOLDER), "$CAPTURE_FILE.tmp").delete() }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }

    override fun onDestroy() {
        stopCapture(stopProjection = true)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_STOP = "com.nova.ai.action.STOP_SCREEN_CAPTURE"
        const val EXTRA_RESULT_CODE = "nova_projection_result_code"
        const val EXTRA_RESULT_DATA = "nova_projection_result_data"
        const val CACHE_FOLDER = "nova_screen_capture"
        const val CAPTURE_FILE = "latest.jpg"
        private const val CHANNEL_ID = "nova_screen_capture"
        private const val NOTIFICATION_ID = 4205
        private const val MIN_FRAME_INTERVAL_MS = 1000L
        private const val MAX_DIMENSION = 1024
        private const val JPEG_QUALITY = 68
        private const val MAX_IMAGE_BYTES = 2_000_000

        @Volatile
        var isCapturing: Boolean = false
            private set

        fun latestFrame(context: Context): ByteArray? {
            val file = File(File(context.cacheDir, CACHE_FOLDER), CAPTURE_FILE)
            if (!file.isFile || file.length() !in 1..MAX_IMAGE_BYTES.toLong()) return null
            return runCatching { file.readBytes() }.getOrNull()
        }

        fun latestFrameFile(context: Context): File = File(File(context.cacheDir, CACHE_FOLDER), CAPTURE_FILE)
    }
}
