package com.example.safeguardassistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * API 34+: captura de ecrã exige um serviço em primeiro plano com tipo [mediaProjection].
 * Mantém a projeção activa enquanto o inspetor usa o copiloto com visão.
 */
class MediaProjectionCaptureService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null
    private var projectionCallback: MediaProjection.Callback? = null
    private var callbackProjection: MediaProjection? = null
    private var activeStartToken: String? = null
    private var projectionGeneration: Long = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "ACTION_STOP received generation=$projectionGeneration token=$activeStartToken")
                ScreenshotManager.onProjectionStopped()
                ScreenCaptureHolder.clear()
                unregisterProjectionCallback()
                activeStartToken = null
                stopForegroundCompat()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = intent.getMediaProjectionResultIntent()
                if (code == 0 || data == null) {
                    Log.w(TAG, "ACTION_START ignored: invalid resultCode/data")
                    stopSelf()
                    return START_NOT_STICKY
                }
                val startToken = intent.getStringExtra(EXTRA_START_TOKEN)
                val existingProjection = ScreenCaptureHolder.getProjection()
                if (existingProjection != null && startToken != null && startToken == activeStartToken) {
                    Log.i(TAG, "ACTION_START deduplicated token=$startToken generation=$projectionGeneration")
                    startForegroundWithType()
                    return START_STICKY
                }
                startForegroundWithType()
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val projection = try {
                    mpm.getMediaProjection(code, data)
                } catch (e: SecurityException) {
                    Log.e(
                        TAG,
                        "getMediaProjection failed token=$startToken msg=${e.message}",
                        e,
                    )
                    ScreenshotManager.onProjectionStopped()
                    ScreenCaptureHolder.clear()
                    unregisterProjectionCallback()
                    activeStartToken = null
                    stopForegroundCompat()
                    stopSelf()
                    return START_NOT_STICKY
                }
                unregisterProjectionCallback()
                registerStopCallback(projection)
                ScreenshotManager.onProjectionStopped()
                ScreenCaptureHolder.setProjection(projection)
                activeStartToken = startToken
                projectionGeneration++
                Log.i(
                    TAG,
                    "ACTION_START success generation=$projectionGeneration token=$activeStartToken",
                )
            }
            else -> {
                // Reinício do sistema: não temos Intent válido
                stopSelf()
                return START_NOT_STICKY
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        unregisterProjectionCallback()
        ScreenshotManager.onProjectionStopped()
        ScreenCaptureHolder.clear()
        activeStartToken = null
        super.onDestroy()
    }

    private fun registerStopCallback(projection: MediaProjection?) {
        if (projection == null) return
        val callback =
            object : MediaProjection.Callback() {
                override fun onStop() {
                    // Sistema revogou permissão / stopScreenCapture.
                    Log.w(
                        TAG,
                        "MediaProjection.onStop generation=$projectionGeneration token=$activeStartToken",
                    )
                    ScreenshotManager.onProjectionStopped()
                    ScreenCaptureHolder.clear()
                    unregisterProjectionCallback()
                    activeStartToken = null
                    stopForegroundCompat()
                    stopSelf()
                }
            }
        projection.registerCallback(callback, Handler(Looper.getMainLooper()))
        projectionCallback = callback
        callbackProjection = projection
    }

    private fun unregisterProjectionCallback() {
        val projection = callbackProjection
        val callback = projectionCallback
        if (projection != null && callback != null) {
            runCatching { projection.unregisterCallback(callback) }
                .onFailure { Log.w(TAG, "unregisterCallback failed: ${it.message}") }
        }
        projectionCallback = null
        callbackProjection = null
    }

    private fun startForegroundWithType() {
        createChannelIfNeeded()
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.media_projection_notif_title))
            .setContentText(getString(R.string.media_projection_notif_text))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    }

    private fun createChannelIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val ch = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.media_projection_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        )
        nm.createNotificationChannel(ch)
    }

    private fun Intent.getMediaProjectionResultIntent(): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            getParcelableExtra(EXTRA_DATA)
        }

    companion object {
        private const val TAG = "MediaProjectionSvc"
        const val ACTION_START = "com.example.safeguardassistant.mediaproj.START"
        const val ACTION_STOP = "com.example.safeguardassistant.mediaproj.STOP"
        const val EXTRA_RESULT_CODE = "resultCode"
        const val EXTRA_DATA = "data"
        const val EXTRA_START_TOKEN = "startToken"

        private const val CHANNEL_ID = "safeguard_media_projection"
        private const val NOTIFICATION_ID = 7101

        fun stop(context: Context) {
            context.startService(Intent(context, MediaProjectionCaptureService::class.java).apply { action = ACTION_STOP })
        }
    }
}
