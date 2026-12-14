package app.koma.reader.storage

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

const val CHECK_NOW = "chapters-now"
private const val PERIODIC = "chapter-updates"
private const val UPDATES = "updates"
private const val DOWNLOADS = "downloads"
private const val GROUP = "app.koma.reader.new"
private const val CHAPTER_KEY = "chapter-key"
private const val JOB_ID = "job-id"
private const val TRANSLATE = "translate"
private const val DOWNLOAD_AND_TRANSLATE = "download-and-translate"

internal class ChapterJobs(private val app: Context, private val dao: KomaDao) {
    private val manager get() = WorkManager.getInstance(app)
    private val writes = Mutex()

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

    private fun translation(task: DownloadTask, chargingOnly: Boolean) =
        OneTimeWorkRequestBuilder<DownloadAndTranslateWorker>()
            .setId(UUID.fromString(task.request))
            .setConstraints(Constraints.Builder().setRequiresCharging(chargingOnly).build())
            .setInputData(workDataOf(CHAPTER_KEY to task.key, JOB_ID to task.request, TRANSLATE to true))
            .build()

    suspend fun chargingChanged(chargingOnly: Boolean) = writes.withLock {
        for (task in dao.tasks().first()) {
            if (task.translate && !task.immediate && task.state != "PAUSED" && task.state != "ERROR") {
                runCatching { manager.updateWork(translation(task, chargingOnly)) }
            }
        }
    }

    suspend fun start(task: DownloadTask, requiresNetwork: Boolean, chargingOnly: Boolean) = writes.withLock {
        val job = task.copy(request = UUID.randomUUID().toString())
        val name = "download-" + job.key
        dao.putTask(job)
        // Only split download -> translate into two WorkManager steps when translation must wait for charger.
        // Otherwise run both in ONE continuous Foreground Service so Android 12–16 never rejects FGS restart in background!
        if (requiresNetwork && job.translate && !chargingOnly) {
            val combined = OneTimeWorkRequestBuilder<DownloadAndTranslateWorker>()
                .setId(UUID.fromString(job.request))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(
                    workDataOf(
                        CHAPTER_KEY to job.key,
                        JOB_ID to job.request,
                        DOWNLOAD_AND_TRANSLATE to true
                    )
                )
                .build()
            manager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, combined)
        } else if (requiresNetwork) {
            val download = OneTimeWorkRequestBuilder<DownloadAndTranslateWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(CHAPTER_KEY to job.key, JOB_ID to job.request))
                .build()
            val chain = manager.beginUniqueWork(name, ExistingWorkPolicy.REPLACE, download)
            if (job.translate) chain.then(translation(job, chargingOnly)).enqueue() else chain.enqueue()
        } else {
            manager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, translation(job, chargingOnly))
        }
        Unit
    }

    suspend fun stop(task: DownloadTask, pause: Boolean) = writes.withLock {
        if (dao.task(task.key)?.request != task.request) return@withLock
        if (pause) dao.advance(task.key, task.request, "PAUSED", task.progress, null)
        else dao.removeTask(task.key, task.request)
        manager.cancelUniqueWork("download-" + task.key)
        Unit
    }
}

internal class ChapterNotifications(private val context: Context) {
    private val manager get() = requireNotNull(context.getSystemService(NotificationManager::class.java))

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
        val detail = build(UPDATES, icon, manga.title).setAutoCancel(true)
            .setContentText("Гл. $numbers").setGroup(GROUP).build()
        manager.notify(manga.key, 1, detail)
        val summary = build(UPDATES, icon, "Новые главы").setGroup(GROUP).setGroupSummary(true)
            .setContentText("${manga.title} · $numbers").setAutoCancel(true).build()
        manager.notify(GROUP, 0, summary)
    }

    fun progress(
        id: Int,
        label: String,
        translating: Boolean,
        progress: Float,
        detail: String? = null
    ): ForegroundInfo {
        manager.createNotificationChannel(NotificationChannel(DOWNLOADS, "Скачивание и перевод", NotificationManager.IMPORTANCE_LOW))
        val percent = (progress * 100).roundToInt().coerceIn(0, 100)
        val action = if (translating) "Перевод" else "Скачивание"
        val text = detail?.takeIf { it.isNotBlank() } ?: "$action · $percent %"
        val notification: Notification = build(DOWNLOADS, android.R.drawable.stat_sys_download, label)
            .setOngoing(true).setContentText(text)
            .setProgress(100, percent, false).build()
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(id, notification)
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
                val chapters = storage.source(book.manga.sourceId).getChapters(book.manga)
                storage.merge(book.manga, chapters)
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

class DownloadAndTranslateWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    private val notifId get() = id.hashCode() or 1

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val notices = ChapterNotifications(applicationContext)
        return notices.progress(notifId, "Koma · Обработка главы", inputData.getBoolean(TRANSLATE, false), 0f)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val key = inputData.getString(CHAPTER_KEY) ?: return@withContext Result.failure()
        val storage = (applicationContext as StorageHost).storage
        val dao = storage.dao
        val task = dao.task(key)?.takeIf { it.request == inputData.getString(JOB_ID) && it.state != "PAUSED" }
            ?: return@withContext Result.success()
        val chapter = task.chapter
        val name = dao.item("${chapter.sourceId}:${chapter.mangaId}")?.manga?.title ?: chapter.title
        val label = "$name · Гл. ${chapter.number.toString().removeSuffix(".0")}"
        val notices = ChapterNotifications(applicationContext)
        var progress = task.progress
        var foregroundBlocked = false
        suspend fun show(state: String, value: Float, detail: String? = null) {
            ensureActive()
            progress = value
            if (dao.advance(key, task.request, state, value, null) == 0) throw CancellationException()
            val info = notices.progress(notifId, label, state == "TRANSLATING", value, detail)
            if (!foregroundBlocked) {
                try {
                    setForeground(info)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: IllegalStateException) {
                    // Android 12–16 ForegroundServiceStartNotAllowedException when started/resumed in background:
                    // continue translating cleanly and update a standard progress notification instead of failing!
                    foregroundBlocked = true
                    notices.notifyFallback(notifId, info)
                } catch (_: SecurityException) {
                    foregroundBlocked = true
                    notices.notifyFallback(notifId, info)
                }
            } else {
                notices.notifyFallback(notifId, info)
            }
        }
        try {
            val combined = inputData.getBoolean(DOWNLOAD_AND_TRANSLATE, false)
            val translateOnly = inputData.getBoolean(TRANSLATE, false)
            val fraction = if (task.translate) 0.5f else 1f
            when {
                combined -> {
                    show("DOWNLOADING", 0f, "Скачивание главы…")
                    storage.store(chapter) { frac ->
                        show("DOWNLOADING", frac * fraction)
                    }
                    val pages = storage.pages(chapter)
                    show("TRANSLATING", fraction, "Подготовка перевода · ${pages.size} стр.")
                    storage.translateChapterStored(chapter, pages) { frac, detail ->
                        show("TRANSLATING", fraction + (1f - fraction) * frac, detail)
                    }
                }
                translateOnly -> {
                    val pages = storage.pages(chapter)
                    show("TRANSLATING", fraction, "Подготовка перевода · ${pages.size} стр.")
                    storage.translateChapterStored(chapter, pages) { frac, detail ->
                        show("TRANSLATING", fraction + (1f - fraction) * frac, detail)
                    }
                }
                else -> {
                    show("DOWNLOADING", 0f, "Скачивание главы…")
                    storage.store(chapter) { frac -> show("DOWNLOADING", frac * fraction) }
                    if (task.translate) {
                        dao.advance(key, task.request, "QUEUED", fraction, null)
                        return@withContext Result.success()
                    }
                }
            }
            dao.removeTask(key, task.request)
            Result.success()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            val retry = error is IOException && runAttemptCount < 2
            dao.advance(key, task.request, if (retry) "QUEUED" else "ERROR", progress,
                error.message ?: "Не удалось обработать главу")
            if (retry) Result.retry() else Result.failure()
        } finally {
            if (foregroundBlocked) notices.cancel(notifId)
        }
    }
}
