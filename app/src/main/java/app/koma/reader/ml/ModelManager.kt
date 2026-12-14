package app.koma.reader.ml

import android.content.Context
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ModelNotInstalledException(
    val profileId: String,
    val modelName: String,
    val sizeBytes: Long
) : IOException("Модель «$modelName» ещё не скачана")

interface ModelDownloadListener {
    fun onDownloadStarted(modelName: String, downloadedBytes: Long, totalBytes: Long)
    fun onDownloadProgress(modelName: String, downloadedBytes: Long, totalBytes: Long)
    fun onDownloadFinished(anyActive: Boolean, completedName: String?, error: String?)
}

class ModelManager internal constructor(
    private val root: File,
    client: OkHttpClient,
    private val importRoot: File? = null
) {
    constructor(context: Context, client: OkHttpClient) : this(
        root = File(context.filesDir, "models"),
        client = client,
        importRoot = context.getExternalFilesDir(null)?.let { File(it, "models_import") }
    )
    private val http = client.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followSslRedirects(false)
        .build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = mutableMapOf<String, Job>()
    private val transfer = Mutex()
    private val pruning = AtomicBoolean(false)
    private val importing = AtomicBoolean(false)

    /** Optional hook invoked before deleting a model directory (e.g. unload warm native LLM under Stages.exclusive). */
    @Volatile var onBeforeDelete: (suspend (String) -> Unit)? = null
    @Volatile var downloadListener: ModelDownloadListener? = null
    val specs = manifest.values.map { it.spec }
    val translatorSpecs = specs.filter { it.isTranslator }
    val ocrSpecs = specs.filter { !it.isTranslator }
    private val progress = MutableStateFlow(manifest.mapValues { (_, bundle) -> bundle.status() })
    val states: StateFlow<Map<String, ModelState>> = progress.asStateFlow()

    init {
        schedulePruneRemovedModels()
        scheduleImportStagedModels()
    }

    private fun directory(id: String) = File(root, id)
    private fun Bundle.path(file: ModelFile) = File(directory(spec.id), file.name)
    private val File.partial get() = File(parentFile, "$name.part")
    private fun Bundle.status(): ModelState {
        // Finished files only appear via atomic rename after digest verification.
        var installed = true
        val downloaded = files.sumOf { entry ->
            val file = path(entry)
            if (file.length() == entry.bytes) entry.bytes else {
                installed = false
                file.partial.length().coerceAtMost(entry.bytes)
            }
        }
        return ModelState(downloaded, installed)
    }

    private fun update(id: String, state: ModelState) {
        progress.update { it + (id to state) }
    }

    /** Re-scan local filesDir/models/ (e.g. after adb push or external cleanup). */
    fun refresh() {
        schedulePruneRemovedModels()
        scheduleImportStagedModels()
        progress.update { current ->
            manifest.mapValues { (id, bundle) ->
                val prev = current[id]
                if (prev?.running == true) prev else bundle.status()
            }
        }
    }

    private fun scheduleImportStagedModels() {
        val staging = importRoot ?: return
        if (!staging.exists() || !staging.isDirectory) return
        if (!importing.compareAndSet(false, true)) return
        scope.launch {
            try {
                importStagedModels(staging)
            } finally {
                importing.set(false)
            }
        }
    }

    /**
     * Import SHA-256-verified models staged in app-private external storage
     * (`Android/data/<pkg>/files/models_import/<id>/<file>`) into [root] and remove staged copies.
     */
    internal suspend fun importStagedModels(
        stagingRoot: File? = importRoot,
        catalog: Map<String, Bundle> = manifest
    ): Int {
        if (stagingRoot == null || !stagingRoot.exists() || !stagingRoot.isDirectory) return 0
        var importedCount = 0
        for ((id, bundle) in catalog) {
            val stagedDir = File(stagingRoot, id)
            if (!stagedDir.isDirectory) continue
            val isDownloading = synchronized(this) { jobs[id]?.isCompleted == false }
            if (isDownloading) continue
            val hasCandidates = bundle.files.any { File(stagedDir, it.name).isFile }
            if (!hasCandidates) continue
            transfer.withLock {
                val stillDownloading = synchronized(this@ModelManager) { jobs[id]?.isCompleted == false }
                if (stillDownloading) return@withLock
                var touched = false
                try {
                    for (entry in bundle.files) {
                        val staged = File(stagedDir, entry.name)
                        if (!staged.isFile) continue
                        val dest = bundle.path(entry)
                        if (dest.length() == entry.bytes) {
                            staged.delete()
                            continue
                        }
                        if (staged.length() != entry.bytes) continue
                        if (!touched) {
                            touched = true
                            update(id, bundle.status().copy(running = true, error = null))
                        }
                        val folder = directory(id)
                        if (!folder.mkdirs() && !folder.isDirectory) continue
                        if (folder.usableSpace < entry.bytes) {
                            runCatching { Log.w(TAG, "Not enough space to import staged $id/${entry.name}") }
                            continue
                        }
                        val temp = dest.partial
                        if (temp.exists()) temp.delete()
                        val digest = MessageDigest.getInstance("SHA-256")
                        var copied = 0L
                        staged.inputStream().use { input ->
                            FileOutputStream(temp).buffered().use { output ->
                                val buf = ByteArray(1024 * 1024)
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val count = input.read(buf)
                                    if (count < 0) break
                                    digest.update(buf, 0, count)
                                    output.write(buf, 0, count)
                                    copied += count
                                }
                            }
                        }
                        val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                        if (copied == entry.bytes && actualSha == entry.sha256 && temp.renameTo(dest)) {
                            staged.delete()
                            importedCount++
                            runCatching { Log.i(TAG, "Imported staged model $id/${entry.name} (${entry.bytes} bytes)") }
                        } else {
                            temp.delete()
                            runCatching { Log.w(TAG, "Rejected staged $id/${entry.name}: size=$copied sha=$actualSha") }
                        }
                    }
                    if (stagedDir.listFiles()?.isEmpty() == true) stagedDir.delete()
                } finally {
                    if (touched) update(id, bundle.status())
                }
            }
        }
        if (stagingRoot.listFiles()?.isEmpty() == true) stagingRoot.delete()
        return importedCount
    }

    private fun schedulePruneRemovedModels() {
        if (!pruning.compareAndSet(false, true)) return
        scope.launch {
            try {
                pruneRemovedModels(root)
            } finally {
                pruning.set(false)
            }
        }
    }

    /**
     * Delete orphaned subdirectories in [modelsRoot] whose names are no longer in [manifest]
     * while skipping active downloads.
     */
    fun pruneRemovedModels(modelsRoot: File = root): Long {
        val activeIds = synchronized(this) {
            jobs.filterValues { !it.isCompleted }.keys.toSet()
        }
        return Companion.pruneRemovedModels(modelsRoot, activeIds)
    }

    fun download(id: String) {
        start(manifest.getValue(id))
    }

    @Synchronized
    private fun hasOtherActiveDownloadsLocked(excludeId: String? = null): Boolean =
        jobs.any { (k, j) -> k != excludeId && !j.isCompleted }

    @Synchronized
    fun pauseAll() {
        jobs.values.forEach { it.cancel() }
    }

    @Synchronized
    private fun start(bundle: Bundle): Job {
        val id = bundle.spec.id
        jobs[id]?.takeIf { !it.isCompleted }?.let { return it }
        val initial = bundle.status()
        update(id, initial.copy(running = true, error = null))
        runCatching {
            downloadListener?.onDownloadStarted(bundle.spec.name, initial.downloaded, bundle.spec.bytes)
        }
        val job = scope.launch {
            var error: String? = null
            try {
                transfer.withLock {
                    val folder = directory(id)
                    check(folder.mkdirs() || folder.isDirectory) { "Нет доступа к папке моделей" }
                    val required = bundle.spec.bytes - bundle.status().downloaded
                    check(folder.usableSpace >= required) { "Не хватает места для ${bundle.spec.name}" }
                    for (entry in bundle.files) {
                        val dest = bundle.path(entry)
                        if (dest.length() != entry.bytes) fetchWithRetry(bundle, entry, dest)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive) error = e.message ?: "Ошибка загрузки модели"
            } finally {
                val finalState = bundle.status().copy(error = error)
                update(id, finalState)
                val anyActive = synchronized(this@ModelManager) { hasOtherActiveDownloadsLocked(excludeId = id) }
                val completedName = if (finalState.installed && error == null) bundle.spec.name else null
                runCatching {
                    downloadListener?.onDownloadFinished(anyActive, completedName, error)
                }
            }
        }
        jobs[id] = job
        // A tap may cancel the launch before its first instruction, skipping its finally block.
        job.invokeOnCompletion { cause ->
            if (cause is CancellationException) {
                val shouldNotifyIdle = synchronized(this) {
                    if (jobs[id] === job && states.value.getValue(id).running) {
                        update(id, bundle.status())
                        !hasOtherActiveDownloadsLocked(excludeId = id)
                    } else {
                        false
                    }
                }
                if (shouldNotifyIdle) {
                    runCatching { downloadListener?.onDownloadFinished(false, null, null) }
                }
            }
        }
        return job
    }

    @Synchronized
    fun pause(id: String) {
        jobs[id]?.cancel()
    }

    @Synchronized
    fun delete(id: String) {
        val previous = jobs[id]
        val bundle = manifest.getValue(id)
        jobs[id] = scope.launch {
            previous?.cancelAndJoin()
            try {
                onBeforeDelete?.invoke(id)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                runCatching { Log.w(TAG, "onBeforeDelete failed for $id: ${t.message}") }
            }
            val deleted = directory(id).deleteRecursively()
            update(id, bundle.status().copy(error = if (deleted) null else "Не удалось удалить модель"))
        }
    }

    fun isInstalled(id: String): Boolean {
        if (id == "fast") return true
        val bundle = manifest[id] ?: return false
        val fresh = bundle.status()
        if (fresh.installed != states.value[id]?.installed && states.value[id]?.running != true) {
            update(id, fresh)
        }
        return fresh.installed
    }

    internal suspend fun requireFiles(id: String, autoDownload: Boolean = true): File {
        val bundle = manifest.getValue(id)
        val fresh = bundle.status()
        if (fresh.installed) {
            if (!states.value.getValue(id).installed) update(id, fresh)
            return directory(id)
        }
        if (!autoDownload) {
            throw ModelNotInstalledException(id, bundle.spec.name, bundle.spec.bytes)
        }
        start(bundle).join()
        val result = states.value.getValue(id)
        if (!result.installed) throw IOException(result.error ?: "Загрузка модели приостановлена")
        return directory(id)
    }

    private suspend fun fetchWithRetry(bundle: Bundle, entry: ModelFile, dest: File) {
        var attempt = 0
        while (true) {
            try {
                fetch(bundle, entry, dest)
                return
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                val nonRetryable = msg.startsWith("SHA-256") || msg.startsWith("HTTP 4")
                attempt++
                if (nonRetryable || attempt >= 3) throw e
                delay(attempt * 2_000L)
            }
        }
    }

    private suspend fun fetch(bundle: Bundle, entry: ModelFile, dest: File) {
        val temp = dest.partial
        if (temp.length() > entry.bytes) check(temp.delete())
        val offset = temp.length()
        if (offset < entry.bytes) {
            val req = Request.Builder().url(bundle.url(entry)).header("Accept-Encoding", "identity")
            if (offset > 0) req.header("Range", "bytes=$offset-")
            val call = http.newCall(req.build())
            // Cancellation must close the socket even while read() is blocked.
            coroutineScope {
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { call.cancel() }
                }
                try {
                    call.execute().use { response ->
                        val append = when (response.code) {
                            200 -> false
                            206 -> {
                                val range = response.header("Content-Range")
                                check(range == "bytes $offset-${entry.bytes - 1}/${entry.bytes}") { "Неверный диапазон модели" }
                                true
                            }
                            else -> throw IOException("HTTP ${response.code} · ${entry.name}")
                        }
                        val baseline = bundle.status().downloaded - offset
                        var received = if (append) offset else 0L
                        var notified = received
                        response.body.byteStream().use { input ->
                            FileOutputStream(temp, append).buffered().use { output ->
                                val buf = ByteArray(128 * 1024)
                                while (true) {
                                    ensureActive()
                                    val count = input.read(buf)
                                    if (count < 0) break
                                    received += count
                                    check(received <= entry.bytes) { "Размер модели не совпадает" }
                                    output.write(buf, 0, count)
                                    if (received - notified >= 1_048_576) {
                                        val totalDownloaded = baseline + received
                                        update(bundle.spec.id, ModelState(totalDownloaded, running = true))
                                        runCatching {
                                            downloadListener?.onDownloadProgress(
                                                bundle.spec.name,
                                                totalDownloaded,
                                                bundle.spec.bytes
                                            )
                                        }
                                        notified = received
                                    }
                                }
                            }
                        }
                    }
                } finally {
                    watcher.cancel()
                }
            }
        }
        check(temp.length() == entry.bytes) { "Модель загружена частично" }
        val hash = MessageDigest.getInstance("SHA-256")
        temp.inputStream().use { stream ->
            val bytes = ByteArray(256 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = stream.read(bytes)
                if (count < 0) break
                hash.update(bytes, 0, count)
            }
        }
        if (hash.digest().joinToString("") { "%02x".format(it) } != entry.sha256) {
            temp.delete()
            throw IOException("SHA-256 не совпадает · ${entry.name}")
        }
        check(temp.renameTo(dest)) { "Не удалось сохранить модель" }
    }

    companion object {
        private const val TAG = "KomaModels"

        /**
         * Delete orphaned subdirectories in [modelsRoot] whose names are not in [manifest]
         * and not in [activeIds]. Returns total freed bytes.
         */
        fun pruneRemovedModels(modelsRoot: File, activeIds: Set<String> = emptySet()): Long {
            if (!modelsRoot.exists() || !modelsRoot.isDirectory) return 0L
            val children = modelsRoot.listFiles() ?: return 0L
            var freedBytes = 0L
            val removed = mutableListOf<String>()
            for (child in children) {
                if (!child.isDirectory) continue
                val id = child.name
                if (id in manifest.keys || id in activeIds) continue
                val dirBytes = child.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
                if (child.deleteRecursively()) {
                    freedBytes += dirBytes
                    removed += id
                } else {
                    runCatching { Log.w(TAG, "Failed to prune removed model dir: $id") }
                }
            }
            if (removed.isNotEmpty()) {
                val freedMb = freedBytes / (1024.0 * 1024.0)
                runCatching {
                    Log.i(
                        TAG,
                        "Pruned ${removed.size} removed model dir(s) (${removed.joinToString(", ")}), " +
                            "freed %.2f MiB (%d bytes)".format(freedMb, freedBytes)
                    )
                }
            }
            return freedBytes
        }
    }
}

