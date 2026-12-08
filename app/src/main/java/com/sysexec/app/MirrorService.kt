package com.sysexec.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.content.res.Resources
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Phone A: captures the screen and streams JPEG frames to whoever connects. */
class MirrorService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "com.sysexec.app.STOP"
        const val PORT = 8988
        private const val CHANNEL_ID = "sysexec_mirror"
        private const val TARGET_WIDTH = 720
        private const val MIN_FRAME_GAP_MS = 66L // about 15 fps
        private const val JPEG_QUALITY = 55

        @Volatile
        var running = false
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var handlerThread: HandlerThread? = null
    private var server: ServerSocket? = null
    private val lock = Any()
    private var client: DataOutputStream? = null
    private var lastFrame = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            shutdown()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY

        startAsForeground()

        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (data == null) {
            shutdown()
            return START_NOT_STICKY
        }

        running = true
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = mpm.getMediaProjection(code, data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                shutdown()
            }
        }, Handler(mainLooper))

        startCapture()
        startServer()
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Screen mirroring", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("SysExec")
            .setContentText("Your screen is being shared")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
    }

    private fun startCapture() {
        val metrics = Resources.getSystem().displayMetrics
        val width = TARGET_WIDTH
        var height = (metrics.heightPixels.toFloat() / metrics.widthPixels * width).toInt()
        if (height % 2 != 0) height++

        val ht = HandlerThread("sysexec-capture").also { it.start() }
        handlerThread = ht
        val handler = Handler(ht.looper)

        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
        imageReader = reader

        reader.setOnImageAvailableListener({ r ->
            val image = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return@setOnImageAvailableListener
            try {
                val now = System.currentTimeMillis()
                val out = synchronized(lock) { client }
                if (out == null || now - lastFrame < MIN_FRAME_GAP_MS) return@setOnImageAvailableListener
                lastFrame = now

                val plane = image.planes[0]
                val pixelStride = plane.pixelStride
                val rowPadding = plane.rowStride - pixelStride * width
                val full = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
                full.copyPixelsFromBuffer(plane.buffer)
                val bmp = if (rowPadding > 0) Bitmap.createBitmap(full, 0, 0, width, height) else full

                val bytes = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, bytes)
                val jpg = bytes.toByteArray()

                try {
                    out.writeInt(jpg.size)
                    out.write(jpg)
                    out.flush()
                } catch (e: Exception) {
                    synchronized(lock) {
                        try { client?.close() } catch (_: Exception) {}
                        client = null
                    }
                }
            } finally {
                image.close()
            }
        }, handler)

        virtualDisplay = projection?.createVirtualDisplay(
            "SysExec", width, height, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface, null, handler
        )
    }

    private fun startServer() {
        thread(name = "sysexec-server") {
            try {
                val ss = ServerSocket(PORT)
                server = ss
                while (running) {
                    val s = ss.accept()
                    s.tcpNoDelay = true
                    synchronized(lock) {
                        try { client?.close() } catch (_: Exception) {}
                        client = DataOutputStream(BufferedOutputStream(s.getOutputStream()))
                    }
                }
            } catch (_: Exception) {
                // server closed
            }
        }
    }

    private fun shutdown() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        synchronized(lock) {
            try { client?.close() } catch (_: Exception) {}
            client = null
        }
        try { virtualDisplay?.release() } catch (_: Exception) {}
        try { imageReader?.close() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        handlerThread?.quitSafely()
        virtualDisplay = null
        imageReader = null
        projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (running) shutdown()
        super.onDestroy()
    }
}
