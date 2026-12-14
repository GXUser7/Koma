package app.koma.reader.storage

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlin.math.roundToInt

/**
 * Dedicated dataSync ForegroundService keeping AI model downloads alive when the app
 * is minimized or swiped from Recents, showing a real-time progress bar and Pause action.
 */
class ModelDownloadService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PAUSE) {
            runCatching { onPauseRequested?.invoke() }
            if (!promoteCurrentLocked()) {
                clearStateOnFailure()
            }
            synchronized(stateLock) {
                pendingStop = true
                running = false
                startPending = false
                if (activeInstance === this) activeInstance = null
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }

        synchronized(stateLock) {
            intent?.getStringExtra(EXTRA_MODEL_NAME)?.takeIf { it.isNotBlank() }?.let { lastModelName = it }
            val dl = intent?.getLongExtra(EXTRA_DOWNLOADED, -1L) ?: -1L
            val tot = intent?.getLongExtra(EXTRA_TOTAL, -1L) ?: -1L
            if (dl >= 0L) lastDownloaded = dl
            if (tot > 0L) lastTotal = tot
        }

        if (!promoteCurrentLocked()) {
            clearStateOnFailure()
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val shouldStopNow = synchronized(stateLock) {
            startPending = false
            if (pendingStop) {
                running = false
                if (activeInstance === this) activeInstance = null
                true
            } else {
                running = true
                activeInstance = this
                false
            }
        }
        if (shouldStopNow) {
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(stateLock) {
            pendingStop = true
            running = false
            startPending = false
            if (activeInstance === this) activeInstance = null
        }
        runCatching { onPauseRequested?.invoke() }
        stopSelf(startId)
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            if (activeInstance === this) {
                activeInstance = null
                running = false
                pendingStop = false
            }
        }
        super.onDestroy()
    }

    private fun clearStateOnFailure() {
        synchronized(stateLock) {
            running = false
            startPending = false
            pendingStop = false
            if (activeInstance === this) activeInstance = null
        }
    }

    private fun promoteCurrentLocked(): Boolean {
        val (name, downloaded, total) = synchronized(stateLock) {
            Triple(lastModelName, lastDownloaded, lastTotal)
        }
        val notification = buildProgressNotification(applicationContext, name, downloaded, total)
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIF_ID, notification)
            }
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    companion object {
        private const val ACTION_PAUSE = "app.koma.reader.action.PAUSE_MODEL_DOWNLOAD"
        private const val EXTRA_MODEL_NAME = "model_name"
        private const val EXTRA_DOWNLOADED = "downloaded"
        private const val EXTRA_TOTAL = "total"
        private const val CHANNEL_ID = "model_downloads"
        private const val NOTIF_ID = 10422
        private const val DONE_NOTIF_ID = 10424
        private const val DEFAULT_MODEL = "ИИ-модель"

        private val stateLock = Any()
        private var activeInstance: ModelDownloadService? = null
        private var running = false
        private var startPending = false
        private var pendingStop = false
        private var lastModelName = DEFAULT_MODEL
        private var lastDownloaded = 0L
        private var lastTotal = 0L
        private var lastNotifyMs = 0L

        @Volatile
        var onPauseRequested: (() -> Unit)? = null

        fun start(context: Context, modelName: String, downloadedBytes: Long, totalBytes: Long): Boolean {
            val app = context.applicationContext
            val label = modelName.ifBlank { DEFAULT_MODEL }
            synchronized(stateLock) {
                lastModelName = label
                lastDownloaded = downloadedBytes.coerceAtLeast(0L)
                lastTotal = totalBytes.coerceAtLeast(0L)
                pendingStop = false
                if (running) {
                    lastNotifyMs = System.currentTimeMillis()
                    notifyLiveLocked(app, label, lastDownloaded, lastTotal)
                    return true
                }
                if (startPending) {
                    return true
                }
                startPending = true
            }
            val intent = Intent(app, ModelDownloadService::class.java)
                .putExtra(EXTRA_MODEL_NAME, label)
                .putExtra(EXTRA_DOWNLOADED, downloadedBytes)
                .putExtra(EXTRA_TOTAL, totalBytes)
            return try {
                ContextCompat.startForegroundService(app, intent)
                true
            } catch (_: IllegalStateException) {
                synchronized(stateLock) {
                    startPending = false
                    pendingStop = false
                }
                false
            } catch (_: SecurityException) {
                synchronized(stateLock) {
                    startPending = false
                    pendingStop = false
                }
                false
            }
        }

        fun updateProgress(context: Context, modelName: String, downloadedBytes: Long, totalBytes: Long) {
            val app = context.applicationContext
            val label = modelName.ifBlank { DEFAULT_MODEL }
            val now = System.currentTimeMillis()
            synchronized(stateLock) {
                lastModelName = label
                lastDownloaded = downloadedBytes.coerceAtLeast(0L)
                lastTotal = totalBytes.coerceAtLeast(0L)
                if (!running || pendingStop) return
                // Rate-limit notification updates to ~400ms unless download just hit 100%.
                if (now - lastNotifyMs < 400L && (totalBytes <= 0L || downloadedBytes < totalBytes)) return
                lastNotifyMs = now
                notifyLiveLocked(app, label, lastDownloaded, lastTotal)
            }
        }

        fun stop(context: Context, completedModelName: String? = null, errorMessage: String? = null) {
            val app = context.applicationContext
            val stopImmediately = synchronized(stateLock) {
                pendingStop = true
                if (running) {
                    running = false
                    activeInstance = null
                    true
                } else {
                    false
                }
            }
            if (stopImmediately) {
                runCatching { app.stopService(Intent(app, ModelDownloadService::class.java)) }
            }
            if (!completedModelName.isNullOrBlank()) {
                postCompletionNotification(app, "Модель загружена", "$completedModelName готова к переводу")
            } else if (!errorMessage.isNullOrBlank()) {
                postCompletionNotification(app, "Загрузка приостановлена", errorMessage)
            }
        }

        private fun ensureChannel(context: Context): NotificationManager? {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return null
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Загрузка ИИ-моделей", NotificationManager.IMPORTANCE_LOW)
            )
            return nm
        }

        private fun formatMb(bytes: Long): String {
            val mb = bytes.coerceAtLeast(0L) / (1024.0 * 1024.0)
            return if (mb >= 1000.0) String.format(java.util.Locale.US, "%.2f ГБ", mb / 1024.0)
            else "${mb.roundToInt()} МБ"
        }

        private fun buildProgressNotification(
            context: Context,
            modelName: String,
            downloadedBytes: Long,
            totalBytes: Long
        ): Notification {
            ensureChannel(context)
            val percent = if (totalBytes > 0L) {
                ((downloadedBytes.toDouble() / totalBytes.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
            } else 0
            val detail = if (totalBytes > 0L) {
                "$percent % · ${formatMb(downloadedBytes)} / ${formatMb(totalBytes)}"
            } else {
                "Подготовка загрузки…"
            }
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Загрузка · $modelName")
                .setContentText(detail)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, percent, totalBytes <= 0L)

            context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
                builder.setContentIntent(
                    PendingIntent.getActivity(
                        context,
                        1,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }

            val pauseIntent = Intent(context, ModelDownloadService::class.java).setAction(ACTION_PAUSE)
            val pausePi = PendingIntent.getService(
                context,
                2,
                pauseIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Пауза", pausePi)
            return builder.build()
        }

        private fun notifyLiveLocked(app: Context, modelName: String, downloadedBytes: Long, totalBytes: Long) {
            val nm = ensureChannel(app) ?: return
            runCatching { nm.notify(NOTIF_ID, buildProgressNotification(app, modelName, downloadedBytes, totalBytes)) }
        }

        private fun postCompletionNotification(app: Context, title: String, text: String) {
            if (Build.VERSION.SDK_INT >= 33 &&
                app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val nm = ensureChannel(app) ?: return
            if (!nm.areNotificationsEnabled()) return
            val builder = NotificationCompat.Builder(app, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(title)
                .setContentText(text)
                .setAutoCancel(true)
            app.packageManager.getLaunchIntentForPackage(app.packageName)?.let { launch ->
                builder.setContentIntent(
                    PendingIntent.getActivity(
                        app,
                        3,
                        launch,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                )
            }
            runCatching { nm.notify(DONE_NOTIF_ID, builder.build()) }
        }
    }
}
