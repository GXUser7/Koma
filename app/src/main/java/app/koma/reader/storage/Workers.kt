package app.koma.reader.storage

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.core.displayTitle
import app.koma.reader.ml.MemoryPressureException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

const val CHECK_NOW = "chapters-now"
const val QUEUE_WORK = "koma-translation-queue"
private const val QUEUE_NETWORK_KICK = "koma-translation-queue-network"
private const val QUEUE_CHARGING_KICK = "koma-translation-queue-charging"
private const val PERIODIC = "chapter-updates"
private const val UPDATES = "updates"
private const val DOWNLOADS = "downloads"
private const val GROUP = "app.koma.reader.new"
// Odd notification ID: never collides with ReaderBackgroundService's even NOTIF_ID (10420).
private const val QUEUE_NOTIF_ID = 10421
private const val TAG = "KomaQueueWorker"
private const val DB_PROGRESS_THROTTLE_MS = 250L
private const val NOTIF_PROGRESS_THROTTLE_MS = 350L

internal data class ThrottleDecision(
    val progress: Float,
    val writeDb: Boolean,
    val notify: Boolean
)

internal class ProgressThrottle(
    private val dbIntervalMs: Long = DB_PROGRESS_THROTTLE_MS,
    private val notifIntervalMs: Long = NOTIF_PROGRESS_THROTTLE_MS
) {
    private var lastState: String? = null
    private var lastStageKey: String? = null
    private var lastProgress: Float = 0f
    private var hasDbWrite = false
    private var hasNotif = false
    private var lastDbAtMs = 0L
    private var lastNotifAtMs = 0L

    private fun stageKey(detail: String?): String? =
        detail?.substringBefore(" ·")?.trim()?.takeIf { it.isNotEmpty() }

    fun evaluate(state: String, value: Float, detail: String?, nowMs: Long): ThrottleDecision {
        val stateChanged = state != lastState
        val effectiveValue = if (!stateChanged && value < lastProgress) lastProgress else value
        val nextStageKey = stageKey(detail)
        val stageChanged = nextStageKey != null && nextStageKey != lastStageKey
        val boundary = effectiveValue <= 0f || effectiveValue >= 1f
        val force = stateChanged || stageChanged || boundary

        lastProgress = effectiveValue
        if (stateChanged) {
            lastState = state
            lastStageKey = nextStageKey
        } else if (nextStageKey != null) {
            lastStageKey = nextStageKey
        }

        val writeDb = force || !hasDbWrite || (nowMs - lastDbAtMs) >= dbIntervalMs
        if (writeDb) {
            hasDbWrite = true
            lastDbAtMs = nowMs
        }

        val notify = force || !hasNotif || (nowMs - lastNotifAtMs) >= notifIntervalMs
        if (notify) {
            hasNotif = true
            lastNotifAtMs = nowMs
        }

        return ThrottleDecision(effectiveValue, writeDb, notify)
    }
}

internal enum class QueueDecision {
    RUN_NOW,
    WAIT_NETWORK,
    WAIT_CHARGER,
    SKIP
}

internal data class QueueEvaluation(
    val nextRunnable: DownloadTask?,
    val hasImmediateRunnable: Boolean,
    val hasNetworkBlocked: Boolean,
    val hasChargingBlocked: Boolean
)

internal fun buildTaskLiveInfo(
    state: String,
    progress: Float,
    detail: String?,
    indeterminate: Boolean
): TaskLiveInfo {
    val fallback = if (state == "TRANSLATING") "Перевод…" else "Скачивание…"
    val text = detail?.trim().takeUnless { it.isNullOrEmpty() } ?: fallback
    val isIndeterminate = indeterminate || (state == "TRANSLATING" && progress <= 0f)
    return TaskLiveInfo(text = text, indeterminate = isIndeterminate)
}

internal fun isTaskWaitingForCharger(
    task: DownloadTask,
    chargingOnlySetting: Boolean,
    isDeviceCharging: Boolean,
    isChapterDownloaded: Boolean
): Boolean =
    task.state == "QUEUED" &&
        task.translate &&
        !task.immediate &&
        chargingOnlySetting &&
        !isDeviceCharging &&
        isChapterDownloaded

internal fun shouldRunAutoOcr(language: String, modelsReady: Boolean): Boolean {
    val lang = language.lowercase().substringBefore('-')
    return lang != "ru" && lang in setOf("en", "ko", "zh", "ja") && modelsReady
}

internal fun classifyQueueTask(
    task: DownloadTask,
    isDownloaded: Boolean,
    isOnline: Boolean,
    chargingOnlySetting: Boolean,
    isDeviceCharging: Boolean
): QueueDecision {
    if (task.state == "PAUSED" || task.state == "ERROR") return QueueDecision.SKIP
    if (!isDownloaded) {
        return if (isOnline) QueueDecision.RUN_NOW else QueueDecision.WAIT_NETWORK
    }
    if (task.translate && isTaskWaitingForCharger(
            task = task.copy(state = "QUEUED"),
            chargingOnlySetting = chargingOnlySetting,
            isDeviceCharging = isDeviceCharging,
            isChapterDownloaded = true
        )
    ) {
        return QueueDecision.WAIT_CHARGER
    }
    return QueueDecision.RUN_NOW
}

internal fun evaluateQueueTasks(
    tasks: List<DownloadTask>,
    deferredKeys: Set<String> = emptySet(),
    isDownloaded: (DownloadTask) -> Boolean,
    isOnline: Boolean,
    chargingOnlySetting: Boolean,
    isDeviceCharging: Boolean
): QueueEvaluation {
    var nextDownload: DownloadTask? = null
    var nextStored: DownloadTask? = null
    var hasImmediate = false
    var hasNetworkBlocked = false
    var hasChargingBlocked = false
    for (task in tasks) {
        if (task.key in deferredKeys) continue
        val downloaded = isDownloaded(task)
        when (classifyQueueTask(task, downloaded, isOnline, chargingOnlySetting, isDeviceCharging)) {
            QueueDecision.RUN_NOW -> {
                if (!downloaded) {
                    if (nextDownload == null) nextDownload = task
                } else {
                    if (nextStored == null) nextStored = task
                }
                if (task.immediate) hasImmediate = true
            }
            QueueDecision.WAIT_NETWORK -> hasNetworkBlocked = true
            QueueDecision.WAIT_CHARGER -> hasChargingBlocked = true
            QueueDecision.SKIP -> Unit
        }
    }
    return QueueEvaluation(nextDownload ?: nextStored, hasImmediate, hasNetworkBlocked, hasChargingBlocked)
}

internal fun reconcileTaskStates(
    tasks: List<DownloadTask>,
    queueWorkerRunning: Boolean
): List<DownloadTask> {
    if (queueWorkerRunning) return tasks
    return tasks.map { task ->
        when (task.state) {
            "DOWNLOADING" -> task.copy(state = "QUEUED", error = null)
            // Never auto-resume an orphaned LLM translation on cold start — leave it PAUSED so
            // opening the app never silently loads a multi-GB model into RAM.
            "TRANSLATING" -> task.copy(state = "PAUSED", error = null)
            else -> task
        }
    }
}

internal fun isDeviceCharging(context: Context): Boolean {
    val bm = context.getSystemService(BatteryManager::class.java)
    if (bm != null) return bm.isCharging
    val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
    return status == BatteryManager.BATTERY_STATUS_CHARGING ||
        status == BatteryManager.BATTERY_STATUS_FULL
}

internal fun isNetworkConnected(context: Context): Boolean {
    val cm = context.getSystemService(ConnectivityManager::class.java) ?: return true
    val network = cm.activeNetwork ?: return false
    val caps = cm.getNetworkCapabilities(network) ?: return false
    return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
}

internal class ChapterJobs(private val app: Context, private val dao: KomaDao) {
    private enum class RunnerState { IDLE, DRAINING, TEARING_DOWN }

    private val manager get() = WorkManager.getInstance(app)
    private val writes = Mutex()

    private var runnerState = RunnerState.IDLE
    private var teardownKickScheduled = false
    private var activeTaskKey: String? = null
    private var activeTaskRequest: String? = null
    private var activeTaskJob: Job? = null

    fun schedule(hours: Int, wifiOnly: Boolean) {
        require(hours in setOf(6, 12, 24))
        val constraint = if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
        val request = PeriodicWorkRequestBuilder<ChapterUpdateWorker>(hours.toLong(), TimeUnit.HOURS)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(constraint).build())
            .build()
        manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.UPDATE, request)
    }

    fun checkNow() {
        val request = OneTimeWorkRequestBuilder<ChapterUpdateWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        manager.enqueueUniqueWork(CHECK_NOW, ExistingWorkPolicy.KEEP, request)
    }

    private fun buildQueueRequest(expedited: Boolean) =
        OneTimeWorkRequestBuilder<DownloadAndTranslateWorker>().apply {
            if (expedited) {
                setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }
        }.build()

    private fun kickLocked(expedited: Boolean) {
        when (runnerState) {
            RunnerState.DRAINING -> {
                // Active worker loop will pick up the newly inserted/updated DB row before exiting.
                manager.enqueueUniqueWork(QUEUE_WORK, ExistingWorkPolicy.KEEP, buildQueueRequest(expedited))
            }
            RunnerState.TEARING_DOWN -> {
                // Active worker already exited its drain loop and is synchronously unloading the LLM;
                // chain a single follow-up worker so the new task can NEVER be stranded.
                if (!teardownKickScheduled) {
                    teardownKickScheduled = true
                    manager.enqueueUniqueWork(QUEUE_WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, buildQueueRequest(expedited))
                }
            }
            RunnerState.IDLE -> {
                manager.enqueueUniqueWork(QUEUE_WORK, ExistingWorkPolicy.KEEP, buildQueueRequest(expedited))
            }
        }
    }

    private fun scheduleNetworkWake() {
        val request = OneTimeWorkRequestBuilder<QueueWakeWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .build()
        manager.enqueueUniqueWork(QUEUE_NETWORK_KICK, ExistingWorkPolicy.REPLACE, request)
    }

    private fun cancelNetworkWake() {
        runCatching { manager.cancelUniqueWork(QUEUE_NETWORK_KICK) }
    }

    private fun scheduleChargingWake() {
        val request = OneTimeWorkRequestBuilder<QueueWakeWorker>()
            .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
            .build()
        manager.enqueueUniqueWork(QUEUE_CHARGING_KICK, ExistingWorkPolicy.REPLACE, request)
    }

    private fun cancelChargingWake() {
        runCatching { manager.cancelUniqueWork(QUEUE_CHARGING_KICK) }
    }

    private fun evaluate(storage: Storage, tasks: List<DownloadTask>, deferredKeys: Set<String> = emptySet()) =
        evaluateQueueTasks(
            tasks = tasks,
            deferredKeys = deferredKeys,
            isDownloaded = { storage.local.file(it.chapter) != null },
            isOnline = isNetworkConnected(app),
            chargingOnlySetting = storage.charging(),
            isDeviceCharging = isDeviceCharging(app)
        )

    private fun updateWakeKickers(eval: QueueEvaluation) {
        if (eval.hasNetworkBlocked) scheduleNetworkWake() else cancelNetworkWake()
        if (eval.hasChargingBlocked) scheduleChargingWake() else cancelChargingWake()
    }

    suspend fun kick(storage: Storage, expedited: Boolean) = writes.withLock {
        val eval = evaluate(storage, dao.taskList())
        if (eval.nextRunnable != null) {
            kickLocked(expedited = expedited || eval.hasImmediateRunnable)
        }
        updateWakeKickers(eval)
    }

    suspend fun chargingChanged(storage: Storage) = writes.withLock {
        val eval = evaluate(storage, dao.taskList())
        if (eval.nextRunnable != null) {
            kickLocked(expedited = eval.hasImmediateRunnable)
        }
        updateWakeKickers(eval)
    }

    suspend fun start(task: DownloadTask, storage: Storage) = writes.withLock {
        val job = task.copy(request = UUID.randomUUID().toString(), state = "QUEUED", error = null)
        dao.putTask(job)
        // If an older request for the exact same chapter was currently active, abort that single child task.
        if (activeTaskKey == job.key) {
            activeTaskJob?.cancel()
        }
        val eval = evaluate(storage, dao.taskList())
        if (eval.nextRunnable != null) {
            kickLocked(expedited = job.immediate || eval.hasImmediateRunnable)
        }
        updateWakeKickers(eval)
    }

    suspend fun stop(task: DownloadTask, pause: Boolean, storage: Storage) = writes.withLock {
        if (dao.task(task.key)?.request != task.request) return@withLock
        if (pause) dao.advance(task.key, task.request, "PAUSED", task.progress, null)
        else dao.removeTask(task.key, task.request)
        // Cancel ONLY this single chapter's child job so other chapters in the draining queue keep going!
        if (activeTaskKey == task.key && activeTaskRequest == task.request) {
            storage.translator.cancelActive()
            activeTaskJob?.cancel()
        }
        // Also cancel any legacy per-chapter work from pre-upgrade installs.
        runCatching { manager.cancelUniqueWork("download-" + task.key) }
        val eval = evaluate(storage, dao.taskList())
        if (eval.nextRunnable == null && runnerState == RunnerState.IDLE) {
            runCatching { manager.cancelUniqueWork(QUEUE_WORK) }
            storage.translator.unloadIfIdle()
        }
        updateWakeKickers(eval)
    }

    suspend fun reconcile(storage: Storage) = withContext(Dispatchers.IO) {
        val infos = runCatching {
            runInterruptible { manager.getWorkInfosForUniqueWork(QUEUE_WORK).get() }
        }.getOrDefault(emptyList())
        val workerRunning = infos.any { it.state == WorkInfo.State.RUNNING }
        writes.withLock {
            if (!workerRunning && runnerState == RunnerState.IDLE) {
                dao.resetActiveTasks()
            }
            val tasks = dao.taskList()
            // Retire any legacy per-chapter unique works from earlier versions so they never collide.
            for (task in tasks) {
                runCatching { manager.cancelUniqueWork("download-" + task.key) }
            }
            val eval = evaluate(storage, tasks)
            if (eval.nextRunnable != null) {
                kickLocked(expedited = eval.hasImmediateRunnable)
            } else if (!workerRunning && runnerState == RunnerState.IDLE) {
                // No runnable tasks (all paused/errored/blocked): cancel any stale queued worker so it never wakes idle.
                runCatching { manager.cancelUniqueWork(QUEUE_WORK) }
            }
            updateWakeKickers(eval)
        }
    }

    suspend fun onWorkerStart() = writes.withLock {
        runnerState = RunnerState.DRAINING
        teardownKickScheduled = false
    }

    suspend fun pickNextTaskOrBeginTeardown(
        storage: Storage,
        deferredKeys: Set<String>
    ): QueueEvaluation = writes.withLock {
        val eval = evaluate(storage, dao.taskList(), deferredKeys)
        if (eval.nextRunnable == null) {
            runnerState = RunnerState.TEARING_DOWN
            teardownKickScheduled = false
        }
        eval
    }

    suspend fun beginTeardown() = writes.withLock {
        if (runnerState == RunnerState.DRAINING) {
            runnerState = RunnerState.TEARING_DOWN
            teardownKickScheduled = false
        }
    }

    suspend fun registerActiveTask(key: String, request: String, job: Job) = writes.withLock {
        activeTaskKey = key
        activeTaskRequest = request
        activeTaskJob = job
    }

    suspend fun clearActiveTask(key: String, request: String) = writes.withLock {
        if (activeTaskKey == key && activeTaskRequest == request) {
            activeTaskKey = null
            activeTaskRequest = null
            activeTaskJob = null
        }
    }

    suspend fun onWorkerFinish(needsNetworkWake: Boolean, needsChargingWake: Boolean) = writes.withLock {
        runnerState = RunnerState.IDLE
        teardownKickScheduled = false
        activeTaskKey = null
        activeTaskRequest = null
        activeTaskJob = null
        if (needsNetworkWake) scheduleNetworkWake() else cancelNetworkWake()
        if (needsChargingWake) scheduleChargingWake() else cancelChargingWake()
    }
}

internal class ChapterNotifications(private val context: Context) {
    private val manager get() = requireNotNull(context.getSystemService(NotificationManager::class.java))
    @Volatile private var downloadsChannelReady = false

    private fun ensureDownloadsChannel() {
        if (!downloadsChannelReady) {
            manager.createNotificationChannel(
                NotificationChannel(DOWNLOADS, "Скачивание и перевод", NotificationManager.IMPORTANCE_LOW)
            )
            downloadsChannelReady = true
        }
    }

    private fun build(id: String, icon: Int, title: String): NotificationCompat.Builder {
        val notification = NotificationCompat.Builder(context, id).setSmallIcon(icon)
            .setContentTitle(title).setOnlyAlertOnce(true)
        context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { intent ->
            notification.setContentIntent(PendingIntent.getActivity(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        }
        return notification
    }

    fun newChapters(manga: Manga, added: List<Chapter>) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel(UPDATES, "Новые главы", NotificationManager.IMPORTANCE_DEFAULT))
        val numbers = added.sortedByDescending { it.number }.joinToString(", ", limit = 5) {
            it.number.toString().removeSuffix(".0")
        }
        val icon = android.R.drawable.stat_notify_more
        val detail = build(UPDATES, icon, manga.displayTitle()).setAutoCancel(true)
            .setContentText("Гл. $numbers").setGroup(GROUP).build()
        manager.notify(manga.key, 1, detail)
        val summary = build(UPDATES, icon, "Новые главы").setGroup(GROUP).setGroupSummary(true)
            .setContentText("${manga.displayTitle()} · $numbers").setAutoCancel(true).build()
        manager.notify(GROUP, 0, summary)
    }

    fun progress(
        id: Int,
        label: String,
        translating: Boolean,
        progress: Float,
        detail: String? = null,
        subText: String? = null,
        expandedText: String? = null
    ): ForegroundInfo {
        ensureDownloadsChannel()
        val percent = (progress * 100).roundToInt().coerceIn(0, 100)
        val action = if (translating) "Перевод" else "Скачивание"
        val text = detail?.takeIf { it.isNotBlank() } ?: "$action · $percent %"
        val builder = build(DOWNLOADS, android.R.drawable.stat_sys_download, label)
            .setOngoing(true)
            .setContentText(text)
            .setProgress(100, percent, false)
        subText?.takeIf { it.isNotBlank() }?.let { builder.setSubText(it) }
        expandedText?.takeIf { it.isNotBlank() }?.let {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(it))
        }
        val notification: Notification = builder.build()
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(id, notification)
    }

    fun readerNotification(
        statusText: String,
        title: String = "Koma · Перевод в фоне",
        progressDone: Int = 0,
        progressTotal: Int = 0
    ): Notification {
        ensureDownloadsChannel()
        val indeterminate = progressTotal <= 0
        val max = if (indeterminate) 0 else progressTotal
        val current = if (indeterminate) 0 else progressDone.coerceIn(0, progressTotal)
        return build(DOWNLOADS, android.R.drawable.stat_sys_download, title.ifBlank { "Koma · Перевод в фоне" })
            .setOngoing(true)
            .setContentText(statusText.ifBlank { "Перевод страниц в фоне" })
            .setProgress(max, current, indeterminate)
            .build()
    }

    fun notifyFallback(id: Int, info: ForegroundInfo) {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        runCatching { manager.notify(id, info.notification) }
    }

    fun cancel(id: Int) {
        runCatching { manager.cancel(id) }
    }
}

class ChapterUpdateWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val storage = (applicationContext as StorageHost).storage
        for (book in storage.dao.followed()) {
            ensureActive()
            try {
                val primary = storage.source(book.manga.sourceId).getChapters(book.manga)
                val primaryLangs = primary.mapTo(hashSetOf()) { it.language.lowercase().substringBefore('-') }
                val altChapters = book.manga.altSources.flatMap { ref ->
                    try {
                        val altManga = book.manga.copy(
                            id = ref.id,
                            sourceId = ref.sourceId,
                            url = ref.url,
                            extra = ref.extra
                        )
                        storage.source(ref.sourceId).getChapters(altManga)
                            .filter { it.language.lowercase().substringBefore('-') !in primaryLangs }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        emptyList()
                    }
                }
                storage.merge(book.manga, primary + altChapters)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                storage.dao.failure(book.key, error.message ?: "Ошибка источника")
            }
        }
        storage.dao.cache(Feed("last-chapter-check", ""))
        Result.success()
    }
}

/**
 * Lightweight constraint-triggered kicker (network returned or charger connected) that wakes
 * the single draining queue worker without holding NetworkType.CONNECTED during offline translation.
 */
class QueueWakeWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val storage = (applicationContext as StorageHost).storage
        storage.kickQueue(expedited = false)
        Result.success()
    }
}

class DownloadAndTranslateWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    private enum class TaskOutcome { COMPLETED, DOWNLOADED, DEFER_CHARGING }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notices = ChapterNotifications(applicationContext)
        return notices.progress(QUEUE_NOTIF_ID, "Koma · Очередь глав", translating = false, progress = 0f, detail = "Подготовка…")
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val workerJob = coroutineContext[Job]
        val storage = (applicationContext as StorageHost).storage
        val dao = storage.dao
        val jobs = storage.jobs
        val notices = ChapterNotifications(applicationContext)
        var foregroundBlocked = false

        // Acquire ForegroundService as the VERY FIRST operation before any DB or disk I/O
        // so foreground-initiated queues promote to dataSync FGS while the app is still TOP.
        val initialInfo = getForegroundInfo()
        try {
            setForeground(initialInfo)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IllegalStateException) {
            foregroundBlocked = true
            notices.notifyFallback(QUEUE_NOTIF_ID, initialInfo)
        } catch (_: SecurityException) {
            foregroundBlocked = true
            notices.notifyFallback(QUEUE_NOTIF_ID, initialInfo)
        }

        val deferredKeys = mutableSetOf<String>()
        var needsNetworkWake = false
        var needsChargingWake = false
        var needsRetry = false

        try {
            // Run the entire queue drain inside ONE runAsBackgroundWorker session so the warm LLM
            // stays resident across consecutive chapters and synchronously unloads BEFORE doWork() returns.
            storage.translator.runAsBackgroundWorker {
                jobs.onWorkerStart()
                try {
                    while (true) {
                        ensureActive()
                        val eval = jobs.pickNextTaskOrBeginTeardown(storage, deferredKeys)
                        if (eval.hasNetworkBlocked) needsNetworkWake = true
                        if (eval.hasChargingBlocked) needsChargingWake = true
                        val task = eval.nextRunnable ?: break

                        val chapter = task.chapter
                        val mangaKey = dao.chapter(chapter.key)?.mangaKey ?: "${chapter.sourceId}:${chapter.mangaId}"
                        val mangaTitle = dao.item(mangaKey)?.manga?.displayTitle() ?: chapter.title
                        val label = "$mangaTitle · Гл. ${chapter.number.toString().removeSuffix(".0")}"
                        val pendingOthers = (dao.taskList().count { it.state != "PAUSED" && it.state != "ERROR" } - 1).coerceAtLeast(0)
                        var lastProgress = task.progress
                        val showLock = Mutex()
                        val throttle = ProgressThrottle()

                        suspend fun show(
                            state: String,
                            value: Float,
                            detail: String? = null,
                            subText: String? = null,
                            expandedText: String? = null,
                            indeterminate: Boolean = false
                        ) {
                            currentCoroutineContext().ensureActive()
                            showLock.withLock {
                                currentCoroutineContext().ensureActive()
                                val nowMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())
                                val decision = throttle.evaluate(state, value, detail, nowMs)
                                lastProgress = decision.progress
                                if (decision.writeDb) {
                                    if (dao.advance(task.key, task.request, state, decision.progress, null) == 0) {
                                        throw CancellationException("Task paused or replaced")
                                    }
                                }
                                storage.updateTaskLiveInfo(
                                    task.key,
                                    buildTaskLiveInfo(state, decision.progress, detail, indeterminate)
                                )
                                if (decision.notify) {
                                    val fullSub = when {
                                        subText.isNullOrBlank() && pendingOthers > 0 -> "Ещё $pendingOthers в очереди"
                                        !subText.isNullOrBlank() && pendingOthers > 0 -> "$subText · +$pendingOthers в очереди"
                                        else -> subText
                                    }
                                    val info = notices.progress(
                                        id = QUEUE_NOTIF_ID,
                                        label = label,
                                        translating = state == "TRANSLATING",
                                        progress = decision.progress,
                                        detail = detail,
                                        subText = fullSub,
                                        expandedText = expandedText
                                    )
                                    if (!foregroundBlocked) {
                                        try {
                                            setForeground(info)
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (_: IllegalStateException) {
                                            foregroundBlocked = true
                                            notices.notifyFallback(QUEUE_NOTIF_ID, info)
                                        } catch (_: SecurityException) {
                                            foregroundBlocked = true
                                            notices.notifyFallback(QUEUE_NOTIF_ID, info)
                                        }
                                    } else {
                                        notices.notifyFallback(QUEUE_NOTIF_ID, info)
                                    }
                                }
                            }
                        }

                        val taskJob = Job(workerJob)
                        jobs.registerActiveTask(task.key, task.request, taskJob)
                        try {
                            val outcome = withContext(taskJob) {
                                processTask(task, storage, dao, ::show)
                            }
                            if (outcome == TaskOutcome.DEFER_CHARGING) {
                                deferredKeys.add(task.key)
                                needsChargingWake = true
                            }
                        } catch (cancel: CancellationException) {
                            withContext(NonCancellable) {
                                dao.resetTaskIfActive(task.key, task.request)
                            }
                            if (workerJob?.isActive != true) {
                                throw cancel
                            }
                            // Only this single task was paused/cancelled/replaced; keep draining remaining chapters.
                        } catch (mem: MemoryPressureException) {
                            Log.w(TAG, "Memory pressure during ${task.key}: ${mem.message}")
                            withContext(NonCancellable) {
                                dao.resetTaskIfActive(task.key, task.request)
                            }
                            needsRetry = true
                            jobs.beginTeardown()
                            break
                        } catch (io: IOException) {
                            val canRetry = runAttemptCount < 2
                            if (canRetry) {
                                withContext(NonCancellable) {
                                    dao.advance(task.key, task.request, "QUEUED", lastProgress, io.message ?: "Ошибка сети")
                                }
                                deferredKeys.add(task.key)
                                if (!isNetworkConnected(applicationContext)) {
                                    needsNetworkWake = true
                                } else {
                                    needsRetry = true
                                }
                            } else {
                                withContext(NonCancellable) {
                                    dao.advance(
                                        task.key,
                                        task.request,
                                        "ERROR",
                                        lastProgress,
                                        io.message ?: "Не удалось обработать главу"
                                    )
                                }
                            }
                        } catch (error: Throwable) {
                            if (error is CancellationException) throw error
                            Log.e(TAG, "Task ${task.key} failed (${error.javaClass.simpleName}): ${error.message}")
                            val msg = when (error) {
                                is OutOfMemoryError -> "Не хватило оперативной памяти для перевода"
                                else -> error.message ?: "Не удалось обработать главу"
                            }
                            withContext(NonCancellable) {
                                dao.advance(task.key, task.request, "ERROR", lastProgress, msg)
                            }
                            if (error is OutOfMemoryError) {
                                runCatching { storage.translator.unloadWarm() }
                            }
                        } finally {
                            taskJob.cancel()
                            storage.clearTaskLiveInfo(task.key)
                            jobs.clearActiveTask(task.key, task.request)
                        }
                    }
                } finally {
                    withContext(NonCancellable) {
                        jobs.beginTeardown()
                    }
                }
            }
            if (needsRetry) Result.retry() else Result.success()
        } finally {
            withContext(NonCancellable) {
                jobs.onWorkerFinish(needsNetworkWake, needsChargingWake)
                if (foregroundBlocked) notices.cancel(QUEUE_NOTIF_ID)
            }
        }
    }

    private suspend fun processTask(
        task: DownloadTask,
        storage: Storage,
        dao: KomaDao,
        show: suspend (state: String, value: Float, detail: String?, subText: String?, expandedText: String?, indeterminate: Boolean) -> Unit
    ): TaskOutcome {
        val chapter = task.chapter
        val alreadyStored = storage.local.file(chapter) != null

        if (!alreadyStored) {
            val dlSub = "Скачивание"
            show("DOWNLOADING", 0f, "Получаем список страниц…", dlSub, null, true)
            storage.store(chapter) { done, total ->
                val frac = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 1f
                show("DOWNLOADING", frac, "Скачивание · $done / $total стр.", dlSub, null, false)
            }
            if (!task.translate) {
                dao.removeTask(task.key, task.request)
                return TaskOutcome.COMPLETED
            }
            // Persist downloaded state (resetting progress to 0% for the upcoming translation phase)
            // and yield back to the queue loop so any other undownloaded chapters download first.
            if (dao.advance(task.key, task.request, "QUEUED", 0f, null) == 0) {
                throw CancellationException("Task paused or replaced")
            }
            val postDownload = task.copy(progress = 0f, state = "QUEUED")
            if (storage.isTaskWaitingForCharger(postDownload)) {
                return TaskOutcome.DEFER_CHARGING
            }
            return TaskOutcome.DOWNLOADED
        }

        if (!task.translate || chapter.language.equals("ru", ignoreCase = true)) {
            dao.removeTask(task.key, task.request)
            return TaskOutcome.COMPLETED
        }

        if (storage.isTaskWaitingForCharger(task.copy(state = "QUEUED"))) {
            return TaskOutcome.DEFER_CHARGING
        }

        show("TRANSLATING", 0f, "Получаем список страниц…", "Перевод", null, true)
        val pages = storage.pages(chapter)
        show("TRANSLATING", 0f, "Подготовка перевода · ${pages.size} стр.", "Перевод", null, true)
        storage.translateChapterStored(chapter, pages) { update ->
            show(
                "TRANSLATING",
                update.progress,
                update.detail,
                update.subText,
                update.expandedText,
                update.indeterminate
            )
        }
        dao.removeTask(task.key, task.request)
        return TaskOutcome.COMPLETED
    }
}
