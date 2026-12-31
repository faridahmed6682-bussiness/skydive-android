package com.farid.divepilot

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.WindowManager

/**
 * Holds the MediaProjection session. Android 14+ requires the foreground service
 * (type mediaProjection) to be running BEFORE createVirtualDisplay, and one
 * user consent per session.
 */
class CaptureService : Service() {
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile var screenW = 0
    @Volatile var screenH = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopCapture(); stopSelf(); return START_NOT_STICKY }
        val resultCode = intent?.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        try {
            startForegroundNotification()
        } catch (_: Exception) {
            stopCapture(); stopSelf(); return START_NOT_STICKY
        }
        if (resultCode == Activity.RESULT_OK && data != null) {
            try {
                startProjection(resultCode, data)
            } catch (e: Exception) {
                stopCapture(); stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
            }
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun notificationBuilder(): Notification.Builder =
        if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, CHANNEL)
        else @Suppress("DEPRECATION") Notification.Builder(this)

    private fun startForegroundNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "DivePilot screen", NotificationManager.IMPORTANCE_LOW)
        )
        val notif: Notification = notificationBuilder()
            .setContentTitle("DivePilot screen দেখছে")
            .setContentText("STOP চাপলে বা app থেকে বন্ধ করলে থামবে")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    android.graphics.drawable.Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                    "🛑 STOP",
                    android.app.PendingIntent.getBroadcast(
                        this, 99,
                        Intent(MainActivity.ACTION_STOP_ALL).setPackage(packageName),
                        android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
                    )
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startProjection(resultCode: Int, data: Intent) {
        stopCapture()
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val proj = mpm.getMediaProjection(resultCode, data) ?: return
        projection = proj
        val wm = getSystemService(WindowManager::class.java)
        val densityDpi = resources.displayMetrics.densityDpi
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            screenW = b.width().coerceAtLeast(1)
            screenH = b.height().coerceAtLeast(1)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(metrics)
            screenW = metrics.widthPixels.coerceAtLeast(1)
            screenH = metrics.heightPixels.coerceAtLeast(1)
        }
        val ht = HandlerThread("divepilot-capture").apply { start() }
        val h = Handler(ht.looper)
        val ir = ImageReader.newInstance(screenW, screenH, PixelFormat.RGBA_8888, 2)
        ir.setOnImageAvailableListener({
            synchronized(frameLock) {
                frameSeq++
                frameLock.notifyAll()
            }
        }, h)
        synchronized(bitmapLock) {
            thread = ht
            handler = h
            imageReader = ir
        }
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopCapture()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, h)
        val vd = proj.createVirtualDisplay(
            "DivePilot", screenW, screenH, densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, h
        )
        synchronized(bitmapLock) {
            virtualDisplay = vd
            instance = this
        }
    }

    private val bitmapLock = Any()
    private val captureCallLock = Any()
    private val frameLock = Object()
    @Volatile private var frameSeq = 0L
    @Volatile private var lastBitmap: Bitmap? = null
    @Volatile var lastFrameAtMs: Long = 0

    /** Latest frame as a Bitmap; wakes immediately on new frame and quickly reuses recent static frame. */
    fun captureBitmap(): Bitmap? = synchronized(captureCallLock) {
        captureBitmapLocked()
    }

    private fun captureBitmapLocked(): Bitmap? {
        val haveRecentFallback = synchronized(bitmapLock) {
            val lb = lastBitmap
            lb != null && !lb.isRecycled && projection != null &&
                System.currentTimeMillis() - lastFrameAtMs <= 15_000L
        }
        val maxWaitMs = if (haveRecentFallback) 110L else 650L
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (true) {
            val reader = synchronized(bitmapLock) { imageReader } ?: return null
            val seqBefore = frameSeq
            val image = try { reader.acquireLatestImage() } catch (_: Exception) { null }
            if (image != null) {
                var bmp: Bitmap? = null
                var cropped: Bitmap? = null
                try {
                    val imgW = image.width.coerceAtLeast(1)
                    val imgH = image.height.coerceAtLeast(1)
                    val plane = image.planes[0]
                    val rowStride = plane.rowStride
                    val pixelStride = plane.pixelStride.coerceAtLeast(1)
                    val rowPadding = (rowStride - pixelStride * imgW).coerceAtLeast(0)
                    val created = Bitmap.createBitmap(
                        imgW + rowPadding / pixelStride, imgH, Bitmap.Config.ARGB_8888
                    )
                    bmp = created
                    created.copyPixelsFromBuffer(plane.buffer)
                    val finalBmp = if (rowPadding == 0) created
                        else Bitmap.createBitmap(created, 0, 0, imgW, imgH)
                    cropped = finalBmp
                    if (finalBmp !== created) {
                        created.recycle()
                        bmp = null
                    }
                    val snapshot = finalBmp.copy(Bitmap.Config.ARGB_8888, false)
                    var readerClosed = false
                    synchronized(bitmapLock) {
                        if (imageReader == null) {
                            snapshot?.recycle()
                            finalBmp.recycle()
                            cropped = null
                            bmp = null
                            readerClosed = true
                        } else if (snapshot != null) {
                            lastBitmap?.recycle()
                            lastBitmap = snapshot
                            lastFrameAtMs = System.currentTimeMillis()
                        }
                    }
                    if (readerClosed) return null
                    return finalBmp
                } catch (_: Exception) {
                    val c = cropped
                    val b = bmp
                    try { if (c != null && c !== b && !c.isRecycled) c.recycle() } catch (_: Exception) {}
                    try { if (b != null && !b.isRecycled) b.recycle() } catch (_: Exception) {}
                    return null
                } finally {
                    image.close()
                }
            }
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0L) break
            synchronized(frameLock) {
                if (frameSeq == seqBefore) {
                    try { frameLock.wait(minOf(remaining, 55L)) } catch (_: InterruptedException) { break }
                }
            }
        }
        return synchronized(bitmapLock) {
            // Static screens don't push new frames; keep reusing the last frame up to 15s while projection is live.
            val lb = lastBitmap ?: return@synchronized null
            if (lb.isRecycled || projection == null || System.currentTimeMillis() - lastFrameAtMs > 15_000L) null
            else lb.copy(Bitmap.Config.ARGB_8888, false)
        }
    }

    data class LiveStreamFrame(
        val jpegBytes: ByteArray,
        val dHash: String,
        val width: Int,
        val height: Int
    )

    /**
     * Fast downscaled frame (default max 512px wide, JPEG q=66) + 8x8 dHash for adaptive
     * Skydive-style Gemini Live Vision streaming (~4-6x lighter than full 1080p frames).
     */
    fun captureLiveFrame(maxWidth: Int = 512, quality: Int = 66): LiveStreamFrame? {
        val raw = captureBitmap() ?: return null
        var scaled: Bitmap? = null
        return try {
            val targetW = raw.width.coerceAtMost(maxWidth.coerceAtLeast(240))
            val targetH = ((raw.height.toLong() * targetW) / raw.width.coerceAtLeast(1))
                .toInt().coerceAtLeast(1)
            val frameBmp = if (raw.width > targetW) {
                Bitmap.createScaledBitmap(raw, targetW, targetH, true).also { scaled = it }
            } else {
                raw
            }
            if (ModelClient.isNearBlack(frameBmp)) return null
            val hash = IconHash.computeFromBitmap(frameBmp)
            val out = java.io.ByteArrayOutputStream(24 * 1024)
            frameBmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(45, 85), out)
            LiveStreamFrame(out.toByteArray(), hash, frameBmp.width, frameBmp.height)
        } catch (_: Exception) {
            null
        } finally {
            try { scaled?.recycle() } catch (_: Exception) {}
            try { raw.recycle() } catch (_: Exception) {}
        }
    }

    fun stopCapture() {
        val vd: VirtualDisplay?
        val ir: ImageReader?
        val proj: MediaProjection?
        val ht: HandlerThread?
        synchronized(bitmapLock) {
            vd = virtualDisplay; ir = imageReader; proj = projection; ht = thread
            virtualDisplay = null; imageReader = null; projection = null
            lastBitmap?.recycle(); lastBitmap = null; lastFrameAtMs = 0
            thread = null; handler = null
            if (instance === this) instance = null
        }
        try { vd?.release() } catch (e: Exception) {}
        try { ir?.close() } catch (e: Exception) {}
        try { proj?.stop() } catch (e: Exception) {}
        ht?.quitSafely()
    }

    override fun onDestroy() {
        stopCapture()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "divepilot_capture"
        private const val NOTIF_ID = 42
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.farid.divepilot.STOP_CAPTURE"
        @Volatile var instance: CaptureService? = null

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, CaptureService::class.java)
                .putExtra(EXTRA_CODE, resultCode).putExtra(EXTRA_DATA, data)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
                else context.startService(intent)
            } catch (_: Exception) {
            }
        }

        fun stop(context: Context) {
            // Only meaningful while running; avoids background-start crashes.
            if (instance == null) return
            try {
                context.startService(
                    Intent(context, CaptureService::class.java).setAction(ACTION_STOP)
                )
            } catch (e: Exception) {
                instance?.let {
                    it.stopCapture()
                    it.stopSelf()
                }
            }
        }
    }
}
