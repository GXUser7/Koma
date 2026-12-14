package app.koma.reader.ml

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.yield
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared by reader and all workers, even if their dependency scopes differ.
 * Enforces the staged memory invariant: on devices < 10 GB RAM, any warm LLM is
 * explicitly unloaded before ONNX OCR opens, and all ONNX sessions close before
 * LLM translation begins. Also re-checks cached Room state INSIDE the mutex to
 * eliminate reader/worker duplicate work races, and lets foreground Reader work
 * preempt queued background chapter workers between pages/chunks.
 */
internal object Stages {
    private val gate = Mutex()
    private val foregroundWaiters = AtomicInteger(0)
    @Volatile private var readerNeedsForeground = false

    /** Immediately signal whether Reader currently needs an uncached/promoted visible page. */
    fun setForegroundDemand(active: Boolean) {
        readerNeedsForeground = active
    }

    val hasForegroundDemand: Boolean
        get() = readerNeedsForeground || foregroundWaiters.get() > 0

    /** Run a foreground Reader operation with priority over background chapter workers. */
    suspend fun <R> withForegroundPriority(block: suspend () -> R): R {
        foregroundWaiters.incrementAndGet()
        return try {
            block()
        } finally {
            foregroundWaiters.decrementAndGet()
        }
    }

    /**
     * Called by background chapter workers between pages/chunks (OUTSIDE the gate):
     * pauses while a foreground Reader request is waiting so Reader never starves.
     */
    suspend fun yieldToForegroundIfWaiting() {
        while (hasForegroundDemand) {
            currentCoroutineContext().ensureActive()
            delay(100L)
        }
        yield()
    }

    suspend fun <T : AutoCloseable> process(
        cached: TranslatedPage?,
        language: String,
        profile: String,
        open: suspend () -> T,
        recognize: suspend (T) -> TranslatedPage,
        translate: suspend (TranslatedPage) -> List<SpeechBubble>,
        save: suspend (TranslatedPage) -> Unit,
        loadCached: (suspend () -> TranslatedPage?)? = null,
        beforeOcr: (suspend () -> Unit)? = null
    ): TranslatedPage = gate.withLock {
        val current = loadCached?.invoke() ?: cached
        val matching = current?.takeIf { it.language == language }
        if (matching?.profile == profile) return@withLock matching
        val page = if (matching != null) {
            matching.copy(profile = "", bubbles = matching.bubbles.map { it.copy(ru = "") })
        } else {
            beforeOcr?.invoke()
            open().use { session ->
                recognize(session).also { save(it) }
            }
        }
        val lines = if (page.bubbles.isEmpty() || language == "ru") page.bubbles else translate(page)
        page.copy(profile = profile, bubbles = lines).also { save(it) }
    }

    /**
     * Burst-OCR staging: unloads any warm LLM if required by RAM budget, runs OCR for all
     * missing items inside ONE ONNX session pair (Detector -> close -> OCR -> close), persists
     * every OCR result immediately, and releases all ONNX sessions before translation starts.
     */
    suspend fun <I, T : AutoCloseable> burstOcr(
        items: List<I>,
        language: String,
        loadCached: suspend (I) -> TranslatedPage?,
        beforeOcr: suspend () -> Unit,
        open: suspend () -> T,
        recognizeAll: suspend (T, List<I>, suspend (I, TranslatedPage) -> Unit) -> Unit,
        save: suspend (I, TranslatedPage) -> Unit
    ): Map<I, TranslatedPage> = gate.withLock {
        val resolved = LinkedHashMap<I, TranslatedPage>(items.size)
        val missing = mutableListOf<I>()
        for (item in items) {
            val existing = loadCached(item)?.takeIf { it.language == language }
            if (existing != null) resolved[item] = existing else missing.add(item)
        }
        if (missing.isNotEmpty()) {
            beforeOcr()
            open().use { session ->
                recognizeAll(session, missing) { item, page ->
                    save(item, page)
                    resolved[item] = page
                }
            }
        }
        resolved
    }

    /**
     * Exclusive translation step under the shared gate, re-checking cache inside the lock.
     * Callers may keep the LLM session warm across successive calls until lifecycle unload.
     */
    suspend fun translateCached(
        language: String,
        profile: String,
        loadCached: suspend () -> TranslatedPage?,
        translate: suspend (TranslatedPage) -> List<SpeechBubble>,
        save: suspend (TranslatedPage) -> Unit
    ): TranslatedPage? = gate.withLock {
        val matching = loadCached()?.takeIf { it.language == language } ?: return@withLock null
        if (matching.profile == profile) return@withLock matching
        val clean = matching.copy(profile = "", bubbles = matching.bubbles.map { it.copy(ru = "") })
        val lines = if (clean.bubbles.isEmpty() || language == "ru") clean.bubbles else translate(clean)
        clean.copy(profile = profile, bubbles = lines).also { save(it) }
    }

    /** Execute an exclusive lifecycle operation (e.g., unloading warm models) under the gate. */
    suspend fun <R> exclusive(block: suspend () -> R): R = gate.withLock { block() }
}

