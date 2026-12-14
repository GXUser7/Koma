package app.koma.reader.storage

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat

/**
 * Lightweight dataSync ForegroundService backing Option B Reader background handoff:
 * keeps the process in foreground-service importance while the Reader finishes translating
 * the current page + lookahead buffer after minimizing or swiping from Recents, then stops
 * as soon as translation finishes and the model has been synchronously unloaded.
 */
class ReaderBackgroundService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val state = synchronized(stateLock) {
            intent?.getStringExtra(EXTRA_TITLE)?.takeIf { it.isNotBlank() }?.let { lastTitle = it }
            intent?.getStringExtra(EXTRA_STATUS)?.takeIf { it.isNotBlank() }?.let { lastStatusText = it }
            val done = intent?.getIntExtra(EXTRA_DONE, -1) ?: -1
            val total = intent?.getIntExtra(EXTRA_TOTAL, -1) ?: -1
            if (done >= 0 && total >= 0) {
                lastDone = done
                lastTotal = total
            }
            NotificationSnapshot(lastTitle, lastStatusText, lastDone, lastTotal)
        }
        // Always satisfy startForeground() before any stopSelf() to avoid
        // ForegroundServiceDidNotStartInTimeException on fast minimize->resume bounces.
        if (!promoteToForeground(state)) {
            synchronized(stateLock) {
                running = false
                startPending = false
                pendingStop = false
                if (activeInstance === this) activeInstance = null
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val shouldStopNow = synchronized(stateLock) {
            startPending = false
            if (pendingStop) {
                // Clear running BEFORE stopSelf() so a fast resume->minimize bounce calls
                // startForegroundService() instead of assuming this stopping instance is live.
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

    /** Android 15/16 (API 35+) dataSync FGS timeout callback: unwind handoff and stop cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        synchronized(stateLock) {
            pendingStop = true
            running = false
            startPending = false
            if (activeInstance === this) activeInstance = null
        }
        runCatching { onTimeoutCallback?.invoke() }
        stopSelf(startId)
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            // Only clear shared state if this instance is still the active one, so an async
            // onDestroy() from a stopped instance never clobbers a freshly queued start().
            if (activeInstance === this) {
                activeInstance = null
                running = false
                pendingStop = false
            }
        }
        super.onDestroy()
    }

    private fun promoteToForeground(state: NotificationSnapshot): Boolean {
        val notification = ChapterNotifications(applicationContext).readerNotification(
            statusText = state.statusText,
            title = state.title,
            progressDone = state.done,
            progressTotal = state.total
        )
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

    private data class NotificationSnapshot(
        val title: String,
        val statusText: String,
        val done: Int,
        val total: Int
    )

    companion object {
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_STATUS = "status"
        private const val EXTRA_DONE = "done"
        private const val EXTRA_TOTAL = "total"
        // Even notification ID: never collides with WorkManager's odd QUEUE_NOTIF_ID.
        private const val NOTIF_ID = 10420
        private const val DEFAULT_TITLE = "Koma · Перевод в фоне"
        private const val DEFAULT_STATUS = "Перевод страниц в фоне"

        private val stateLock = Any()
        private var activeInstance: ReaderBackgroundService? = null
        private var running = false
        private var startPending = false
        private var pendingStop = false
        private var lastTitle = DEFAULT_TITLE
        private var lastStatusText = DEFAULT_STATUS
        private var lastDone = 0
        private var lastTotal = 0

        @Volatile
        var onTimeoutCallback: (() -> Unit)? = null

        fun start(
            context: Context,
            statusText: String = DEFAULT_STATUS,
            title: String = DEFAULT_TITLE,
            progressDone: Int = 0,
            progressTotal: Int = 0
        ): Boolean {
            val app = context.applicationContext
            val t = title.ifBlank { DEFAULT_TITLE }
            val text = statusText.ifBlank { DEFAULT_STATUS }
            synchronized(stateLock) {
                lastTitle = t
                lastStatusText = text
                lastDone = progressDone.coerceAtLeast(0)
                lastTotal = progressTotal.coerceAtLeast(0)
                pendingStop = false
                if (running) {
                    notifyLiveLocked(app, NotificationSnapshot(t, text, lastDone, lastTotal))
                    return true
                }
                if (startPending) {
                    return true
                }
                startPending = true
            }
            val intent = Intent(app, ReaderBackgroundService::class.java)
                .putExtra(EXTRA_TITLE, t)
                .putExtra(EXTRA_STATUS, text)
                .putExtra(EXTRA_DONE, progressDone.coerceAtLeast(0))
                .putExtra(EXTRA_TOTAL, progressTotal.coerceAtLeast(0))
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

        fun updateProgress(
            context: Context,
            statusText: String,
            title: String? = null,
            progressDone: Int? = null,
            progressTotal: Int? = null
        ) {
            val app = context.applicationContext
            val text = statusText.ifBlank { DEFAULT_STATUS }
            synchronized(stateLock) {
                if (!title.isNullOrBlank()) lastTitle = title
                lastStatusText = text
                if (progressDone != null) lastDone = progressDone.coerceAtLeast(0)
                if (progressTotal != null) lastTotal = progressTotal.coerceAtLeast(0)
                if (!running || pendingStop) return
                notifyLiveLocked(app, NotificationSnapshot(lastTitle, lastStatusText, lastDone, lastTotal))
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            val stopImmediately = synchronized(stateLock) {
                pendingStop = true
                if (running) {
                    // Clear running BEFORE stopService() so any immediate re-minimize calls
                    // startForegroundService() cleanly instead of hitting the stopping instance.
                    running = false
                    activeInstance = null
                    true
                } else {
                    false
                }
            }
            if (stopImmediately) {
                runCatching { app.stopService(Intent(app, ReaderBackgroundService::class.java)) }
            }
        }

        private fun notifyLiveLocked(app: Context, state: NotificationSnapshot) {
            val nm = app.getSystemService(NotificationManager::class.java) ?: return
            val notification = ChapterNotifications(app).readerNotification(
                statusText = state.statusText,
                title = state.title,
                progressDone = state.done,
                progressTotal = state.total
            )
            runCatching { nm.notify(NOTIF_ID, notification) }
        }
    }
}
