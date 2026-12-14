package app.koma.reader.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.os.Process
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Collections
import java.util.concurrent.atomic.AtomicLong

internal data class OnnxExecPolicy(
    val threads: Int,
    val threadPriority: Int
)

internal object Onnx {
    private const val TAG = "KomaOnnx"
    private const val OPT_CACHE_DIR = "onnx_opt"
    private const val OPT_CACHE_VERSION = "v2"
    private const val STALE_TMP_AGE_MS = 5 * 60 * 1000L

    private val env by lazy { OrtEnvironment.getEnvironment() }
    private val cacheWriteLock = Any()
    private val optTmpSeq = AtomicLong(0L)
    private val uncacheableOrtKeys = Collections.synchronizedSet(HashSet<String>())

    /** When true (background mode), ONNX scales threads and thread priority based on real thermal status. */
    @Volatile var backgroundEco: Boolean = false

    /** Live Android PowerManager thermal status provider (0=NONE, 1=LIGHT, 2=MODERATE, >=3=SEVERE). */
    @Volatile var thermalStatusProvider: () -> Int = { 0 }

    /**
     * Resolve ONNX thread count and OS thread priority from foreground/background state and device temperature.
     * Avoids pinning cool background OCR into Android's throttled THREAD_PRIORITY_BACKGROUND (+10) cgroup,
     * only stepping down to +10 / 1-2 threads when the device actually warms up (>= MODERATE).
     */
    internal fun resolveExecPolicy(
        perfCores: Int,
        backgroundEco: Boolean,
        thermalStatus: Int
    ): OnnxExecPolicy {
        val perf = perfCores.coerceIn(2, 4)
        return if (!backgroundEco) {
            when {
                thermalStatus <= 1 -> OnnxExecPolicy(perf, Process.THREAD_PRIORITY_DEFAULT)
                thermalStatus == 2 -> OnnxExecPolicy((perf - 1).coerceAtLeast(2), Process.THREAD_PRIORITY_DEFAULT)
                else -> OnnxExecPolicy(2, 2)
            }
        } else {
            when {
                thermalStatus <= 0 -> OnnxExecPolicy(perf.coerceIn(3, 4), 4)
                thermalStatus == 1 -> OnnxExecPolicy((perf - 1).coerceAtLeast(2), 6)
                thermalStatus == 2 -> OnnxExecPolicy(2, Process.THREAD_PRIORITY_BACKGROUND)
                else -> OnnxExecPolicy(1, Process.THREAD_PRIORITY_BACKGROUND)
            }
        }
    }

    internal inline fun <R> withEcoPriority(eco: Boolean = backgroundEco, block: () -> R): R {
        val targetPriority = resolveExecPolicy(
            perfCores = perfThreads(),
            backgroundEco = eco,
            thermalStatus = runCatching { thermalStatusProvider() }.getOrDefault(0)
        ).threadPriority
        if (targetPriority <= Process.THREAD_PRIORITY_DEFAULT) return block()
        val prev = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
        if (prev != null) {
            runCatching { Process.setThreadPriority(targetPriority) }
        }
        return try {
            block()
        } finally {
            if (prev != null) {
                runCatching { Process.setThreadPriority(prev) }
            }
        }
    }

    /** Detect big/performance CPU cores from sysfs; fall back to 4 threads. */
    fun perfThreads(): Int {
        val freqs = runCatching {
            File("/sys/devices/system/cpu").listFiles { f -> f.name.matches(Regex("cpu\\d+")) }
                ?.mapNotNull { dir ->
                    File(dir, "cpufreq/cpuinfo_max_freq").takeIf { it.canRead() }
                        ?.readText()?.trim()?.toLongOrNull()
                }.orEmpty()
        }.getOrDefault(emptyList())
        if (freqs.isNotEmpty()) {
            val peak = freqs.max()
            val perf = freqs.count { it >= peak * 65L / 100L }
            return perf.coerceIn(2, 4)
        }
        return Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    }

    /**
     * `comic-text-detector.onnx` already opens in ~260 ms on pure CPU EP (`MLAS`) without writing a
     * ~95 MB `.ort` copy to flash; Transformer OCR models (`encoder_int8.onnx`, `decoder_int8.onnx`)
     * benefit significantly (~2.2 s saved) from `.ort` disk caching.
     */
    internal fun supportsOrtDiskCache(file: File): Boolean =
        !file.name.contains("detector", ignoreCase = true)

    internal fun optCacheFile(file: File, cacheDir: File, large: Boolean): File {
        val optDir = File(cacheDir, OPT_CACHE_DIR)
        val safeName = safeModelStem(file)
        val optTag = if (large) "${OPT_CACHE_VERSION}_basic" else "${OPT_CACHE_VERSION}_all_cpu"
        return File(optDir, "$safeName-${file.length()}-${file.lastModified()}-$optTag.ort")
    }

    private fun safeModelStem(file: File): String =
        file.nameWithoutExtension.replace(Regex("[^A-Za-z0-9._-]"), "_").ifEmpty { "model" }

    /**
     * RunOptions requesting CPU BFCArena shrinkage after a heavy single-shot pass (e.g. 1024x1024 ComicDetector)
     * so transient workspace slabs return to the OS immediately without slowing consecutive runs.
     */
    internal fun shrinkCpuArenaRunOptions(): OrtSession.RunOptions = OrtSession.RunOptions().apply {
        runCatching { addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0") }
    }

    private fun createSessionWithOptions(
        modelPath: String,
        large: Boolean,
        threads: Int,
        optLevel: OrtSession.SessionOptions.OptLevel,
        loadOrtFormat: Boolean,
        saveOrtPath: String?
    ): OrtSession = OrtSession.SessionOptions().use { options ->
        options.setOptimizationLevel(optLevel)
        // Use pure CPU EP (MLAS ARMv8/v9 NEON) — NEVER addXnnpack() (leaks ~1.05 GB/run in ORT 1.22.0)
        // and NEVER addNnapi() (hangs >2 min compiling 7 partitions on Tensor G4 for ComicDetector).
        // CPU EP's per-session arena frees cleanly on session.close() (~20 MB PSS); keep arena off
        // only for huge legacy NLLB quantized models so they stay lean.
        options.setCPUArenaAllocator(!large)
        options.setMemoryPatternOptimization(!large)
        options.setIntraOpNumThreads(threads)
        options.setInterOpNumThreads(1)
        runCatching { options.addConfigEntry("session.set_denormal_as_zero", "1") }
        if (loadOrtFormat) {
            options.addConfigEntry("session.load_model_format", "ORT")
        }
        if (saveOrtPath != null) {
            options.addConfigEntry("session.save_model_format", "ORT")
            options.setOptimizedModelFilePath(saveOrtPath)
        }
        if (large) {
            options.addConfigEntry("session.disable_prepacking", "1")
        }
        env.createSession(modelPath, options)
    }

    private fun pruneModelOptFiles(optDir: File, safeStem: String, keepName: String?) {
        if (!optDir.isDirectory) return
        val now = System.currentTimeMillis()
        val prefix = "$safeStem-"
        optDir.listFiles()?.forEach { candidate ->
            if (candidate.name == keepName || !candidate.name.startsWith(prefix)) return@forEach
            if (!candidate.name.endsWith(".ort")) return@forEach
            val isTmp = candidate.name.endsWith(".tmp.ort")
            if (!isTmp || keepName == null || now - candidate.lastModified() > STALE_TMP_AGE_MS) {
                runCatching { candidate.delete() }
            }
        }
    }

    private fun commitOptCacheFile(optDir: File, safeStem: String, tmpFile: File, targetFile: File) {
        if (!tmpFile.isFile || tmpFile.length() <= 0L) {
            runCatching { tmpFile.delete() }
            return
        }
        synchronized(cacheWriteLock) {
            if (!targetFile.isFile || targetFile.length() <= 0L) {
                val moved = tmpFile.renameTo(targetFile) || runCatching {
                    Files.move(tmpFile.toPath(), targetFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    true
                }.getOrDefault(false)
                if (!moved) {
                    runCatching { tmpFile.delete() }
                }
            } else {
                runCatching { tmpFile.delete() }
            }
            pruneModelOptFiles(optDir, safeStem, keepName = targetFile.name)
        }
    }

    fun open(
        file: File,
        backgroundEco: Boolean = this.backgroundEco,
        cacheDir: File? = null
    ): OrtSession = withEcoPriority(backgroundEco) {
        val large = file.name.endsWith("_model_quantized.onnx")
        val perf = perfThreads()
        val thermal = runCatching { thermalStatusProvider() }.getOrDefault(0)
        val threads = resolveExecPolicy(perf, backgroundEco, thermal).threads
        val optLevel = if (large) {
            OrtSession.SessionOptions.OptLevel.BASIC_OPT
        } else {
            OrtSession.SessionOptions.OptLevel.ALL_OPT
        }

        if (cacheDir != null && file.isFile && file.length() > 0L) {
            val optDir = File(cacheDir, OPT_CACHE_DIR)
            val safeStem = safeModelStem(file)
            if (!supportsOrtDiskCache(file)) {
                synchronized(cacheWriteLock) {
                    pruneModelOptFiles(optDir, safeStem, keepName = null)
                }
            } else {
                val cacheFile = optCacheFile(file, cacheDir, large)
                if (cacheFile.name !in uncacheableOrtKeys) {
                    if (cacheFile.isFile && cacheFile.length() > 0L) {
                        val loaded = runCatching {
                            createSessionWithOptions(
                                modelPath = cacheFile.path,
                                large = large,
                                threads = threads,
                                optLevel = OrtSession.SessionOptions.OptLevel.NO_OPT,
                                loadOrtFormat = true,
                                saveOrtPath = null
                            )
                        }
                        if (loaded.isSuccess) return@withEcoPriority loaded.getOrThrow()
                        uncacheableOrtKeys.add(cacheFile.name)
                        runCatching {
                            Log.w(TAG, "Cached ORT load failed for ${cacheFile.name}; disabling cache for this model (${loaded.exceptionOrNull()?.message})")
                        }
                        runCatching { cacheFile.delete() }
                    }
                    if (cacheFile.name !in uncacheableOrtKeys) {
                        val dirReady = runCatching { (optDir.isDirectory || optDir.mkdirs()) && optDir.canWrite() }.getOrDefault(false)
                        if (dirReady) {
                            val tmpFile = File(optDir, "$safeStem-${System.nanoTime()}-${optTmpSeq.incrementAndGet()}.tmp.ort")
                            val built = runCatching {
                                createSessionWithOptions(
                                    modelPath = file.path,
                                    large = large,
                                    threads = threads,
                                    optLevel = optLevel,
                                    loadOrtFormat = false,
                                    saveOrtPath = tmpFile.path
                                )
                            }
                            if (built.isSuccess) {
                                commitOptCacheFile(optDir, safeStem, tmpFile, cacheFile)
                                return@withEcoPriority built.getOrThrow()
                            }
                            runCatching { tmpFile.delete() }
                            uncacheableOrtKeys.add(cacheFile.name)
                            runCatching {
                                Log.w(TAG, "ORT cache save failed for ${file.name}; falling back to direct open (${built.exceptionOrNull()?.message})")
                            }
                        }
                    }
                }
            }
        }

        createSessionWithOptions(
            modelPath = file.path,
            large = large,
            threads = threads,
            optLevel = optLevel,
            loadOrtFormat = false,
            saveOrtPath = null
        )
    }

    internal fun argmax(values: FloatArray): Int {
        var winner = 0
        var best = values[0]
        for (id in 1 until values.size) {
            val value = values[id]
            if (value > best) {
                best = value
                winner = id
            }
        }
        return winner
    }

    fun floats(size: Int): FloatBuffer =
        ByteBuffer.allocateDirect(size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    fun image(buffer: FloatBuffer, size: Int): OnnxTensor =
        OnnxTensor.createTensor(env, buffer, longArrayOf(1, 3, size.toLong(), size.toLong()))

    fun tokens(ids: LongArray): OnnxTensor =
        OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong()))

    fun hidden(data: FloatArray, length: Int): OnnxTensor =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), longArrayOf(1, length.toLong(), 1024))

    /**
     * A single reusable direct buffer for logits avoids a full Java heap copy
     * of every previous timestep on each decoder call, while bulk-reading only
     * the final timestep into a reusable FloatArray for fast argmax.
     */
    class Greedy(private val session: OrtSession, private val vocab: Int, private val limit: Int) {
        private val buffer = floats(vocab * limit)
        private val row = FloatArray(vocab)

        suspend fun decode(
            inputs: Map<String, OnnxTensor>, prefix: LongArray, eos: Long
        ): List<Int> {
            val sequence = prefix.copyOf(limit)
            val answer = mutableListOf<Int>()
            var lastToken = -1
            var repeatRun = 0
            for (length in prefix.size..limit) {
                currentCoroutineContext().ensureActive()
                val view = buffer.duplicate()
                view.clear()
                view.limit(length * vocab)
                val shape = longArrayOf(1, length.toLong(), vocab.toLong())
                OnnxTensor.createTensor(env, view, shape).use { result ->
                    tokens(sequence.copyOf(length)).use { ids ->
                        withEcoPriority {
                            session.run(inputs + ("input_ids" to ids), mapOf("logits" to result)).close()
                        }
                    }
                }
                val start = (length - 1) * vocab
                val slice = buffer.duplicate()
                slice.position(start)
                slice.get(row)
                val winner = argmax(row)
                if (winner.toLong() == eos) return answer
                if (winner == lastToken) {
                    if (++repeatRun >= 8) return answer
                } else {
                    lastToken = winner
                    repeatRun = 1
                }
                if (length >= limit) return answer
                sequence[length] = winner.toLong()
                answer.add(winner)
            }
            return answer
        }
    }
}

