package app.koma.reader.ml

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Process
import android.util.Log
import com.google.ai.edge.litertlm.Backend
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback
import com.google.ai.edge.litertlm.RepetitionPenaltyConfig
import com.google.ai.edge.litertlm.ResponseFormat
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import kotlinx.coroutines.CancellationException
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong

enum class PowerMode {
    FOREGROUND,
    BACKGROUND_ECO
}

class MemoryPressureException(
    message: String = "Недостаточно памяти для перевода"
) : java.io.IOException(message)

internal inline fun <R> withThreadPriorityForMode(mode: PowerMode, block: () -> R): R {
    if (mode != PowerMode.BACKGROUND_ECO) return block()
    val prev = runCatching { Process.getThreadPriority(Process.myTid()) }.getOrNull()
    if (prev != null) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
    }
    return try {
        block()
    } finally {
        if (prev != null) {
            runCatching { Process.setThreadPriority(prev) }
        }
    }
}

enum class EnginePhase {
    LOADING_MODEL,
    PREPARING_PREFIX,
    PREFILLING,
    GENERATING
}

typealias EngineProgressListener = (phase: EnginePhase, tokensGenerated: Int) -> Unit

enum class BackendKind {
    LLAMA_CPU,
    LLAMA_OPENCL,
    LLAMA_VULKAN,
    LITERT_NPU,
    LITERT_GPU,
    LITERT_CPU;

    /** True for llama.cpp GPU offload backends that support native per-token delay pacing. */
    val isLlamaGpu: Boolean
        get() = this == LLAMA_VULKAN || this == LLAMA_OPENCL
}

data class SamplingConfig(
    val temp: Float = 0.38f,
    val minP: Float = 0.05f,
    val topP: Float = 0.85f,
    val topK: Int = 20,
    val repeatPenalty: Float = 1.03f,
    val repeatLastN: Int = 64,
    val maxTokens: Int = 512,
    val presencePenalty: Float = 0.0f,
    val frequencyPenalty: Float = 0.0f,
    val seed: Int = 0
)

data class GenerationStats(
    val backend: BackendKind,
    val prefillMs: Long,
    val decodeMs: Long,
    val promptTokens: Int,
    val outputTokens: Int,
    val prefixReused: Boolean
)

data class GenerationResult(
    val text: String,
    val stats: GenerationStats
)

interface LlmEngine : AutoCloseable {
    val activeBackend: BackendKind
    val loadedModelPath: String?
    val isLoaded: Boolean

    fun load(
        modelPath: String,
        nCtx: Int = 2048,
        preferGpu: Boolean = true,
        onProgress: EngineProgressListener? = null
    )

    fun preparePrefix(
        prefixText: String,
        onProgress: EngineProgressListener? = null
    ): Boolean

    fun generate(
        dynamicPrompt: String,
        grammar: String? = null,
        jsonSchema: String? = null,
        sampling: SamplingConfig = SamplingConfig(),
        onProgress: EngineProgressListener? = null
    ): GenerationResult

    fun cancel()
    fun unload()

    /** Release optional transient caches (e.g. cloned prefix Conversation KV buffers) without unloading weights. */
    fun trimTransientMemory() {}

    /** Dynamically adjust execution threads / OS thread priority for foreground vs background eco mode. */
    fun setPowerMode(mode: PowerMode) {}

    /** Dynamically adjust per-token GPU pacing delay in ms (0 = full speed; no-op when unsupported). */
    fun setGpuTokenDelayMs(delayMs: Int) {}

    override fun close() = unload()
}

/**
 * Process-wide single-active-model guard: guarantees at most ONE native LLM (llama.cpp or LiteRT-LM)
 * can ever hold weights in RAM/GPU at the same time inside the app process, even across Reader/Worker races.
 */
internal object ActiveNativeEngineGuard {
    private val guardLock = Any()
    private val nextId = AtomicInteger(1)
    private var activeOwner: LlmEngine? = null

    fun nextInstanceId(): Int = nextId.getAndIncrement()

    fun claimExclusive(owner: LlmEngine, ownerTag: String) {
        val previous = synchronized(guardLock) {
            val prev = activeOwner
            if (prev === owner) {
                null
            } else {
                activeOwner = owner
                prev
            }
        }
        if (previous != null) {
            Log.w(
                "KomaLlm",
                "[ENGINE_PREEMPT] $ownerTag unloading previous active engine (${previous.javaClass.simpleName}, path=${previous.loadedModelPath}) before load to prevent double RAM allocation"
            )
            runCatching { previous.unload() }
        }
    }

    fun release(owner: LlmEngine) {
        synchronized(guardLock) {
            if (activeOwner === owner) activeOwner = null
        }
    }
}

object LlmEngineFactory {
    // 7.0 GB separates 6 GB phones (~5.5-6.0 GiB totalMem) from 8 GB phones (~7.2-8.0 GiB totalMem).
    private const val REPACK_MIN_RAM_BYTES = 7_000_000_000L
    private const val REPACK_FALLBACK_RAM_BYTES = 8_053_063_680L // 7.5 GiB when model size is unknown
    private const val REPACK_OVERHEAD_FACTOR = 2.2
    private const val REPACK_RAM_BUDGET_RATIO = 0.45
    private const val REPACK_AVAIL_BUDGET_RATIO = 0.70

    fun isLiteRtModel(modelPath: String): Boolean =
        modelPath.endsWith(".litertlm", ignoreCase = true)

    fun create(modelPath: String, context: Context? = null): LlmEngine =
        if (isLiteRtModel(modelPath)) LiteRtEngine(context) else LlamaEngine(context)

    fun shouldAllowRepack(context: Context? = null, modelBytes: Long = 0L): Boolean =
        shouldAllowRepackForRam(detectTotalRamBytes(context), detectAvailRamBytes(context), modelBytes)

    internal fun shouldAllowRepackForRam(totalMemBytes: Long, modelBytes: Long): Boolean =
        shouldAllowRepackForRam(totalMemBytes, availMemBytes = 0L, modelBytes = modelBytes)

    internal fun shouldAllowRepackForRam(totalMemBytes: Long, availMemBytes: Long, modelBytes: Long): Boolean {
        if (totalMemBytes <= 0L || totalMemBytes < REPACK_MIN_RAM_BYTES) return false
        if (modelBytes > 0L) {
            val repackFootprint = modelBytes.toDouble() * REPACK_OVERHEAD_FACTOR
            if (repackFootprint >= totalMemBytes.toDouble() * REPACK_RAM_BUDGET_RATIO) return false
            if (availMemBytes > 0L && repackFootprint >= availMemBytes.toDouble() * REPACK_AVAIL_BUDGET_RATIO) return false
            return true
        }
        return totalMemBytes >= REPACK_FALLBACK_RAM_BYTES
    }

    fun detectAvailRamBytes(context: Context? = null): Long {
        if (context != null) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (am != null) {
                    val info = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    if (info.availMem > 0L) return info.availMem
                }
            }
        }
        return runCatching {
            val line = File("/proc/meminfo").useLines { lines ->
                lines.firstOrNull { it.startsWith("MemAvailable:") }
            } ?: return@runCatching 0L
            val kb = line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: return@runCatching 0L
            kb * 1024L
        }.getOrDefault(0L)
    }

    internal fun nativeHeapMb(): Long =
        runCatching { Debug.getNativeHeapAllocatedSize() / (1024L * 1024L) }.getOrDefault(0L)

    fun detectTotalRamBytes(context: Context? = null): Long {
        if (context != null) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (am != null) {
                    val info = ActivityManager.MemoryInfo()
                    am.getMemoryInfo(info)
                    if (info.totalMem > 0L) return info.totalMem
                }
            }
        }
        return runCatching {
            val line = File("/proc/meminfo").useLines { lines ->
                lines.firstOrNull { it.startsWith("MemTotal:") }
            } ?: return@runCatching 0L
            val kb = line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: return@runCatching 0L
            kb * 1024L
        }.getOrDefault(0L)
    }

    fun hasSystemOpenCl(): Boolean =
        File("/vendor/lib64/libOpenCL.so").exists() ||
            File("/system/vendor/lib64/libOpenCL.so").exists() ||
            File("/system/lib64/libOpenCL.so").exists()

    fun detectPerfCoreCount(): Int {
        return try {
            val freqs = (0 until 16).mapNotNull { cpu ->
                val f = File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq")
                if (f.canRead()) f.readText().trim().toLongOrNull() else null
            }
            if (freqs.isEmpty()) return 4
            val maxFreq = freqs.max()
            val perfCores = freqs.count { it >= (maxFreq * 0.72).toLong() }
            perfCores.coerceIn(2, 6)
        } catch (_: Throwable) {
            4
        }
    }
}

internal fun interface LlamaProgressCallback {
    fun onProgress(phase: Int, tokens: Int)
}

internal object LlamaNative {
    init {
        System.loadLibrary("koma_llama")
    }

    external fun nativeOpen(path: ByteArray, nCtx: Int, preferGpu: Boolean, allowRepack: Boolean): Long
    external fun nativePreparePrefix(handle: Long, prefix: ByteArray): Boolean
    external fun nativeGenerate(
        handle: Long,
        thread: Thread,
        prompt: ByteArray,
        grammar: ByteArray?,
        temp: Float,
        minP: Float,
        topP: Float,
        topK: Int,
        repeatPenalty: Float,
        repeatLastN: Int,
        presencePenalty: Float,
        frequencyPenalty: Float,
        seed: Int,
        maxTokens: Int,
        statsOut: LongArray,
        progressCallback: LlamaProgressCallback?
    ): ByteArray

    external fun nativeCancel(handle: Long)
    external fun nativeSetThreads(handle: Long, nThreads: Int, nThreadsBatch: Int)
    external fun nativeSetTokenDelayMs(handle: Long, delayMs: Int)
    external fun nativeClose(handle: Long)
    external fun nativeActiveBackend(handle: Long): Int
    external fun nativeHasOpenCl(): Boolean
}

class LlamaEngine(
    context: Context? = null,
    private val repackOverride: Boolean? = null
) : LlmEngine {
    private val instanceId = ActiveNativeEngineGuard.nextInstanceId()
    private val appContext = context?.applicationContext
    private val lock = Any()
    private val cancelled = AtomicBoolean(false)
    @Volatile private var handle: Long = 0L
    @Volatile private var currentPath: String? = null
    @Volatile private var currentCtx: Int = 0
    @Volatile private var currentPreferGpu: Boolean = true
    @Volatile private var currentAllowRepack: Boolean = repackOverride ?: false
    @Volatile private var backendKind: BackendKind = BackendKind.LLAMA_CPU
    @Volatile private var powerMode: PowerMode = PowerMode.FOREGROUND
    @Volatile private var explicitGpuTokenDelayMs: Int? = null
    private var cachedPrefix: String? = null

    private fun computeThreadCounts(mode: PowerMode): Pair<Int, Int> {
        val optimal = LlmEngineFactory.detectPerfCoreCount()
        return if (mode == PowerMode.BACKGROUND_ECO) {
            val eco = maxOf(2, optimal / 2).coerceAtMost(3)
            eco to eco
        } else {
            optimal to optimal
        }
    }

    override fun setGpuTokenDelayMs(delayMs: Int) {
        val clamped = delayMs.coerceIn(0, MAX_GPU_TOKEN_DELAY_MS)
        explicitGpuTokenDelayMs = clamped
        val h = handle
        if (h != 0L) {
            val target = resolveLlamaGpuTokenDelayMs(backendKind, powerMode, clamped)
            runCatching { LlamaNative.nativeSetTokenDelayMs(h, target) }
        }
    }

    override fun setPowerMode(mode: PowerMode) {
        powerMode = mode
        val h = handle
        if (h != 0L) {
            val (t, tb) = computeThreadCounts(mode)
            runCatching { LlamaNative.nativeSetThreads(h, t, tb) }
            if (explicitGpuTokenDelayMs == null) {
                val target = resolveLlamaGpuTokenDelayMs(backendKind, mode, null)
                runCatching { LlamaNative.nativeSetTokenDelayMs(h, target) }
            }
        }
    }

    override val activeBackend: BackendKind
        get() = backendKind

    override val loadedModelPath: String?
        get() = currentPath

    override val isLoaded: Boolean
        get() = handle != 0L

    override fun load(
        modelPath: String,
        nCtx: Int,
        preferGpu: Boolean,
        onProgress: EngineProgressListener?
    ) {
        val modelBytes = File(modelPath).length()
        val allowRepack = repackOverride ?: LlmEngineFactory.shouldAllowRepack(appContext, modelBytes)
        load(modelPath, nCtx, preferGpu, allowRepack, onProgress)
    }

    fun load(
        modelPath: String,
        nCtx: Int,
        preferGpu: Boolean,
        allowRepack: Boolean,
        onProgress: EngineProgressListener? = null
    ) {
        // Fast-path reuse check before acquiring process-wide exclusive engine slot.
        synchronized(lock) {
            if (handle != 0L &&
                currentPath == modelPath &&
                currentCtx == nCtx &&
                currentPreferGpu == preferGpu &&
                currentAllowRepack == allowRepack
            ) {
                Log.i(TAG, "[ENGINE_REUSE #$instanceId] LlamaEngine reusing loaded ${File(modelPath).name} on $backendKind")
                return
            }
        }
        // Preempt any other live native engine OUTSIDE this engine's lock (prevents AB-BA lock inversion).
        ActiveNativeEngineGuard.claimExclusive(this, "LlamaEngine#$instanceId")
        synchronized(lock) {
            if (handle != 0L &&
                currentPath == modelPath &&
                currentCtx == nCtx &&
                currentPreferGpu == preferGpu &&
                currentAllowRepack == allowRepack
            ) {
                Log.i(TAG, "[ENGINE_REUSE #$instanceId] LlamaEngine reusing loaded ${File(modelPath).name} on $backendKind")
                return
            }
            onProgress?.invoke(EnginePhase.LOADING_MODEL, 0)
            unloadLocked(releaseGuard = false)
            val availBeforeMb = LlmEngineFactory.detectAvailRamBytes(appContext) / (1024L * 1024L)
            val h = try {
                withThreadPriorityForMode(powerMode) {
                    LlamaNative.nativeOpen(modelPath.encodeToByteArray(), nCtx, preferGpu, allowRepack)
                }
            } catch (t: Throwable) {
                ActiveNativeEngineGuard.release(this)
                throw t
            }
            if (Thread.currentThread().isInterrupted) {
                if (h != 0L) LlamaNative.nativeClose(h)
                ActiveNativeEngineGuard.release(this)
                throw CancellationException("Model load cancelled")
            }
            if (h == 0L) {
                ActiveNativeEngineGuard.release(this)
                error("Failed to open GGUF model: $modelPath")
            }
            val detectedBackend = when (LlamaNative.nativeActiveBackend(h)) {
                2 -> BackendKind.LLAMA_VULKAN
                1 -> BackendKind.LLAMA_OPENCL
                else -> BackendKind.LLAMA_CPU
            }
            backendKind = detectedBackend
            handle = h
            currentPath = modelPath
            currentCtx = nCtx
            currentPreferGpu = preferGpu
            currentAllowRepack = allowRepack
            cachedPrefix = null
            if (powerMode == PowerMode.BACKGROUND_ECO) {
                val (t, tb) = computeThreadCounts(powerMode)
                runCatching { LlamaNative.nativeSetThreads(h, t, tb) }
            }
            val initialDelayMs = resolveLlamaGpuTokenDelayMs(detectedBackend, powerMode, explicitGpuTokenDelayMs)
            if (initialDelayMs > 0 || explicitGpuTokenDelayMs != null) {
                runCatching { LlamaNative.nativeSetTokenDelayMs(h, initialDelayMs) }
            }
            val modelMb = File(modelPath).length() / (1024L * 1024L)
            val totalRamMb = LlmEngineFactory.detectTotalRamBytes(appContext) / (1024L * 1024L)
            val availAfterMb = LlmEngineFactory.detectAvailRamBytes(appContext) / (1024L * 1024L)
            Log.i(
                TAG,
                "[ENGINE_LOAD #$instanceId] LlamaEngine loaded ${File(modelPath).name} on $backendKind " +
                    "(nCtx=$nCtx, repack=$allowRepack, model=${modelMb}MB, ram=${totalRamMb}MB, " +
                    "avail=${availBeforeMb}->${availAfterMb}MB, nativeHeap=${LlmEngineFactory.nativeHeapMb()}MB)"
            )
        }
    }

    override fun preparePrefix(prefixText: String, onProgress: EngineProgressListener?): Boolean {
        synchronized(lock) {
            val h = handle
            check(h != 0L) { "LlamaEngine is not loaded" }
            if (prefixText.isEmpty()) {
                cachedPrefix = null
                return LlamaNative.nativePreparePrefix(h, ByteArray(0))
            }
            if (cachedPrefix == prefixText) return true
            cancelled.set(false)
            onProgress?.invoke(EnginePhase.PREPARING_PREFIX, 0)
            val ok = try {
                withThreadPriorityForMode(powerMode) {
                    LlamaNative.nativePreparePrefix(h, prefixText.encodeToByteArray())
                }
            } catch (e: IllegalStateException) {
                if (cancelled.get() || Thread.currentThread().isInterrupted || e.message == "Translation cancelled") {
                    throw CancellationException("Translation cancelled")
                }
                throw e
            }
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                throw CancellationException("Translation cancelled")
            }
            cachedPrefix = if (ok) prefixText else null
            return ok
        }
    }

    override fun generate(
        dynamicPrompt: String,
        grammar: String?,
        jsonSchema: String?,
        sampling: SamplingConfig,
        onProgress: EngineProgressListener?
    ): GenerationResult {
        cancelled.set(false)
        // Native session table uses shared_ptr<Session>, so concurrent cancel()/unload() can never UAF.
        val h = synchronized(lock) {
            handle.also { check(it != 0L) { "LlamaEngine is not loaded" } }
        }
        onProgress?.invoke(EnginePhase.PREFILLING, 0)
        val nativeProgress = onProgress?.let { listener ->
            LlamaProgressCallback { phase, tokens ->
                val enginePhase = if (phase == 0) EnginePhase.PREFILLING else EnginePhase.GENERATING
                runCatching { listener(enginePhase, tokens) }
            }
        }
        val statsOut = LongArray(7)
        val outBytes = try {
            withThreadPriorityForMode(powerMode) {
                LlamaNative.nativeGenerate(
                    handle = h,
                    thread = Thread.currentThread(),
                    prompt = dynamicPrompt.encodeToByteArray(),
                    grammar = grammar?.takeIf { it.isNotEmpty() }?.encodeToByteArray(),
                    temp = sampling.temp,
                    minP = sampling.minP,
                    topP = sampling.topP,
                    topK = sampling.topK,
                    repeatPenalty = sampling.repeatPenalty,
                    repeatLastN = sampling.repeatLastN,
                    presencePenalty = sampling.presencePenalty,
                    frequencyPenalty = sampling.frequencyPenalty,
                    seed = sampling.seed,
                    maxTokens = sampling.maxTokens,
                    statsOut = statsOut,
                    progressCallback = nativeProgress
                )
            }
        } catch (e: IllegalStateException) {
            if (cancelled.get() || Thread.currentThread().isInterrupted || e.message == "Translation cancelled") {
                throw CancellationException("Translation cancelled")
            }
            throw e
        }
        if (cancelled.get() || Thread.currentThread().isInterrupted) {
            throw CancellationException("Translation cancelled")
        }
        val stats = GenerationStats(
            backend = backendKind,
            prefillMs = statsOut[0],
            decodeMs = statsOut[1],
            promptTokens = statsOut[2].toInt(),
            outputTokens = statsOut[3].toInt(),
            prefixReused = statsOut[4] != 0L
        )
        val sampleMs = statsOut[5]
        val grmrRejects = statsOut[6]
        Log.i(
            TAG,
            "LlamaEngine [${stats.backend}] prefill=${stats.prefillMs}ms (${stats.promptTokens} tok, prefixReused=${stats.prefixReused}) " +
                "decode=${stats.decodeMs}ms (${stats.outputTokens} tok) sample=${sampleMs}ms grmrRejects=$grmrRejects"
        )
        return GenerationResult(outBytes.decodeToString(), stats)
    }

    override fun cancel() {
        // Safe without blocking on generate(): C++ session registry resolves handle via mutex + shared_ptr.
        cancelled.set(true)
        val h = handle
        if (h != 0L) LlamaNative.nativeCancel(h)
    }

    override fun unload() {
        cancelled.set(true)
        synchronized(lock) { unloadLocked() }
    }

    private fun unloadLocked(releaseGuard: Boolean = true) {
        cancelled.set(true)
        val h = handle
        val prevName = currentPath?.let { File(it).name }
        if (h != 0L) {
            handle = 0L
            currentPath = null
            currentCtx = 0
            cachedPrefix = null
            LlamaNative.nativeClose(h)
            val availMb = LlmEngineFactory.detectAvailRamBytes(appContext) / (1024L * 1024L)
            Log.i(TAG, "[ENGINE_UNLOAD #$instanceId] LlamaEngine unloaded $prevName (avail=${availMb}MB, nativeHeap=${LlmEngineFactory.nativeHeapMb()}MB)")
        }
        if (releaseGuard) ActiveNativeEngineGuard.release(this)
    }

    companion object {
        private const val TAG = "KomaLlm"
        internal const val DEFAULT_BACKGROUND_ECO_GPU_TOKEN_DELAY_MS = 8
        internal const val MAX_GPU_TOKEN_DELAY_MS = 200

        /** Pure resolution of effective native GPU token delay (always 0 on non-GPU backends). */
        internal fun resolveLlamaGpuTokenDelayMs(
            backend: BackendKind,
            powerMode: PowerMode,
            explicitDelayMs: Int?
        ): Int {
            if (!backend.isLlamaGpu) return 0
            return when {
                explicitDelayMs != null -> explicitDelayMs.coerceIn(0, MAX_GPU_TOKEN_DELAY_MS)
                powerMode == PowerMode.BACKGROUND_ECO -> DEFAULT_BACKGROUND_ECO_GPU_TOKEN_DELAY_MS
                else -> 0
            }
        }
    }
}

@OptIn(ExperimentalApi::class)
class LiteRtEngine(context: Context? = null) : LlmEngine {
    private class DeferredCloseHandle {
        val finishLatch = CountDownLatch(1)
        val pendingEngine = AtomicReference<Engine?>(null)
    }

    private val instanceId = ActiveNativeEngineGuard.nextInstanceId()
    private val appContext = context?.applicationContext
    // Lock hierarchy: always acquire runLock before lock; cancel() acquires neither so cancellation is instant.
    private val runLock = Any()
    private val lock = Any()
    private val cancelled = AtomicBoolean(false)

    @Volatile private var engine: Engine? = null
    @Volatile private var currentPath: String? = null
    @Volatile private var currentCtx: Int = 0
    @Volatile private var currentPreferGpu: Boolean = true
    @Volatile private var backendKind: BackendKind = BackendKind.LITERT_CPU
    @Volatile private var prefixCloningSupported: Boolean = true
    @Volatile private var powerMode: PowerMode = PowerMode.FOREGROUND
    @Volatile private var danglingClose: DeferredCloseHandle? = null

    private var cachedPrefixText: String? = null
    private var prefixConversation: Conversation? = null
    private var prefixSampling: SamplingConfig = SamplingConfig()
    @Volatile private var activeConversation: Conversation? = null

    override fun setPowerMode(mode: PowerMode) {
        powerMode = mode
    }

    override val activeBackend: BackendKind
        get() = backendKind

    override val loadedModelPath: String?
        get() = currentPath

    override val isLoaded: Boolean
        get() = engine != null

    override fun load(
        modelPath: String,
        nCtx: Int,
        preferGpu: Boolean,
        onProgress: EngineProgressListener?
    ) {
        // Fast-path reuse check before acquiring process-wide exclusive engine slot.
        synchronized(runLock) {
            synchronized(lock) {
                if (engine != null && currentPath == modelPath && currentCtx == nCtx && currentPreferGpu == preferGpu) {
                    Log.i(TAG, "[ENGINE_REUSE #$instanceId] LiteRtEngine reusing loaded ${File(modelPath).name} on $backendKind")
                    return
                }
            }
        }
        // Preempt any other live native engine OUTSIDE runLock/lock (prevents AB-BA lock inversion).
        ActiveNativeEngineGuard.claimExclusive(this, "LiteRtEngine#$instanceId")
        synchronized(runLock) {
            synchronized(lock) {
                if (engine != null && currentPath == modelPath && currentCtx == nCtx && currentPreferGpu == preferGpu) {
                    Log.i(TAG, "[ENGINE_REUSE #$instanceId] LiteRtEngine reusing loaded ${File(modelPath).name} on $backendKind")
                    return
                }
                onProgress?.invoke(EnginePhase.LOADING_MODEL, 0)
                unloadLocked(releaseGuard = false)
                val cacheDir = appContext?.cacheDir?.let { File(it, "litert_cache").apply { mkdirs() }.absolutePath }
                val nativeLibDir = appContext?.applicationInfo?.nativeLibraryDir
                val candidates = buildBackendCandidates(preferGpu, nativeLibDir)
                val modelBytes = File(modelPath).length()
                val availBeforeMb = LlmEngineFactory.detectAvailRamBytes(appContext) / (1024L * 1024L)
                var lastError: Throwable? = null
                for ((kind, backend) in candidates) {
                    var candidateEngine: Engine? = null
                    try {
                        val config = EngineConfig(
                            modelPath = modelPath,
                            backend = backend,
                            // Explicitly disable multimodal encoders (e.g. Gemma 4 E2B/E4B vision/audio) for text-only translation.
                            visionBackend = null,
                            audioBackend = null,
                            maxNumTokens = nCtx,
                            cacheDir = cacheDir
                        )
                        candidateEngine = Engine(config)
                        withThreadPriorityForMode(powerMode) {
                            candidateEngine.initialize()
                        }
                        if (Thread.currentThread().isInterrupted) {
                            runCatching { candidateEngine.close() }
                            ActiveNativeEngineGuard.release(this)
                            throw CancellationException("Model load cancelled")
                        }
                        engine = candidateEngine
                        currentPath = modelPath
                        currentCtx = nCtx
                        currentPreferGpu = preferGpu
                        backendKind = kind
                        val availAfterBytes = LlmEngineFactory.detectAvailRamBytes(appContext)
                        val availAfterMb = availAfterBytes / (1024L * 1024L)
                        // Disable resident prefixConversation cloning for:
                        // 1) Hy-MT2/3 (template mismatch on preface-only render)
                        // 2) Large >= 3 GiB models (e.g. Gemma 4 E4B: GPU prefill is ~1,293 tok/s = ~0.3s, whereas
                        //    keeping a cloned 2nd Conversation doubles GPU KV-cache by +1.6-2.0 GB!)
                        // 3) Low free RAM (< 5.5 GB available after load) to avoid doubling KV-cache buffers.
                        prefixCloningSupported = !isHyMtModelPath(modelPath) &&
                            modelBytes < PREFIX_CLONE_MAX_MODEL_BYTES &&
                            (availAfterBytes <= 0L || availAfterBytes >= PREFIX_CLONE_MIN_AVAIL_RAM_BYTES)
                        Log.i(
                            TAG,
                            "[ENGINE_LOAD #$instanceId] LiteRtEngine loaded ${File(modelPath).name} on $kind " +
                                "(nCtx=$nCtx, prefixClone=$prefixCloningSupported, model=${modelBytes / (1024L * 1024L)}MB, " +
                                "avail=${availBeforeMb}->${availAfterMb}MB, nativeHeap=${LlmEngineFactory.nativeHeapMb()}MB)"
                        )
                        return
                    } catch (ce: CancellationException) {
                        runCatching { candidateEngine?.close() }
                        ActiveNativeEngineGuard.release(this)
                        throw ce
                    } catch (t: Throwable) {
                        lastError = t
                        Log.w(TAG, "LiteRtEngine backend $kind failed for $modelPath: ${t.message}")
                        runCatching { candidateEngine?.close() }
                    }
                }
                ActiveNativeEngineGuard.release(this)
                val reason = lastError?.message?.takeIf { it.isNotBlank() } ?: "нет совместимого бэкенда"
                throw IllegalStateException("Не удалось запустить LiteRT-LM (${File(modelPath).name}): $reason", lastError)
            }
        }
    }

    override fun preparePrefix(prefixText: String, onProgress: EngineProgressListener?): Boolean {
        synchronized(runLock) {
            synchronized(lock) {
                val eng = engine ?: error("LiteRtEngine is not loaded")
                val trimmed = prefixText.trim()
                if (trimmed.isEmpty()) {
                    closePrefixLocked()
                    cachedPrefixText = null
                    return false
                }
                if (!prefixCloningSupported) {
                    closePrefixLocked()
                    cachedPrefixText = trimmed
                    return false
                }
                if (cachedPrefixText == trimmed && prefixConversation?.isAlive == true) {
                    return true
                }
                onProgress?.invoke(EnginePhase.PREPARING_PREFIX, 0)
                closePrefixLocked()
                cachedPrefixText = trimmed
                return try {
                    val conv = withThreadPriorityForMode(powerMode) {
                        eng.createConversation(
                            makeConversationConfig(
                                systemPrefix = trimmed,
                                prefillOnInit = true,
                                enableResponseFormat = true,
                                sampling = prefixSampling
                            )
                        )
                    }
                    prefixConversation = conv
                    true
                } catch (t: Throwable) {
                    Log.w(TAG, "LiteRtEngine prefix prefill fallback: ${t.message}")
                    prefixConversation = null
                    false
                }
            }
        }
    }

    override fun generate(
        dynamicPrompt: String,
        grammar: String?,
        jsonSchema: String?,
        sampling: SamplingConfig,
        onProgress: EngineProgressListener?
    ): GenerationResult = synchronized(runLock) {
        cancelled.set(false)
        val (initialConv, initialPrefixReused) = synchronized(lock) {
            val eng = engine ?: error("LiteRtEngine is not loaded")
            val cached = cachedPrefixText
            val availNow = LlmEngineFactory.detectAvailRamBytes(appContext)
            val ramAllowsClone = availNow <= 0L || availNow >= PREFIX_CLONE_KEEP_AVAIL_RAM_BYTES
            if (!ramAllowsClone && prefixConversation != null) {
                Log.i(TAG, "[ENGINE_TRIM #$instanceId] Dropping resident prefixConversation (avail=${availNow / (1024L * 1024L)}MB)")
                closePrefixLocked()
            }
            // Skip prefix cloning on explicit-seed retries or low free RAM so we never double GPU KV buffers under pressure.
            if (prefixCloningSupported && ramAllowsClone && sampling.seed == 0 && !cached.isNullOrBlank()) {
                val existing = prefixConversation
                val base = if (existing != null && existing.isAlive && sameSamplerShape(prefixSampling, sampling)) {
                    existing
                } else {
                    // Sampler shape changed (e.g. model-specific temp/topP) — rebuild cached prefix once so subsequent pages clone cleanly.
                    closePrefixLocked()
                    prefixSampling = sampling
                    runCatching {
                        eng.createConversation(
                            makeConversationConfig(
                                systemPrefix = cached,
                                prefillOnInit = true,
                                enableResponseFormat = true,
                                sampling = sampling
                            )
                        ).also { prefixConversation = it }
                    }.onFailure { t ->
                        Log.w(TAG, "LiteRtEngine prefix rebuild for sampler shape failed: ${t.message}")
                    }.getOrNull()
                }
                if (base != null && base.isAlive) {
                    try {
                        base.clone() to true
                    } catch (t: Throwable) {
                        Log.w(TAG, "LiteRtEngine Conversation.clone() failed, creating fresh conversation: ${t.message}")
                        createFreshConversation(eng, jsonSchema != null, sampling) to false
                    }
                } else {
                    createFreshConversation(eng, jsonSchema != null, sampling) to false
                }
            } else {
                createFreshConversation(eng, jsonSchema != null, sampling) to false
            }
        }

        try {
            runConversation(initialConv, initialPrefixReused, dynamicPrompt, jsonSchema, sampling, onProgress)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (cancelled.get()) throw CancellationException("Translation cancelled")
            val msg = t.message.orEmpty()
            val isTemplatePrefixMismatch = initialPrefixReused &&
                (msg.contains("does not start with the previous rendered template", ignoreCase = true) ||
                    msg.contains("rendered template", ignoreCase = true) ||
                    msg.contains("INTERNAL", ignoreCase = true))
            if (isTemplatePrefixMismatch) {
                Log.w(TAG, "LiteRtEngine template prefix mismatch on cloned conversation; disabling prefix clone and retrying fresh: $msg")
                val freshConv = synchronized(lock) {
                    prefixCloningSupported = false
                    closePrefixLocked()
                    val eng = engine ?: error("LiteRtEngine is not loaded")
                    createFreshConversation(eng, jsonSchema != null, sampling)
                }
                try {
                    runConversation(freshConv, prefixReused = false, dynamicPrompt, jsonSchema, sampling, onProgress)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (retryErr: Throwable) {
                    if (cancelled.get()) throw CancellationException("Translation cancelled")
                    if (jsonSchema != null && isResponseFormatError(retryErr)) {
                        retryWithoutResponseFormat(dynamicPrompt, sampling, onProgress, retryErr)
                    } else {
                        throw retryErr
                    }
                }
            } else if (jsonSchema != null && isResponseFormatError(t)) {
                retryWithoutResponseFormat(dynamicPrompt, sampling, onProgress, t)
            } else {
                throw t
            }
        }
    }

    private fun isResponseFormatError(t: Throwable): Boolean {
        val msg = t.message.orEmpty()
        return msg.contains("response_format", ignoreCase = true) ||
            msg.contains("schema", ignoreCase = true) ||
            msg.contains("constraint", ignoreCase = true) ||
            msg.contains("grammar", ignoreCase = true) ||
            msg.contains("UNIMPLEMENTED", ignoreCase = true) ||
            msg.contains("INVALID_ARGUMENT", ignoreCase = true)
    }

    private fun retryWithoutResponseFormat(
        dynamicPrompt: String,
        sampling: SamplingConfig,
        onProgress: EngineProgressListener?,
        cause: Throwable
    ): GenerationResult {
        Log.w(TAG, "LiteRtEngine responseFormat failed (${cause.message}); retrying unconstrained JSON on fresh conversation")
        val freshConv = synchronized(lock) {
            val eng = engine ?: error("LiteRtEngine is not loaded")
            createFreshConversation(eng, enableResponseFormat = false, sampling = sampling)
        }
        return runConversation(freshConv, prefixReused = false, dynamicPrompt, jsonSchema = null, sampling, onProgress)
    }

    private fun runConversation(
        conv: Conversation,
        prefixReused: Boolean,
        dynamicPrompt: String,
        jsonSchema: String?,
        sampling: SamplingConfig,
        onProgress: EngineProgressListener?
    ): GenerationResult {
        val startNs = System.nanoTime()
        activeConversation = conv
        val done = CountDownLatch(1)
        val deferredClose = AtomicBoolean(false)
        val convClosed = AtomicBoolean(false)
        val closeHandle = DeferredCloseHandle()
        fun closeConvOnce() {
            if (convClosed.compareAndSet(false, true)) {
                runCatching { conv.close() }
            }
        }
        var asyncStarted = false
        var nativeFinished = false
        try {
            if (cancelled.get() || Thread.currentThread().isInterrupted) {
                throw CancellationException("Translation cancelled")
            }
            onProgress?.invoke(EnginePhase.PREFILLING, 0)
            val responseFormat = jsonSchema?.takeIf { it.isNotBlank() }?.let { ResponseFormat.json(it) }
            val effRepeat = sampling.repeatPenalty.coerceAtLeast(1.0f)
            val effPresence = sampling.presencePenalty.takeIf { it > 0f }
            val effFrequency = sampling.frequencyPenalty.takeIf { it > 0f }
            val effWindow = sampling.repeatLastN.coerceAtLeast(0)
            val repetition = RepetitionPenaltyConfig(
                repetitionPenalty = effRepeat,
                presencePenalty = effPresence,
                frequencyPenalty = effFrequency,
                windowSize = effWindow
            )
            val textBuffer = StringBuilder(256)
            val streamedChunks = AtomicInteger(0)
            val errorRef = AtomicReference<Throwable?>(null)
            val callback = object : MessageCallback {
                override fun onMessage(message: Message) {
                    if (deferredClose.get()) return
                    val piece = message.contents.contents
                        .filterIsInstance<Content.Text>()
                        .joinToString("") { it.text }
                    if (piece.isNotEmpty()) {
                        synchronized(textBuffer) { textBuffer.append(piece) }
                    }
                    val count = streamedChunks.incrementAndGet()
                    if (count == 1 || count % 3 == 0) {
                        runCatching { onProgress?.invoke(EnginePhase.GENERATING, count) }
                    }
                }

                override fun onDone() {
                    done.countDown()
                    if (deferredClose.get()) closeConvOnce()
                    closeHandle.finishLatch.countDown()
                    closeHandle.pendingEngine.getAndSet(null)?.let { runCatching { it.close() } }
                }

                override fun onError(throwable: Throwable) {
                    errorRef.compareAndSet(null, throwable)
                    done.countDown()
                    if (deferredClose.get()) closeConvOnce()
                    closeHandle.finishLatch.countDown()
                    closeHandle.pendingEngine.getAndSet(null)?.let { runCatching { it.close() } }
                }
            }
            val completedInTime = withThreadPriorityForMode(powerMode) {
                conv.sendMessageAsync(
                    text = dynamicPrompt,
                    callback = callback,
                    repetitionPenaltyConfig = repetition,
                    maxOutputToken = sampling.maxTokens,
                    thinkingConfig = ThinkingConfig(enableThinking = false),
                    responseFormat = responseFormat
                )
                asyncStarted = true
                // Close the pre-start race window if cancel() fired just before sendMessageAsync began.
                if (cancelled.get()) {
                    runCatching { conv.cancelProcess() }
                }
                try {
                    done.await(GENERATION_TIMEOUT_SEC, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    cancelled.set(true)
                    runCatching { conv.cancelProcess() }
                    // Wait briefly for native async callback to unwind before freeing Conversation handle.
                    nativeFinished = runCatching { done.await(CANCEL_UNWIND_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrDefault(false)
                    Thread.currentThread().interrupt()
                    throw CancellationException("Translation cancelled")
                }
            }
            if (!completedInTime) {
                cancelled.set(true)
                runCatching { conv.cancelProcess() }
                nativeFinished = runCatching { done.await(CANCEL_UNWIND_TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrDefault(false)
                throw IllegalStateException("LiteRT-LM ($backendKind) превысил лимит времени (${GENERATION_TIMEOUT_SEC}с)")
            }
            nativeFinished = true
            if (cancelled.get()) throw CancellationException("Translation cancelled")
            errorRef.get()?.let { throw it }
            val text = synchronized(textBuffer) { textBuffer.toString() }
            if (text.isBlank()) {
                throw IllegalStateException("LiteRT-LM ($backendKind) вернул пустой ответ")
            }
            val totalMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
            val bench = runCatching { conv.getBenchmarkInfo() }.getOrNull()
            val promptTokens = bench?.lastPrefillTokenCount ?: 0
            val outputTokens = bench?.lastDecodeTokenCount?.takeIf { it > 0 } ?: streamedChunks.get()
            val prefillMs = bench?.let {
                if (it.lastPrefillTokensPerSecond > 0.0 && promptTokens > 0) {
                    ((promptTokens / it.lastPrefillTokensPerSecond) * 1000.0).roundToLong()
                } else {
                    (it.timeToFirstTokenInSecond * 1000.0).roundToLong().coerceIn(0L, totalMs)
                }
            } ?: 0L
            val decodeMs = bench?.let {
                if (it.lastDecodeTokensPerSecond > 0.0 && outputTokens > 0) {
                    ((outputTokens / it.lastDecodeTokensPerSecond) * 1000.0).roundToLong()
                } else {
                    (totalMs - prefillMs).coerceAtLeast(0L)
                }
            } ?: totalMs
            val stats = GenerationStats(
                backend = backendKind,
                prefillMs = prefillMs,
                decodeMs = decodeMs,
                promptTokens = promptTokens,
                outputTokens = outputTokens,
                prefixReused = prefixReused
            )
            Log.i(
                TAG,
                "LiteRtEngine [$backendKind] prefill=${stats.prefillMs}ms (${stats.promptTokens} tok, prefixReused=$prefixReused) " +
                    "decode=${stats.decodeMs}ms (${stats.outputTokens} tok, chunks=${streamedChunks.get()})"
            )
            return GenerationResult(text, stats)
        } finally {
            if (activeConversation === conv) activeConversation = null
            if (!asyncStarted || nativeFinished || done.count == 0L) {
                closeConvOnce()
            } else {
                // Transfer Conversation close ownership to native callback so we never UAF while native runs.
                // Re-check done.count AFTER publishing deferredClose (Dekker handoff prevents leaks).
                danglingClose = closeHandle
                deferredClose.set(true)
                if (done.count == 0L) {
                    closeConvOnce()
                    if (danglingClose === closeHandle) danglingClose = null
                } else {
                    Log.w(TAG, "LiteRtEngine [$backendKind] cancel unwind exceeded ${CANCEL_UNWIND_TIMEOUT_SEC}s; deferring conv.close() to native callback")
                }
            }
        }
    }

    override fun cancel() {
        cancelled.set(true)
        runCatching { activeConversation?.cancelProcess() }
    }

    override fun trimTransientMemory() {
        synchronized(runLock) {
            synchronized(lock) {
                if (prefixConversation != null) {
                    closePrefixLocked()
                    val availMb = LlmEngineFactory.detectAvailRamBytes(appContext) / (1024L * 1024L)
                    Log.i(TAG, "[ENGINE_TRIM #$instanceId] LiteRtEngine dropped resident prefixConversation (avail=${availMb}MB)")
                }
            }
        }
    }

    override fun unload() {
        // Cancel first without acquiring runLock so any in-flight sendMessageAsync unwinds immediately,
        // then wait for runLock so conv.close() completes before engine.close() (prevents native UAF).
        cancelled.set(true)
        runCatching { activeConversation?.cancelProcess() }
        synchronized(runLock) {
            synchronized(lock) { unloadLocked() }
        }
    }

    private fun unloadLocked(releaseGuard: Boolean = true) {
        cancelled.set(true)
        activeConversation = null
        closePrefixLocked()
        val prevName = currentPath?.let { File(it).name }
        val eng = engine
        val dangling = danglingClose
        danglingClose = null
        engine = null
        currentPath = null
        currentCtx = 0
        cachedPrefixText = null
        prefixCloningSupported = true
        if (eng != null) {
            if (dangling != null && dangling.finishLatch.count > 0L) {
                runCatching { dangling.finishLatch.await(2, TimeUnit.SECONDS) }
            }
            if (dangling != null && dangling.finishLatch.count > 0L) {
                dangling.pendingEngine.set(eng)
                if (dangling.finishLatch.count == 0L) {
                    dangling.pendingEngine.getAndSet(null)?.let { runCatching { it.close() } }
                } else {
                    Log.w(TAG, "[ENGINE_UNLOAD #$instanceId] Deferring LiteRT engine.close() for $prevName until native callback unwinds")
                }
            } else {
                runCatching { eng.close() }
            }
            val availMb = LlmEngineFactory.detectAvailRamBytes(appContext) / (1024L * 1024L)
            Log.i(TAG, "[ENGINE_UNLOAD #$instanceId] LiteRtEngine unloaded $prevName (avail=${availMb}MB, nativeHeap=${LlmEngineFactory.nativeHeapMb()}MB)")
        }
        if (releaseGuard) ActiveNativeEngineGuard.release(this)
    }

    private fun closePrefixLocked() {
        runCatching { prefixConversation?.close() }
        prefixConversation = null
    }

    private fun createFreshConversation(
        eng: Engine,
        enableResponseFormat: Boolean,
        sampling: SamplingConfig
    ): Conversation = eng.createConversation(
        makeConversationConfig(
            systemPrefix = cachedPrefixText,
            prefillOnInit = false,
            enableResponseFormat = enableResponseFormat,
            sampling = sampling
        )
    )

    private fun makeConversationConfig(
        systemPrefix: String?,
        prefillOnInit: Boolean,
        enableResponseFormat: Boolean,
        sampling: SamplingConfig
    ): ConversationConfig {
        val sys = systemPrefix?.takeIf { it.isNotBlank() }?.let { Contents.of(it) }
        return ConversationConfig(
            systemInstruction = sys,
            samplerConfig = SamplerConfig(
                topK = sampling.topK.coerceAtLeast(1),
                topP = sampling.topP.toDouble().coerceIn(0.01, 1.0),
                temperature = sampling.temp.toDouble().coerceAtLeast(0.0),
                seed = sampling.seed
            ),
            prefillPrefaceOnInit = prefillOnInit && sys != null,
            maxOutputToken = sampling.maxTokens,
            thinkingConfig = ThinkingConfig(enableThinking = false),
            enableResponseFormat = enableResponseFormat,
            // Avoid LiteRT-LM MTP speculative decoding assertion edge-cases with JSON schema constraints.
            enableSpeculativeDecoding = false
        )
    }

    private fun sameSamplerShape(a: SamplingConfig, b: SamplingConfig): Boolean =
        a.topK == b.topK && a.topP == b.topP && a.temp == b.temp && a.seed == b.seed

    private fun isHyMtModelPath(modelPath: String): Boolean {
        val name = File(modelPath).name
        return name.contains("hy-mt", ignoreCase = true) || name.contains("hymt", ignoreCase = true)
    }

    private fun buildBackendCandidates(
        preferGpu: Boolean,
        nativeLibDir: String?
    ): List<Pair<BackendKind, Backend>> {
        val list = mutableListOf<Pair<BackendKind, Backend>>()
        if (preferGpu) {
            if (!isTensorG4WithoutPublicNpu() && !nativeLibDir.isNullOrBlank()) {
                list += BackendKind.LITERT_NPU to Backend.NPU(nativeLibDir)
            }
            if (LlmEngineFactory.hasSystemOpenCl()) {
                list += BackendKind.LITERT_GPU to Backend.GPU()
            } else {
                Log.i(TAG, "Skipping LiteRT GPU probe: system libOpenCL.so not found")
            }
        }
        list += BackendKind.LITERT_CPU to Backend.CPU(threadCount = LlmEngineFactory.detectPerfCoreCount())
        return list
    }

    private fun isTensorG4WithoutPublicNpu(): Boolean {
        val soc = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.orEmpty() else ""
        val hw = Build.HARDWARE.orEmpty()
        return soc.contains("Tensor G4", ignoreCase = true) ||
            soc.contains("Tensor G3", ignoreCase = true) ||
            hw.equals("zumapro", ignoreCase = true) ||
            hw.equals("zuma", ignoreCase = true)
    }

    companion object {
        private const val TAG = "KomaLlm"
        private const val GENERATION_TIMEOUT_SEC = 120L
        private const val CANCEL_UNWIND_TIMEOUT_SEC = 3L
        // Models >= 3.0 GiB (e.g. Gemma 4 E4B 3.41 GiB) prefill in ~0.3s on GPU, whereas resident prefix cloning
        // keeps 2 live GPU Conversations simultaneously (+1.6-2.0 GB extra Graphics RAM).
        private const val PREFIX_CLONE_MAX_MODEL_BYTES = 3_000_000_000L
        private const val PREFIX_CLONE_MIN_AVAIL_RAM_BYTES = 5_500_000_000L
        private const val PREFIX_CLONE_KEEP_AVAIL_RAM_BYTES = 3_500_000_000L
    }
}
