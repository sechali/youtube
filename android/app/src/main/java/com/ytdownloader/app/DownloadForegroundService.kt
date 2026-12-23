package com.ytdownloader.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class DownloadForegroundService : Service() {

    companion object {
        const val CHANNEL_ID = "ytdownloader_downloads"
        const val CHANNEL_DONE_ID = "ytdownloader_completed"
        const val NOTIFICATION_ID = 2001
        const val DONE_NOTIFICATION_ID = 2002

        const val ACTION_START = "com.ytdownloader.app.action.START_MONITOR"
        const val ACTION_CANCEL_TASK = "com.ytdownloader.app.action.CANCEL_TASK"
        const val EXTRA_TASK_ID = "extra_task_id"

        private const val LOCAL_API_BASE = "http://127.0.0.1:8000"

        fun start(context: Context) {
            try {
                val intent = Intent(context, DownloadForegroundService::class.java).apply {
                    action = ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                Log.w("YTDownloader", "Gagal memulai ForegroundService: ${e.message}")
            }
        }
    }

    private val isPolling = AtomicBoolean(false)
    private var wakeLock: PowerManager.WakeLock? = null
    private var hadActiveTask = false
    private var lastCompletedTitle: String? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL_TASK -> {
                val taskId = intent.getStringExtra(EXTRA_TASK_ID)
                if (!taskId.isNullOrBlank()) {
                    cancelTaskAsync(taskId)
                }
            }
            else -> {
                startForegroundCompat(
                    buildNotification(
                        title = "YTDownloader",
                        text = "Memantau unduhan aktif...",
                        progress = 0,
                        indeterminate = true,
                        cancelTaskId = null
                    )
                )
                startPollingLoop()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isPolling.set(false)
        releaseWakeLock()
        super.onDestroy()
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            val progressChannel = NotificationChannel(
                CHANNEL_ID,
                "Status Unduhan Aktif",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Menampilkan progres unduhan video/audio di latar belakang"
                setShowBadge(false)
            }

            val doneChannel = NotificationChannel(
                CHANNEL_DONE_ID,
                "Unduhan Selesai",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifikasi saat unduhan video/audio selesai"
            }

            nm.createNotificationChannel(progressChannel)
            nm.createNotificationChannel(doneChannel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "YTDownloader::DownloadWakeLock"
            ).apply {
                // Maksimal 60 menit untuk keamanan baterai
                acquire(60 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w("YTDownloader", "Gagal acquire WakeLock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        wakeLock = null
    }

    private fun cancelTaskAsync(taskId: String) {
        thread(name = "CancelTaskThread") {
            try {
                val conn = URL("$LOCAL_API_BASE/api/tasks/$taskId/cancel").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 2000
                conn.readTimeout = 2000
                conn.responseCode
                conn.disconnect()
            } catch (e: Exception) {
                Log.w("YTDownloader", "Gagal membatalkan task $taskId: ${e.message}")
            }
        }
    }

    private fun startPollingLoop() {
        if (!isPolling.compareAndSet(false, true)) return

        thread(name = "DownloadMonitorThread") {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            var idleCount = 0

            while (isPolling.get()) {
                try {
                    val conn = URL("$LOCAL_API_BASE/api/tasks").openConnection() as HttpURLConnection
                    conn.requestMethod = "GET"
                    conn.connectTimeout = 1500
                    conn.readTimeout = 1500

                    if (conn.responseCode in 200..299) {
                        val body = conn.inputStream.bufferedReader().use { it.readText() }
                        conn.disconnect()

                        val json = JSONObject(body)
                        val tasks = json.optJSONArray("tasks")
                        var activeCount = 0
                        var primaryTask: JSONObject? = null

                        if (tasks != null) {
                            for (i in 0 until tasks.length()) {
                                val t = tasks.optJSONObject(i) ?: continue
                                val status = t.optString("status")
                                if (status == "downloading" || status == "processing" || status == "queued") {
                                    activeCount++
                                    if (primaryTask == null || status == "downloading") {
                                        primaryTask = t
                                    }
                                }
                            }
                        }

                        if (activeCount > 0 && primaryTask != null) {
                            hadActiveTask = true
                            idleCount = 0
                            acquireWakeLock()

                            val taskId = primaryTask.optString("task_id")
                            val title = primaryTask.optString("title", "Mengunduh media...")
                            val status = primaryTask.optString("status")
                            val progress = primaryTask.optDouble("progress", 0.0).toInt().coerceIn(0, 100)
                            val speed = primaryTask.optString("speed", "-")
                            val eta = primaryTask.optString("eta", "-")
                            val indeterminate = (status == "queued" || status == "processing")

                            lastCompletedTitle = title

                            val notifTitle = if (activeCount > 1) {
                                "($activeCount aktif) $title"
                            } else {
                                title
                            }

                            val notifText = when (status) {
                                "queued" -> "Menunggu antrian..."
                                "processing" -> "Memproses file (FFmpeg)..."
                                else -> "$progress% • $speed • ETA $eta"
                            }

                            val notification = buildNotification(
                                title = notifTitle,
                                text = notifText,
                                progress = progress,
                                indeterminate = indeterminate,
                                cancelTaskId = taskId
                            )
                            nm.notify(NOTIFICATION_ID, notification)
                        } else {
                            idleCount++
                            if (hadActiveTask) {
                                hadActiveTask = false
                                showCompletedNotification(nm, lastCompletedTitle ?: "Media")
                            }
                            if (idleCount >= 2) {
                                releaseWakeLock()
                                isPolling.set(false)
                                stopForeground(STOP_FOREGROUND_REMOVE)
                                stopSelf()
                                break
                            }
                        }
                    } else {
                        conn.disconnect()
                        idleCount++
                    }
                } catch (_: Exception) {
                    idleCount++
                    if (idleCount >= 6) {
                        releaseWakeLock()
                        isPolling.set(false)
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                        break
                    }
                }

                try {
                    Thread.sleep(1500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
    }

    private fun showCompletedNotification(nm: NotificationManager, title: String) {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val doneNotif = NotificationCompat.Builder(this, CHANNEL_DONE_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Unduhan Selesai")
            .setContentText(title)
            .setAutoCancel(true)
            .setContentIntent(openPending)
            .build()

        nm.notify(DONE_NOTIFICATION_ID, doneNotif)
    }

    private fun buildNotification(
        title: String,
        text: String,
        progress: Int,
        indeterminate: Boolean,
        cancelTaskId: String?
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .setProgress(100, progress, indeterminate)

        if (!cancelTaskId.isNullOrBlank()) {
            val cancelIntent = Intent(this, DownloadForegroundService::class.java).apply {
                action = ACTION_CANCEL_TASK
                putExtra(EXTRA_TASK_ID, cancelTaskId)
            }
            val cancelPending = PendingIntent.getService(
                this,
                cancelTaskId.hashCode(),
                cancelIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Batal",
                cancelPending
            )
        }

        return builder.build()
    }
}
