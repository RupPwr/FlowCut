package com.flowcut.app.engine.export

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.flowcut.app.MainActivity
import com.flowcut.app.shared.ExportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ExportService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @Volatile
    private var activeExportJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private fun promoteForeground(initialNotification: Notification): Boolean {
        ensureChannel()
        val typesToTry = Android16ExportCompat.foregroundServiceTypePriority(Build.VERSION.SDK_INT)
        for (fgsType in typesToTry) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    startForeground(NOTIF_ID, initialNotification, fgsType)
                } else {
                    startForeground(NOTIF_ID, initialNotification)
                }
                return true
            } catch (e: Throwable) {
                android.util.Log.w(
                    "EXPORT",
                    "startForeground failed for fgsType=$fgsType (sdk=${Build.VERSION.SDK_INT}): ${e.message}"
                )
            }
        }
        return false
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                ExportCoordinator.cancel("Export cancelled.")
                // If an export coroutine is actively tearing down codecs/EGL/temp files, let its
                // finally block remove foreground and stopSelf(startId) cleanly instead of
                // triggering onDestroy() -> scope.cancel() mid-cleanup.
                if (activeExportJob?.isActive != true) {
                    try {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    } catch (_: Throwable) {}
                    stopSelf(startId)
                }
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                if (activeExportJob?.isActive != true) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                ExportCoordinator.pause()
                val pct = ((ExportCoordinator.progressSnapshot.value?.progress ?: 0f) * 100f).toInt().coerceIn(0, 100)
                scope.launch(Dispatchers.IO) {
                    try {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager?.notify(NOTIF_ID, buildNotification(pct, isPaused = true))
                    } catch (_: Throwable) {}
                }
                return START_NOT_STICKY
            }
            ACTION_RESUME -> {
                if (activeExportJob?.isActive != true) {
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                ExportCoordinator.resume()
                val pct = ((ExportCoordinator.progressSnapshot.value?.progress ?: 0f) * 100f).toInt().coerceIn(0, 100)
                scope.launch(Dispatchers.IO) {
                    try {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager?.notify(NOTIF_ID, buildNotification(pct, isPaused = false))
                    } catch (_: Throwable) {}
                }
                return START_NOT_STICKY
            }
        }

        val request = ExportCoordinator.takePendingRequest()
        if (request == null) {
            // If started via startForegroundService() and cancelled before onStartCommand arrived,
            // Android 11-16 requires startForeground() before stopSelf() to avoid
            // ForegroundServiceDidNotStartInTimeException.
            if (activeExportJob?.isActive != true) {
                val promoted = promoteForeground(buildNotification(0, isPaused = false))
                if (promoted) {
                    try {
                        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    } catch (_: Throwable) {}
                }
                stopSelf(startId)
            }
            return START_NOT_STICKY
        }

        val initialNotification = buildNotification(0, isPaused = false)
        val promotedToForeground = promoteForeground(initialNotification)
        if (!promotedToForeground) {
            android.util.Log.w(
                "EXPORT",
                "Continuing export without foreground service promotion (sdk=${Build.VERSION.SDK_INT})"
            )
        }

        activeExportJob = scope.launch(Dispatchers.IO) {
            var lastNotifMs = 0L
            var lastNotifPaused = false
            try {
                ExportCoordinator.run(applicationContext, request) { pct ->
                    if (!promotedToForeground) return@run
                    val isPaused = ExportCoordinator.state.value is ExportState.Paused
                    val nowMs = android.os.SystemClock.uptimeMillis()
                    if (pct < 100 && isPaused == lastNotifPaused && (nowMs - lastNotifMs) < 400L) {
                        return@run
                    }
                    lastNotifMs = nowMs
                    lastNotifPaused = isPaused
                    try {
                        val manager = getSystemService(NotificationManager::class.java)
                        manager?.notify(NOTIF_ID, buildNotification(pct, isPaused = isPaused))
                    } catch (_: SecurityException) {
                        // POST_NOTIFICATIONS not granted on Android 13+; continue export safely
                    } catch (_: Throwable) {
                        // Best-effort progress notification
                    }
                }
            } catch (_: Throwable) {
                // ExportCoordinator sets the failed state
            } finally {
                activeExportJob = null
                if (promotedToForeground) {
                    try {
                        ServiceCompat.stopForeground(this@ExportService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    } catch (_: Throwable) {}
                }
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        super.onTimeout(startId, fgsType)
        ExportCoordinator.cancel("Export stopped. Please try again.")
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Throwable) {}
        stopSelf()
    }

    override fun onDestroy() {
        val st = ExportCoordinator.state.value
        if (st is ExportState.Exporting || st is ExportState.Paused) {
            ExportCoordinator.cancel("Export stopped. Please try again.")
        }
        activeExportJob = null
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Video Export",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Video export progress notifications"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(progressPercent: Int, isPaused: Boolean = false): Notification {
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

        val cancelPendingIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, ExportService::class.java).apply { action = ACTION_CANCEL },
            pendingFlags
        )

        val toggleAction = if (isPaused) ACTION_RESUME else ACTION_PAUSE
        val toggleLabel = if (isPaused) "Resume" else "Pause"
        val toggleIcon = if (isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause
        val togglePendingIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ExportService::class.java).apply { action = toggleAction },
            pendingFlags
        )

        val contentIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            contentIntent,
            pendingFlags
        )

        val phaseLabel = ExportCoordinator.progressSnapshot.value?.phaseLabel
        val title = if (isPaused) "Export paused" else (phaseLabel ?: "Exporting video")
        val contentText = if (isPaused) "Paused at $progressPercent%" else "$progressPercent%"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(contentText)
            .setProgress(100, progressPercent, false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPendingIntent)
            .addAction(toggleIcon, toggleLabel, togglePendingIntent)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Cancel",
                cancelPendingIntent
            )
            .build()
    }

    companion object {
        const val ACTION_CANCEL = "com.flowcut.app.EXPORT_CANCEL"
        const val ACTION_PAUSE = "com.flowcut.app.EXPORT_PAUSE"
        const val ACTION_RESUME = "com.flowcut.app.EXPORT_RESUME"
        const val NOTIF_ID = 4107
        const val CHANNEL_ID = "flowcut_export"
    }
}
