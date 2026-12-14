package app.koma.reader.ml

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.graphics.BitmapFactory
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** One page in a Burst-OCR + warm-LLM translation batch. */
data class BurstPage(val index: Int, val file: File)

/** Live stage telemetry emitted from background chapter LLM/ML Kit translation. */
data class WorkerTranslationUpdate(
    val pageIndex: Int,
    val phase: EnginePhase,
    val modelName: String,
    val backendLabel: String,
    val bubbleDone: Int = 0,
    val bubbleTotal: Int = 0,
    val tokens: Int = 0
)

/**
 * Pure thermal- and priority-aware GPU pacing plan for native llama.cpp GPU inference (Vulkan / OpenCL).
 * - [tokenDelayMs]: per-token sleep inside native decode loop (0 ms = full speed).
 * - [interBubblePauseMs]: breather between consecutive per-bubble GPU decodes (PLaMo-3 / TranslateGemma4 Sub) on the same page.
 * - [interPageCooldownMs]: breather after finishing a foreground lookahead prefetch page.
 */
internal data class GpuPacingPlan(
    val tokenDelayMs: Int,
    val interBubblePauseMs: Long,
    val interPageCooldownMs: Long
) {
    companion object {
        val ZERO = GpuPacingPlan(tokenDelayMs = 0, interBubblePauseMs = 0L, interPageCooldownMs = 0L)
    }
}

/**
 * Pure policy computing thermal- and priority-aware GPU pacing.
 * Always returns [GpuPacingPlan.ZERO] for non-llama-GPU backends (CPU / LiteRT).
 */
internal fun computeGpuPacing(
    backend: BackendKind,
    powerMode: PowerMode,
    isPrefetch: Boolean,
    thermalStatus: Int
): GpuPacingPlan {
    if (!backend.isLlamaGpu) return GpuPacingPlan.ZERO
    return when {
        powerMode == PowerMode.BACKGROUND_ECO -> when {
            thermalStatus <= PowerManager.THERMAL_STATUS_NONE -> GpuPacingPlan(8, 120L, 0L)
            thermalStatus == PowerManager.THERMAL_STATUS_LIGHT -> GpuPacingPlan(12, 180L, 0L)
            thermalStatus == PowerManager.THERMAL_STATUS_MODERATE -> GpuPacingPlan(16, 280L, 0L)
            else -> GpuPacingPlan(20, 400L, 0L)
        }
        isPrefetch -> when {
            thermalStatus <= PowerManager.THERMAL_STATUS_NONE -> GpuPacingPlan(3, 60L, 300L)
            thermalStatus == PowerManager.THERMAL_STATUS_LIGHT -> GpuPacingPlan(5, 100L, 450L)
            thermalStatus == PowerManager.THERMAL_STATUS_MODERATE -> GpuPacingPlan(8, 180L, 700L)
            else -> GpuPacingPlan(14, 320L, 1_200L)
        }
        else -> when {
            thermalStatus <= PowerManager.THERMAL_STATUS_NONE -> GpuPacingPlan.ZERO
            thermalStatus == PowerManager.THERMAL_STATUS_LIGHT -> GpuPacingPlan(2, 35L, 0L)
            thermalStatus == PowerManager.THERMAL_STATUS_MODERATE -> GpuPacingPlan(5, 100L, 0L)
            else -> GpuPacingPlan(10, 250L, 0L)
        }
    }
}

internal fun isPerBubbleModelFamily(family: ModelFamily): Boolean =
    family == ModelFamily.PLAMO3 || family == ModelFamily.GEMMA4_SUB

internal fun isPerBubbleProfile(profile: String): Boolean {
    val spec = modelSpecOrNull(profile) ?: return false
    return isPerBubbleModelFamily(spec.family)
}

internal fun formatTranslatorLabel(profile: String): String {
    val resolved = normalizeProfile(profile)
    if (resolved == "fast") return "ML Kit"
    val full = manifest[resolved]?.spec?.name ?: return resolved
    return full.substringBefore(" ·").substringBefore(" (").trim().ifBlank { full }
}

/** True iff [bubbles] contains at least one bubble with translatable letters (not blank/punctuation/digits only). */
internal fun hasTranslatableBubbles(bubbles: List<SpeechBubble>): Boolean =
    bubbles.any { isTranslatableBubbleText(it.original) }

/** Preserve non-translatable bubbles (`...`, `?!`, `1868`, etc.) verbatim without invoking any LLM or ML Kit. */
internal fun passThroughNonTranslatable(bubbles: List<SpeechBubble>): List<SpeechBubble> =
    bubbles.map { it.copy(ru = it.original.trim()) }

/**
 * Pure lazy-load gate: returns true ONLY when a translation request genuinely requires loading/invoking
 * an LLM (or ML Kit), i.e. translation is enabled, language is foreign (non-RU), page is not yet cached
 * for the target profile, and OCR found >= 1 translatable bubble.
 */
internal fun shouldInvokeTranslator(
    language: String,
    profile: String,
    cached: TranslatedPage?,
    bubbles: List<SpeechBubble>,
    enabled: Boolean = true
): Boolean {
    if (!enabled) return false
    val lang = language.lowercase().substringBefore('-')
    if (lang == "ru") return false
    val resolved = normalizeProfile(profile)
    if (cached != null && cached.language == lang && cached.profile == resolved) return false
    return hasTranslatableBubbles(bubbles)
}

/**
 * Pure RAM coexistence policy deciding whether a resident warm LLM can safely stay loaded
 * while transient OCR runs (ONNX ComicDetector/Manga-OCR ~250-350 MB peak, or ML Kit ~100-150 MB).
 * Large 4-5+ GB models (e.g. TranslateGemma4 Sub E4B, Hy-MT3 7B) never coexist on <= 8 GB phones
 * (< 9.5 GB totalMem) and require >= 2000 MB free headroom on 12-16 GB phones.
 */
internal fun canCoexistOcrAndLlm(
    totalMemBytes: Long,
    availMemBytes: Long,
    lowMemory: Boolean,
    warmModelEstRamGb: Double = 0.0
): Boolean {
    if (lowMemory || totalMemBytes <= 0L || availMemBytes <= 0L) return false
    if (warmModelEstRamGb >= 4.0) {
        if (totalMemBytes < 9_500_000_000L) return false
        return availMemBytes >= 2_000L * 1024L * 1024L
    }
    val minAvailMb = if (totalMemBytes >= 7_000_000_000L) 1200L else 1400L
    return availMemBytes >= minAvailMb * 1024L * 1024L
}

/**
 * Pure, testable coordinator governing lazy Reader LLM unload policy:
 * - `onReaderOpened()` NEVER cancels a pending unload from a previous closed/inactive session
 *   (so closing a foreign chapter and immediately opening a RU or cached chapter still frees RAM).
 * - `onReaderClosed()` and `onReaderTranslationInactive()` (switching to RU / toggling translation OFF)
 *   reclaim warm LLM RAM IMMEDIATELY (`0 ms`) whenever no background worker is active.
 * - While Reader is actively translating a foreign chapter, keeps the warm LLM for [idleUnloadMs]
 *   between pages; real translation work bumps generation via [beginActiveTranslation] so a
 *   racing unload from a quick OFF->ON toggle can never clobber a freshly needed engine.
 */
internal class ReaderUnloadCoordinator(
    private val idleUnloadMs: Long = 90_000L,
    private val readerClosedUnloadMs: Long = 0L
) {
    private val lock = Any()
    private var readerOpen = false
    private var readerTranslationActive = false
    private var generation = 0L

    val isReaderOpen: Boolean
        get() = synchronized(lock) { readerOpen }

    val isReaderTranslationActive: Boolean
        get() = synchronized(lock) { readerTranslationActive }

    val currentGeneration: Long
        get() = synchronized(lock) { generation }

    /** Mark Reader open WITHOUT cancelling any pending unload (RU/cached Reader must not pin stale LLM). */
    fun onReaderOpened() {
        synchronized(lock) {
            readerOpen = true
        }
    }

    /** Mark Reader translation enabled for a foreign chapter (does NOT load LLM or cancel stale unload until work starts). */
    fun onReaderTranslationActive() {
        synchronized(lock) {
            readerTranslationActive = true
        }
    }

    /** Bump generation right when real translation work starts so any prior scheduled unload becomes stale. */
    fun beginActiveTranslation(): Long = synchronized(lock) {
        ++generation
    }

    /** Reader closed: returns unload delay (0 ms immediate) if no worker is active, or null if worker owns lifecycle. */
    fun onReaderClosed(hasActiveWorker: Boolean): Long? = synchronized(lock) {
        readerOpen = false
        readerTranslationActive = false
        if (hasActiveWorker) null else readerClosedUnloadMs
    }

    /** Translation turned OFF or switched to RU inside Reader: unload immediately (0 ms) if no worker is active. */
    fun onReaderTranslationInactive(hasActiveWorker: Boolean): Long? = synchronized(lock) {
        readerTranslationActive = false
        if (hasActiveWorker) null else readerClosedUnloadMs
    }

    /** Delay to schedule after a Reader page or background worker finishes while app is in foreground. */
    fun postWorkUnloadDelayMs(hasActiveWorker: Boolean): Long? = synchronized(lock) {
        if (hasActiveWorker) return null
        if (readerOpen && readerTranslationActive) idleUnloadMs else readerClosedUnloadMs
    }

    /** Advance generation and capture token for a newly scheduled unload job. */
    fun nextUnloadToken(): Long = synchronized(lock) {
        ++generation
    }

    /** Verify inside exclusive lock that this unload token was not superseded by fresh translation work. */
    fun isTokenCurrent(token: Long): Boolean = synchronized(lock) {
        generation == token
    }
}

/**
 * Pure, testable guard coordinating background chapter workers against Android ON_STOP /
 * onTrimMemory(TRIM_MEMORY_UI_HIDDEN) lifecycle callbacks so background chapter translation
 * is NEVER cancelled/unloaded mid-flight when the user switches apps or locks the screen,
 * while warm LLM RAM is immediately reclaimed as soon as background work completes.
 */
internal class LifecycleUnloadGuard(
    initialInBackground: Boolean = true,
    private val onUnload: () -> Unit
) {
    private val lock = Any()
    private var appInBackground = initialInBackground
    private var activeWorkers = 0
    private var pendingBackgroundUnload = false
    private var urgentUnloadPending = false

    val isAppInBackground: Boolean
        get() = synchronized(lock) { appInBackground }

    val hasActiveWorker: Boolean
        get() = synchronized(lock) { activeWorkers > 0 }

    /** Re-check inside exclusive lock so a rapid background->foreground bounce never unloads a freshly-used model. */
    fun shouldUnloadNow(): Boolean = synchronized(lock) {
        urgentUnloadPending || (activeWorkers == 0 && (appInBackground || pendingBackgroundUnload))
    }

    /** Mark any pending urgent unload as satisfied after unloadWarmLocked() completes. */
    fun clearUrgentUnload() {
        synchronized(lock) { urgentUnloadPending = false }
    }

    fun onAppForeground() {
        synchronized(lock) {
            appInBackground = false
            pendingBackgroundUnload = false
            urgentUnloadPending = false
        }
    }

    /** Returns true if unload was triggered immediately, false if deferred for an active worker. */
    fun onAppBackground(urgent: Boolean = false): Boolean {
        val shouldUnload = synchronized(lock) {
            appInBackground = true
            if (activeWorkers > 0 && !urgent) {
                pendingBackgroundUnload = true
                false
            } else {
                pendingBackgroundUnload = false
                if (urgent) urgentUnloadPending = true
                true
            }
        }
        if (shouldUnload) onUnload()
        return shouldUnload
    }

    /**
     * Memory-pressure hook completely decoupled from [appInBackground] so foreground
     * TRIM_MEMORY_RUNNING_CRITICAL never flips background state.
     */
    fun onMemoryPressure(urgentAbortWorker: Boolean, unloadIfIdle: Boolean = true): Boolean {
        val shouldUnload = synchronized(lock) {
            when {
                urgentAbortWorker -> {
                    urgentUnloadPending = true
                    true
                }
                activeWorkers == 0 && unloadIfIdle -> {
                    urgentUnloadPending = true
                    true
                }
                else -> false
            }
        }
        if (shouldUnload) onUnload()
        return shouldUnload
    }

    fun enterWorker() {
        synchronized(lock) { activeWorkers++ }
    }

    /**
     * Decrement active workers and return whether deferred background/urgent unload is due.
     * When [invokeCallback] is false, caller performs synchronous unload directly (e.g. before stopping FGS).
     */
    fun exitWorker(invokeCallback: Boolean = true): Boolean {
        val shouldUnload = synchronized(lock) {
            activeWorkers = (activeWorkers - 1).coerceAtLeast(0)
            if (activeWorkers == 0 && (appInBackground || pendingBackgroundUnload || urgentUnloadPending)) {
                pendingBackgroundUnload = false
                true
            } else {
                false
            }
        }
        if (shouldUnload && invokeCallback) onUnload()
        return shouldUnload
    }
}

/**
 * Pure, testable priority demand scheduler for Reader translation + next-page background prefetch:
 * 1. ALWAYS translates visible page `N` FIRST (zero lookahead OCR/download delay before `N` renders).
 * 2. Only AFTER visible page `N` is ready does it prefetch `N+1`, `N+2` one page at a time.
 * 3. Swiping onto `inFlightPage` (`N+1`) promotes it IN-PLACE to foreground WITHOUT cancelling!
 * 4. Swiping 1 page away while `inFlightPage` is running lets `inFlightPage` finish (smart non-destructive swipe)
 *    unless [forceImmediate] is requested (e.g. user tapped «Сразу эту»).
 * 5. Jumping >= 2 pages away or switching chapter/lang/profile cancels ONLY the Reader's job immediately.
 */
internal class ReaderPrefetchCore(
    private val scope: CoroutineScope,
    private val isReady: suspend (chapterKey: String, page: Int, lang: String, profile: String) -> Boolean,
    private val processPage: suspend (
        chapterKey: String,
        page: Int,
        lang: String,
        profile: String,
        isPrefetchNow: () -> Boolean
    ) -> Unit,
    private val onState: (chapterKey: String, activePage: Int?, inFlightPage: Int?, prefetchingPage: Int?) -> Unit = { _, _, _, _ -> },
    private val onAllReady: () -> Unit = {},
    private val onAbortCurrent: () -> Unit = {},
    private val onForegroundDemand: (Boolean) -> Unit = {},
    private val onPromoteInFlight: (page: Int) -> Unit = {},
    private val preOcrWindow: (suspend (chapterKey: String, pageIndices: List<Int>, language: String) -> Unit)? = null,
    private val shouldBatchPreOcr: (() -> Boolean)? = null
) {
    data class Demand(
        val chapterKey: String,
        val totalPages: Int,
        val visiblePage: Int,
        val language: String,
        val profile: String,
        val lookahead: Int = 2,
        val revision: Int = 0
    )

    private val lock = Any()
    private val currentDemand = AtomicReference<Demand?>(null)
    private var loopJob: Job? = null
    private var pageJob: Job? = null
    @Volatile private var inFlightChapter: String? = null
    @Volatile private var inFlightPage: Int? = null
    @Volatile private var allReadyForDemand: Demand? = null
    @Volatile private var failedFatalDemand: Demand? = null
    @Volatile private var pendingWork: Boolean = false
    private val failedPrefetchPages = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
    private val preOcredPages = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
    private val wakeup = kotlinx.coroutines.channels.Channel<Unit>(kotlinx.coroutines.channels.Channel.CONFLATED)

    /** Thread-safe, synchronous check whether Reader currently has unfinished demand or an in-flight page. */
    fun hasPendingWork(): Boolean {
        val demand = currentDemand.get() ?: return false
        if (demand.totalPages <= 0 || demand.visiblePage !in 0 until demand.totalPages) return false
        if (inFlightPage != null) return true
        if (allReadyForDemand == demand) return false
        if (failedFatalDemand == demand) return false
        return pendingWork
    }

    /** Clear any fatal pause state and wake the loop if unfinished demand exists (e.g. on foreground resume). */
    fun resumeIfNeeded() {
        val demand = currentDemand.get() ?: return
        if (demand.totalPages <= 0 || demand.visiblePage !in 0 until demand.totalPages) return
        if (allReadyForDemand == demand) return
        failedFatalDemand = null
        failedPrefetchPages.clear()
        pendingWork = true
        ensureLoopRunning()
        wakeup.trySend(Unit)
    }

    fun request(demand: Demand, forceImmediate: Boolean = false) {
        val prev = currentDemand.getAndSet(demand)
        val sameContext = prev != null &&
            prev.chapterKey == demand.chapterKey &&
            prev.language == demand.language &&
            prev.profile == demand.profile &&
            prev.revision == demand.revision
        if (sameContext && prev.visiblePage == demand.visiblePage && !forceImmediate &&
            loopJob?.isActive == true && failedFatalDemand != demand
        ) {
            return
        }
        failedFatalDemand = null
        if (!sameContext || forceImmediate) {
            failedPrefetchPages.clear()
            preOcredPages.clear()
            allReadyForDemand = null
        } else {
            // If user explicitly navigated onto a page that previously failed during background prefetch, retry it!
            failedPrefetchPages.remove(demand.visiblePage)
            if (allReadyForDemand != demand) allReadyForDemand = null
        }
        pendingWork = demand.totalPages > 0 && demand.visiblePage in 0 until demand.totalPages
        val runningPage = inFlightPage
        val runningChapter = inFlightChapter
        val sameRunningContext = sameContext && runningChapter == demand.chapterKey
        val shouldCancelRunning = when {
            runningPage == null -> false
            forceImmediate -> true
            !sameRunningContext -> true
            // Swiped onto the exact page already prefetching -> PROMOTE in-place, NEVER cancel!
            runningPage == demand.visiblePage -> false
            // Swiped onto a cached page while lookahead page is already within new window -> keep going!
            runningPage in demand.visiblePage..(demand.visiblePage + demand.lookahead) -> false
            // Smart 1-page swipe: let neighbor page finish cleanly without wasting GPU work.
            abs(demand.visiblePage - runningPage) == 1 -> false
            // Jumped >= 2 pages away -> abort stale page immediately.
            else -> true
        }
        if (sameRunningContext && runningPage != null && !shouldCancelRunning) {
            val isPromoted = runningPage == demand.visiblePage
            if (isPromoted) {
                // Immediately signal foreground priority (even if currently waiting on Stages.gate!)
                // and push accumulated in-flight stage/tokens straight to foreground banner.
                onForegroundDemand(true)
                onState(demand.chapterKey, demand.visiblePage, runningPage, null)
                onPromoteInFlight(runningPage)
            } else {
                onState(demand.chapterKey, demand.visiblePage, runningPage, null)
            }
        }
        if (shouldCancelRunning) {
            onAbortCurrent()
            synchronized(lock) { pageJob?.cancel() }
        }
        ensureLoopRunning()
        wakeup.trySend(Unit)
    }

    fun stop() {
        currentDemand.set(null)
        allReadyForDemand = null
        failedFatalDemand = null
        pendingWork = false
        failedPrefetchPages.clear()
        preOcredPages.clear()
        onForegroundDemand(false)
        val running = inFlightPage != null
        synchronized(lock) {
            if (running) onAbortCurrent()
            pageJob?.cancel()
            pageJob = null
            loopJob?.cancel()
            loopJob = null
        }
        inFlightPage = null
        inFlightChapter = null
        onState("", null, null, null)
    }

    private fun ensureLoopRunning() {
        synchronized(lock) {
            if (loopJob?.isActive == true) return
            loopJob = scope.launch { runLoop() }
        }
    }

    private suspend fun runLoop() {
        try {
            while (true) {
                // Drain any pending conflated wakeup BEFORE reading demand/flags so a stale initial trySend()
                // can never immediately wake a subsequent fatal-failure or all-ready park.
                wakeup.tryReceive()
                val demand = currentDemand.get()
                if (demand == null || demand.totalPages <= 0 || demand.visiblePage !in 0 until demand.totalPages) {
                    inFlightPage = null
                    inFlightChapter = null
                    pendingWork = false
                    onForegroundDemand(false)
                    onState("", null, null, null)
                    wakeup.receive()
                    continue
                }
                if (failedFatalDemand == demand || allReadyForDemand == demand) {
                    wakeup.receive()
                    continue
                }
                val endPage = (demand.visiblePage + demand.lookahead).coerceAtMost(demand.totalPages - 1)
                val missingInWindow = mutableListOf<Int>()
                // Priority order: ALWAYS visiblePage FIRST, then visiblePage+1 .. visiblePage+lookahead.
                for (candidate in demand.visiblePage..endPage) {
                    val latest = currentDemand.get()
                    if (latest == null || latest != demand) break
                    if (candidate != demand.visiblePage && candidate in failedPrefetchPages) continue
                    val ready = try {
                        isReady(demand.chapterKey, candidate, demand.language, demand.profile)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        false
                    }
                    if (!ready) {
                        missingInWindow.add(candidate)
                        if (preOcrWindow == null) break
                    }
                }
                // If demand changed while checking cache, re-evaluate immediately.
                if (currentDemand.get() != demand) continue

                val nextPage = missingInWindow.firstOrNull()
                if (nextPage == null) {
                    inFlightPage = null
                    inFlightChapter = null
                    allReadyForDemand = demand
                    pendingWork = false
                    onForegroundDemand(false)
                    onState(demand.chapterKey, demand.visiblePage, null, null)
                    onAllReady()
                    wakeup.receive()
                    continue
                }

                // Batch-OCR uncached pages in the lookahead window ONCE before loading LLM so low-RAM devices
                // and cold starts never thrash unload/reload between consecutive pages.
                if (preOcrWindow != null && demand.language != "ru") {
                    val toPreOcr = missingInWindow.filter { it !in preOcredPages }
                    val wantsBatch = toPreOcr.size >= 2 && (shouldBatchPreOcr?.invoke() ?: true)
                    if (wantsBatch) {
                        onForegroundDemand(demand.visiblePage in toPreOcr)
                        inFlightChapter = demand.chapterKey
                        inFlightPage = nextPage
                        onState(demand.chapterKey, demand.visiblePage, nextPage, null)
                        val preJob = scope.launch {
                            try {
                                preOcrWindow(demand.chapterKey, toPreOcr, demand.language)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                // Fall back cleanly to per-page processPage so foreground error UX runs normally.
                            }
                        }
                        synchronized(lock) { pageJob = preJob }
                        try {
                            preJob.join()
                        } finally {
                            synchronized(lock) {
                                if (pageJob === preJob) pageJob = null
                            }
                            inFlightPage = null
                            inFlightChapter = null
                        }
                        if (preJob.isCancelled) {
                            if (currentDemand.get() == demand) {
                                failedFatalDemand = demand
                                pendingWork = false
                                onForegroundDemand(false)
                                onState(demand.chapterKey, demand.visiblePage, null, null)
                                wakeup.receive()
                            }
                            continue
                        }
                        preOcredPages.addAll(toPreOcr)
                        if (currentDemand.get() != demand) continue
                    }
                }

                val pageToRun = nextPage
                val startedAsForeground = pageToRun == demand.visiblePage
                onForegroundDemand(startedAsForeground)
                inFlightChapter = demand.chapterKey
                inFlightPage = pageToRun
                val isPrefetchLambda: () -> Boolean = {
                    val cur = currentDemand.get()
                    cur == null || cur.chapterKey != demand.chapterKey || cur.visiblePage != pageToRun
                }
                // Do NOT display prefetchingPage before processPage actually enters Stages.gate!
                // MangaTranslator sets prefetchingPage + live stage once execution genuinely starts.
                onState(demand.chapterKey, demand.visiblePage, pageToRun, null)

                val job = scope.launch {
                    processPage(demand.chapterKey, pageToRun, demand.language, demand.profile, isPrefetchLambda)
                }
                synchronized(lock) { pageJob = job }
                var failedFatal = false
                try {
                    job.join()
                } finally {
                    synchronized(lock) {
                        if (pageJob === job) pageJob = null
                    }
                    inFlightPage = null
                    inFlightChapter = null
                }
                if (job.isCancelled && currentDemand.get() == demand) {
                    failedFatal = true
                } else if (currentDemand.get() == demand) {
                    val nowReady = runCatching {
                        isReady(demand.chapterKey, pageToRun, demand.language, demand.profile)
                    }.getOrDefault(false)
                    if (!nowReady) {
                        if (pageToRun == demand.visiblePage) {
                            // Foreground page failed: wait for retry or swipe instead of tight-looping.
                            failedFatal = true
                        } else {
                            // Background prefetch page failed: mark failed for this window so loop can still try N+2
                            // without hanging, and automatically retry if the user navigates onto it!
                            failedPrefetchPages.add(pageToRun)
                        }
                    }
                }
                if (failedFatal) {
                    failedFatalDemand = demand
                    pendingWork = false
                    onForegroundDemand(false)
                    onState(demand.chapterKey, demand.visiblePage, null, null)
                    wakeup.receive()
                }
            }
        } finally {
            inFlightPage = null
            inFlightChapter = null
            pendingWork = false
            onForegroundDemand(false)
        }
    }
}

class MangaTranslator(context: Context, client: OkHttpClient) {
    private val app = context.applicationContext
    val models = ModelManager(app, client)

    private val lifecycleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val idleLock = Any()
    private var idleJob: Job? = null
    private val readerUnload = ReaderUnloadCoordinator(
        idleUnloadMs = IDLE_UNLOAD_MS,
        readerClosedUnloadMs = READER_CLOSED_UNLOAD_MS
    )

    @Volatile private var warmEngine: LlmEngine? = null
    @Volatile private var warmProfile: String? = null
    @Volatile private var readerEngineActive = false
    @Volatile private var powerMode: PowerMode = PowerMode.FOREGROUND
    @Volatile private var inFlightPageIndex: Int = -1
    @Volatile private var inFlightStatus: TranslationStatus? = null
    @Volatile private var activeLlmIsPrefetch: Boolean = false
    private val memoryPressureAborted = AtomicBoolean(false)

    private fun detectInitiallyInBackground(): Boolean = runCatching {
        !ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
    }.getOrDefault(true)

    private val lifecycleGuard: LifecycleUnloadGuard = LifecycleUnloadGuard(
        initialInBackground = detectInitiallyInBackground()
    ) {
        cancelIdleUnload()
        warmEngine?.cancel()
        lifecycleScope.launch {
            Stages.exclusive {
                if (lifecycleGuard.shouldUnloadNow()) {
                    unloadWarmLocked()
                }
            }
        }
    }

    init {
        Onnx.thermalStatusProvider = { currentThermalStatus() }
        if (lifecycleGuard.isAppInBackground) {
            powerMode = PowerMode.BACKGROUND_ECO
            Onnx.backgroundEco = true
        }
        models.onBeforeDelete = { id ->
            if (warmProfile == id) {
                warmEngine?.cancel()
            }
            Stages.exclusive {
                if (warmProfile == id) {
                    unloadWarmLocked()
                }
            }
        }
    }

    private val _activeBackend = MutableStateFlow<BackendKind?>(null)
    val activeBackend: StateFlow<BackendKind?> = _activeBackend.asStateFlow()

    private val _loadedProfile = MutableStateFlow<String?>(null)
    val loadedProfile: StateFlow<String?> = _loadedProfile.asStateFlow()

    private val _lastStats = MutableStateFlow<GenerationStats?>(null)
    val lastStats: StateFlow<GenerationStats?> = _lastStats.asStateFlow()

    private val _status = MutableStateFlow<TranslationStatus>(TranslationStatus.Idle)
    val status: StateFlow<TranslationStatus> = _status.asStateFlow()

    private val _prefetch = MutableStateFlow(PrefetchStatus())
    val prefetch: StateFlow<PrefetchStatus> = _prefetch.asStateFlow()

    fun clearStatus() {
        _status.value = TranslationStatus.Idle
    }

    internal fun updatePrefetch(
        chapterKey: String,
        activePage: Int?,
        inFlightPage: Int?,
        prefetchingPage: Int?,
        totalPages: Int = _prefetch.value.totalPages,
        prefetchStage: String? = null
    ) {
        _prefetch.update {
            val keepActivePrefetch = prefetchingPage == null &&
                inFlightPage != null &&
                it.chapterKey == chapterKey &&
                it.prefetchingPage == inFlightPage &&
                activePage != inFlightPage
            val nextPrefetchPage = if (keepActivePrefetch) it.prefetchingPage else prefetchingPage
            val nextStage = when {
                prefetchStage != null -> prefetchStage
                keepActivePrefetch -> it.prefetchStage
                nextPrefetchPage == null -> ""
                else -> it.prefetchStage
            }
            it.copy(
                chapterKey = chapterKey,
                activePage = activePage,
                inFlightPage = inFlightPage,
                prefetchingPage = nextPrefetchPage,
                prefetchStage = nextStage,
                totalPages = totalPages
            )
        }
    }

    /** Immediately push accumulated stage/tokens/clock of an in-flight prefetch page to the foreground banner on swipe. */
    internal fun promoteInFlightToForeground(pageIndex: Int) {
        _prefetch.update {
            if (it.prefetchingPage == pageIndex) it.copy(prefetchingPage = null, prefetchStage = "") else it
        }
        val snap = inFlightStatus
        if (inFlightPageIndex == pageIndex && snap != null) {
            _status.value = snap
        }
        if (readerEngineActive || inFlightPageIndex == pageIndex) {
            activeLlmIsPrefetch = false
            applyGpuPacing(warmEngine, isPrefetch = false)
        }
    }

    private fun reportReaderStage(
        pageIndex: Int,
        isPrefetchNow: () -> Boolean,
        status: TranslationStatus,
        compactStage: String
    ) {
        inFlightPageIndex = pageIndex
        inFlightStatus = status
        if (!isPrefetchNow()) {
            _status.value = status
            _prefetch.update {
                if (it.prefetchingPage == pageIndex) it.copy(prefetchingPage = null, prefetchStage = "") else it
            }
        } else {
            _prefetch.update {
                it.copy(prefetchingPage = pageIndex, prefetchStage = compactStage)
            }
        }
    }

    /** True when the warm LLM and transient OCR (~250–350 MB peak, pure CPU EP freed on close) can safely coexist in RAM. */
    fun canCoexistOcrAndLlm(): Boolean {
        val am = app.getSystemService(ActivityManager::class.java) ?: return false
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val warmEstRamGb = warmProfile?.let { manifest[it]?.spec?.estRamGb } ?: 0.0
        return canCoexistOcrAndLlm(
            totalMemBytes = info.totalMem,
            availMemBytes = info.availMem,
            lowMemory = info.lowMemory,
            warmModelEstRamGb = warmEstRamGb
        )
    }

    fun hasWarmEngine(): Boolean = warmEngine?.isLoaded == true

    /**
     * True iff [language] is non-Russian and its required OCR models are ready without network download:
     * - JA requires local ONNX `detector` + `mangaocr`
     * - EN/KO/ZH run directly through Google ML Kit (no 95 MB ONNX detector needed).
     */
    fun canAutoOcr(language: String): Boolean {
        val lang = language.lowercase().substringBefore('-')
        if (lang == "ru") return false
        if (lang !in listOf("en", "ko", "zh", "ja")) return false
        if (lang == "ja") {
            return models.isInstalled("detector") && models.isInstalled("mangaocr")
        }
        return true
    }

    /** Dynamically adjust native LLM / ONNX thread counts, GPU pacing & OS thread priority for foreground vs background eco mode. */
    fun setPowerMode(mode: PowerMode) {
        powerMode = mode
        Onnx.backgroundEco = (mode == PowerMode.BACKGROUND_ECO)
        val engine = warmEngine
        engine?.setPowerMode(mode)
        if (engine != null) {
            applyGpuPacing(engine, isPrefetch = activeLlmIsPrefetch)
        }
    }

    private fun cancelIdleUnload() {
        synchronized(idleLock) {
            readerUnload.beginActiveTranslation()
            idleJob?.cancel()
            idleJob = null
        }
    }

    private suspend fun unloadWarmSynchronouslyIfDue() {
        cancelIdleUnload()
        withContext(NonCancellable + Dispatchers.IO) {
            Stages.exclusive {
                if (lifecycleGuard.shouldUnloadNow()) {
                    unloadWarmLocked()
                }
            }
        }
    }

    private suspend fun unloadWarmSynchronouslyIfIdle() {
        val token = synchronized(idleLock) {
            idleJob?.cancel()
            idleJob = null
            readerUnload.nextUnloadToken()
        }
        withContext(NonCancellable + Dispatchers.IO) {
            Stages.exclusive {
                val stillCurrent = synchronized(idleLock) { readerUnload.isTokenCurrent(token) }
                if (stillCurrent && !lifecycleGuard.hasActiveWorker && !readerEngineActive &&
                    !(readerUnload.isReaderOpen && readerUnload.isReaderTranslationActive)
                ) {
                    unloadWarmLocked()
                }
            }
        }
    }

    private fun currentThermalStatus(): Int {
        if (Build.VERSION.SDK_INT < 29) return PowerManager.THERMAL_STATUS_NONE
        val pm = runCatching { app.getSystemService(PowerManager::class.java) }.getOrNull()
            ?: return PowerManager.THERMAL_STATUS_NONE
        return runCatching { pm.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
    }

    private fun applyGpuPacing(engine: LlmEngine?, isPrefetch: Boolean): GpuPacingPlan {
        if (engine == null) return GpuPacingPlan.ZERO
        val plan = computeGpuPacing(
            backend = engine.activeBackend,
            powerMode = powerMode,
            isPrefetch = isPrefetch,
            thermalStatus = currentThermalStatus()
        )
        engine.setGpuTokenDelayMs(plan.tokenDelayMs)
        return plan
    }

    private fun pauseBetweenBubblesInterruptibly(
        pauseMs: Long,
        startedAsPrefetch: Boolean,
        isPrefetchNow: () -> Boolean
    ) {
        var remaining = pauseMs
        while (remaining > 0L) {
            if (Thread.currentThread().isInterrupted) {
                throw CancellationException("Translation cancelled")
            }
            if (startedAsPrefetch && !isPrefetchNow() && powerMode == PowerMode.FOREGROUND) {
                break
            }
            val step = minOf(remaining, 20L)
            try {
                Thread.sleep(step)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException("Translation cancelled")
            }
            remaining -= step
        }
    }

    private suspend fun paceForPrefetchIfNeeded(isPrefetchNow: () -> Boolean) {
        if (powerMode != PowerMode.FOREGROUND || !isPrefetchNow()) return
        val backend = warmEngine?.activeBackend ?: return
        val cooldownMs = computeGpuPacing(
            backend = backend,
            powerMode = powerMode,
            isPrefetch = true,
            thermalStatus = currentThermalStatus()
        ).interPageCooldownMs
        var remaining = cooldownMs
        while (remaining > 0L) {
            if (!isPrefetchNow() || powerMode != PowerMode.FOREGROUND) break
            val step = minOf(remaining, 50L)
            delay(step)
            remaining -= step
        }
    }

    private fun computeEcoCooldownMs(): Long {
        return when (currentThermalStatus()) {
            PowerManager.THERMAL_STATUS_NONE -> 350L
            PowerManager.THERMAL_STATUS_LIGHT -> 600L
            PowerManager.THERMAL_STATUS_MODERATE -> 1_500L
            PowerManager.THERMAL_STATUS_SEVERE -> 3_500L
            else -> -1L // CRITICAL / EMERGENCY / SHUTDOWN
        }
    }

    /** Adaptive inter-page cooldown in BACKGROUND_ECO so the device stays responsive and cool while user uses other apps. */
    private suspend fun paceForBackgroundEco() {
        if (powerMode != PowerMode.BACKGROUND_ECO) return
        val delayMs = computeEcoCooldownMs()
        if (delayMs < 0L) {
            delay(5_000L)
            if (powerMode == PowerMode.BACKGROUND_ECO && computeEcoCooldownMs() < 0L) {
                throw MemoryPressureException("Устройство перегрелось — фоновый перевод временно приостановлен")
            }
            return
        }
        if (delayMs > 0L) delay(delayMs)
    }

    /** Cancel native decode ONLY when the Reader itself is actively using the engine (never kill background workers!). */
    fun cancelReaderActive() {
        if (readerEngineActive) {
            warmEngine?.cancel()
        }
    }

    /** Cancel any active native decode immediately. */
    fun cancelActive() {
        warmEngine?.cancel()
    }

    /** Lifecycle hook: app moved to foreground (ProcessLifecycleOwner ON_START / Activity onResume). */
    fun onAppForeground() {
        memoryPressureAborted.set(false)
        lifecycleGuard.onAppForeground()
        setPowerMode(PowerMode.FOREGROUND)
    }

    /**
     * Lifecycle hook: app moved to background (ON_STOP / TRIM_MEMORY_UI_HIDDEN).
     * Switches to BACKGROUND_ECO, protects active background chapter workers / Option B Reader handoff,
     * and reclaims RAM immediately when idle.
     */
    fun onAppBackground(urgent: Boolean = false) {
        setPowerMode(PowerMode.BACKGROUND_ECO)
        lifecycleGuard.onAppBackground(urgent)
    }

    /**
     * OS memory pressure callback (onTrimMemory / onLowMemory), strictly decoupled from [onAppBackground]:
     * - NEVER flips `appInBackground = true` on foreground `TRIM_MEMORY_RUNNING_CRITICAL`.
     * - Always trims transient KV caches (e.g. LiteRT cloned prefix) first.
     * - While a background worker / Option B handoff is active, aborts via retryable [MemoryPressureException]
     *   ONLY on `TRIM_MEMORY_COMPLETE` / `onLowMemory()`; `TRIM_MEMORY_RUNNING_CRITICAL` and `TRIM_MEMORY_MODERATE`
     *   only trim transient KV caches while active and unload only when idle.
     */
    @Suppress("DEPRECATION")
    fun onMemoryPressure(level: Int) {
        val isComplete = level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        val isRunningCritical = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        val isModerateOrHigher = level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        warmEngine?.let { engine ->
            lifecycleScope.launch { runCatching { engine.trimTransientMemory() } }
        }
        if (isComplete) {
            lifecycleScope.launch { runCatching { OcrPage.closeCachedRecognizers() } }
        }
        if (lifecycleGuard.hasActiveWorker) {
            if (isComplete) {
                Log.w(TAG, "[MEMORY_PRESSURE] complete/lowMemory level=$level while worker active -> aborting with MemoryPressureException")
                memoryPressureAborted.set(true)
                lifecycleGuard.onMemoryPressure(urgentAbortWorker = true)
            } else {
                Log.i(TAG, "[MEMORY_PRESSURE] non-complete level=$level while worker active -> trimmed transient KV only")
            }
            return
        }
        if (isComplete || isRunningCritical || isModerateOrHigher) {
            if (readerEngineActive && !isComplete) {
                Log.w(TAG, "[MEMORY_PRESSURE] level=$level during active Reader decode -> trimmed transient KV only")
                return
            }
            if (readerEngineActive && isComplete) {
                Log.w(TAG, "[MEMORY_PRESSURE] complete/lowMemory level=$level during active Reader decode -> aborting with MemoryPressureException")
                memoryPressureAborted.set(true)
                lifecycleGuard.onMemoryPressure(urgentAbortWorker = true)
                return
            }
            Log.w(TAG, "[MEMORY_PRESSURE] level=$level idle -> unloading warm LLM")
            lifecycleGuard.onMemoryPressure(urgentAbortWorker = false, unloadIfIdle = true)
        }
    }

    /** Called when Reader enters composition (never loads an LLM and never cancels a pending unload). */
    fun onReaderOpened() {
        readerUnload.onReaderOpened()
    }

    /** Called when Reader actively requests translation for a foreign chapter (does NOT load LLM eagerly). */
    fun onReaderTranslationActive() {
        readerUnload.onReaderTranslationActive()
    }

    /** Called when Reader switches to Russian or disables translation: free warm LLM immediately if no worker is active. */
    fun onReaderTranslationInactive() {
        cancelReaderActive()
        val delayMs = readerUnload.onReaderTranslationInactive(lifecycleGuard.hasActiveWorker) ?: return
        if (lifecycleGuard.isAppInBackground) {
            lifecycleGuard.onAppBackground(urgent = false)
        } else {
            scheduleIdleUnload(delayMs)
        }
    }

    /** Called when Reader closes: frees warm LLM immediately when no background worker is active. */
    fun onReaderClosed() {
        cancelReaderActive()
        val delayMs = readerUnload.onReaderClosed(lifecycleGuard.hasActiveWorker) ?: return
        if (lifecycleGuard.isAppInBackground) {
            lifecycleGuard.onAppBackground(urgent = false)
        } else {
            scheduleIdleUnload(delayMs)
        }
    }

    /** Enter Option B background handoff when minimizing from Reader with pending N..N+2 translation. */
    fun enterBackgroundHandoff() {
        cancelIdleUnload()
        setPowerMode(PowerMode.BACKGROUND_ECO)
        lifecycleGuard.enterWorker()
    }

    /** Exit Option B background handoff and SYNCHRONOUSLY unload warm LLM before stopping ForegroundService. */
    suspend fun exitBackgroundHandoffAndUnloadIfIdle() {
        val shouldUnload = lifecycleGuard.exitWorker(invokeCallback = false)
        if (shouldUnload) {
            unloadWarmSynchronouslyIfDue()
        } else if (warmEngine != null && !lifecycleGuard.hasActiveWorker) {
            val delayMs = readerUnload.postWorkUnloadDelayMs(hasActiveWorker = false)
            if (delayMs == 0L) {
                unloadWarmSynchronouslyIfIdle()
            } else if (delayMs != null) {
                scheduleIdleUnload(delayMs)
            }
        }
    }

    /**
     * Wrap a background chapter worker so ON_STOP/TRIM_MEMORY_UI_HIDDEN never kills it mid-chapter,
     * and SYNCHRONOUSLY unload warm LLM inside NonCancellable before returning and stopping FGS.
     */
    suspend fun <R> runAsBackgroundWorker(block: suspend () -> R): R {
        cancelIdleUnload()
        lifecycleGuard.enterWorker()
        if (lifecycleGuard.isAppInBackground) {
            setPowerMode(PowerMode.BACKGROUND_ECO)
        }
        return try {
            block()
        } finally {
            val shouldUnload = lifecycleGuard.exitWorker(invokeCallback = false)
            if (shouldUnload) {
                unloadWarmSynchronouslyIfDue()
            } else if (warmEngine != null && !lifecycleGuard.hasActiveWorker) {
                val delayMs = readerUnload.postWorkUnloadDelayMs(hasActiveWorker = false)
                if (delayMs == 0L) {
                    unloadWarmSynchronouslyIfIdle()
                } else if (delayMs != null) {
                    scheduleIdleUnload(delayMs)
                }
            }
        }
    }

    /** Unload warm LLM asynchronously if idle (never corrupts appInBackground). */
    fun requestUnload() {
        lifecycleGuard.onMemoryPressure(urgentAbortWorker = false, unloadIfIdle = true)
    }

    /** Unload warm LLM immediately if idle (generation-safe: never races with fresh translation start). */
    fun unloadIfIdle() {
        scheduleIdleUnload(0L)
    }

    /** Unload warm LLM after an idle delay (90s idle in active foreign Reader, or 0ms immediate when closed/inactive). */
    fun scheduleIdleUnload(delayMs: Long = IDLE_UNLOAD_MS) {
        if (lifecycleGuard.hasActiveWorker) return
        val postDelay = readerUnload.postWorkUnloadDelayMs(hasActiveWorker = false) ?: return
        val targetDelay = if (delayMs <= 0L) 0L else minOf(delayMs, postDelay)
        if (targetDelay == 0L && warmEngine == null) return
        synchronized(idleLock) {
            idleJob?.cancel()
            val token = readerUnload.nextUnloadToken()
            idleJob = lifecycleScope.launch {
                if (targetDelay > 0L) delay(targetDelay)
                Stages.exclusive {
                    val stillCurrent = synchronized(idleLock) { readerUnload.isTokenCurrent(token) }
                    if (stillCurrent && !lifecycleGuard.hasActiveWorker && !readerEngineActive) {
                        unloadWarmLocked()
                    }
                }
            }
        }
    }

    /** Explicit suspend unload (e.g. manual cleanup). */
    suspend fun unloadWarm() = withContext(Dispatchers.IO) {
        cancelIdleUnload()
        Stages.exclusive { unloadWarmLocked() }
    }

    private fun unloadWarmLocked() {
        warmEngine?.let { engine ->
            Log.i(TAG, "[TRANSLATOR_UNLOAD] profile=$warmProfile path=${engine.loadedModelPath}")
            runCatching { engine.unload() }
        }
        warmEngine = null
        warmProfile = null
        _activeBackend.value = null
        _loadedProfile.value = null
        lifecycleGuard.clearUrgentUnload()
    }

    private fun shortBackend(kind: BackendKind?, spec: AiModelSpec): String = when (kind) {
        BackendKind.LLAMA_VULKAN -> "Vulkan GPU"
        BackendKind.LLAMA_OPENCL -> "OpenCL GPU"
        BackendKind.LLAMA_CPU -> "CPU"
        BackendKind.LITERT_NPU -> "NPU"
        BackendKind.LITERT_GPU -> "GPU"
        BackendKind.LITERT_CPU -> "CPU"
        null -> if (spec.isLiteRt) "LiteRT" else "GPU/CPU"
    }

    private fun formatError(e: Throwable, profile: String): Pair<String, String> {
        val raw = e.message.orEmpty()
        return when {
            e is ModelNotInstalledException ->
                "Модель не скачана" to "Скачай «${e.modelName}» или выбери другую модель."
            e is MemoryPressureException ->
                "Не хватило оперативной памяти" to (e.message?.takeIf { it.isNotBlank() }
                    ?: "Закрой тяжёлые приложения или выбери более лёгкую модель (Hy-MT3 1.8B).")
            e is OutOfMemoryError || raw.contains("memory", true) || raw.contains("OOM", true) || raw.contains("allocate", true) ->
                "Не хватило оперативной памяти" to "Закрой тяжёлые приложения или выбери более лёгкую модель (Hy-MT3 1.8B)."
            raw.contains("OpenCL", true) || raw.contains("GPU", true) ->
                "Ошибка ускорителя GPU" to "Попробуй повторить или переключиться на CPU-модель (Hy-MT3 1.8B)."
            raw.contains("Не удалось разобрать", true) || raw.contains("JSON", true) ->
                "Модель вернула некорректный ответ" to "Нажми «Повторить» или смени модель перевода."
            raw.contains("HTTP", true) || raw.contains("connect", true) || raw.contains("network", true) ->
                "Ошибка сети" to (raw.ifBlank { "Проверь интернет-соединение и повтори." })
            else ->
                "Ошибка перевода" to raw.ifBlank { "Не удалось перевести страницу ($profile)." }
        }
    }

    private fun emitMissingOrPartialModelStatus(profile: String, pageIndex: Int) {
        val spec = manifest.getValue(profile).spec
        val st = models.states.value[profile]
        val total = spec.bytes.coerceAtLeast(1L)
        val downloaded = st?.downloaded ?: 0L
        val pct = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
        _status.value = when {
            st?.running == true -> TranslationStatus.DownloadingModel(profile, spec.name, pct, downloaded, spec.bytes, pageIndex)
            downloaded > 0L -> TranslationStatus.ModelIncomplete(profile, spec.name, pct.coerceIn(1, 99), downloaded, spec.bytes, pageIndex)
            else -> TranslationStatus.ModelMissing(profile, spec.name, spec.bytes, pageIndex)
        }
    }

    private suspend fun ensureWarmEngine(
        profile: String,
        pageIndex: Int,
        autoDownload: Boolean,
        onWorkerLoad: ((modelName: String, backendLabel: String) -> Unit)? = null
    ): Pair<LlmEngine, AiModelSpec> {
        val bundle = manifest.getValue(profile)
        val directory = models.requireFiles(profile, autoDownload = autoDownload)
        val modelFile = File(directory, bundle.files.single().name)
        val path = modelFile.path
        val existing = warmEngine
        if (existing != null && warmProfile == profile && existing.loadedModelPath == path && existing.isLoaded) {
            existing.setPowerMode(powerMode)
            Log.i(TAG, "[TRANSLATOR_REUSE] profile=$profile backend=${existing.activeBackend}")
            return existing to bundle.spec
        }
        Log.i(TAG, "[TRANSLATOR_LOAD] profile=$profile prev=$warmProfile path=$path")
        val loadListener: EngineProgressListener? = if (pageIndex >= 0 || onWorkerLoad != null) {
            { phase, _ ->
                if (phase == EnginePhase.LOADING_MODEL) {
                    val backendStr = shortBackend(null, bundle.spec)
                    if (pageIndex >= 0) {
                        _status.value = TranslationStatus.LoadingModel(
                            modelName = bundle.spec.name,
                            backendLabel = backendStr,
                            pageIndex = pageIndex
                        )
                    }
                    onWorkerLoad?.invoke(bundle.spec.name, backendStr)
                }
            }
        } else null
        unloadWarmLocked()
        val created = LlmEngineFactory.create(path, app)
        created.setPowerMode(powerMode)
        try {
            runInterruptible {
                created.load(path, nCtx = DEFAULT_CTX, preferGpu = true, onProgress = loadListener)
            }
        } catch (e: Throwable) {
            runCatching { created.unload() }
            throw e
        }
        warmEngine = created
        warmProfile = profile
        _activeBackend.value = created.activeBackend
        _loadedProfile.value = profile
        return created to bundle.spec
    }

    /**
     * Translate a single page with full cache-race protection, staged memory safety,
     * warm LLM reuse, prefix KV caching, and live TranslationStatus updates.
     */
    suspend fun translate(
        file: File,
        language: String,
        profile: String,
        cached: TranslatedPage? = null,
        context: TranslationContext = TranslationContext(),
        pageIndex: Int = 0,
        autoDownload: Boolean = false,
        loadCached: (suspend () -> TranslatedPage?)? = null,
        save: suspend (TranslatedPage) -> Unit
    ): TranslatedPage = withContext(Dispatchers.IO) {
        val lang = language.lowercase().substringBefore('-')
        val resolvedProfile = normalizeProfile(profile)
        require(lang in listOf("en", "ko", "zh", "ja", "ru")) { "Выбери язык главы в читалке" }
        if (lang == "ru") {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            require(options.outWidth > 0 && options.outHeight > 0) { "Не удалось открыть страницу" }
            return@withContext TranslatedPage(options.outWidth, options.outHeight, lang, emptyList(), resolvedProfile)
        }
        val preCached = (loadCached?.invoke() ?: cached)?.takeIf { it.language == lang && it.profile == resolvedProfile }
        if (preCached != null) {
            return@withContext preCached
        }
        if (!autoDownload && resolvedProfile != "fast" && !models.isInstalled(resolvedProfile)) {
            val spec = manifest.getValue(resolvedProfile).spec
            emitMissingOrPartialModelStatus(resolvedProfile, pageIndex)
            throw ModelNotInstalledException(resolvedProfile, spec.name, spec.bytes)
        }
        cancelIdleUnload()
        try {
            val result = Stages.process(
                cached = cached,
                language = lang,
                profile = resolvedProfile,
                loadCached = loadCached,
                beforeOcr = {
                    if (canCoexistOcrAndLlm()) {
                        warmEngine?.trimTransientMemory()
                    } else {
                        unloadWarmLocked()
                    }
                },
                open = {
                    _status.value = TranslationStatus.DetectingText(pageIndex)
                    val detector = if (lang == "ja") models.requireFiles("detector", autoDownload = true) else null
                    val japanese = if (lang == "ja") models.requireFiles("mangaocr", autoDownload = true) else null
                    OcrPage(app, detector, japanese, lang)
                },
                recognize = { ocr ->
                    ocr.scan(file) { stage, done, total ->
                        _status.value = if (stage == "detect") {
                            TranslationStatus.DetectingText(pageIndex)
                        } else {
                            TranslationStatus.RecognizingOcr(done, total, pageIndex)
                        }
                    }
                },
                translate = { page ->
                    translateBubblesLocked(page, resolvedProfile, context, pageIndex, isPrefetch = false, autoDownload = autoDownload)
                },
                save = save
            )
            _status.value = TranslationStatus.Done(result.bubbles.size, fromCache = false, pageIndex = pageIndex)
            result
        } catch (e: CancellationException) {
            if (memoryPressureAborted.compareAndSet(true, false)) {
                val mp = MemoryPressureException()
                val (title, msg) = formatError(mp, resolvedProfile)
                _status.value = TranslationStatus.Error(title, msg, resolvedProfile, pageIndex)
                throw mp
            }
            throw e
        } catch (e: ModelNotInstalledException) {
            emitMissingOrPartialModelStatus(e.profileId, pageIndex)
            throw e
        } catch (e: Throwable) {
            val (title, msg) = formatError(e, resolvedProfile)
            _status.value = TranslationStatus.Error(title, msg, resolvedProfile, pageIndex)
            throw e
        } finally {
            if (warmEngine != null) scheduleIdleUnload(IDLE_UNLOAD_MS)
        }
    }

    /**
     * Burst-OCR + Warm-LLM pipeline for Reader lookahead ([N, N+1, N+2]):
     * 1. Fails fast with ModelMissing if the chosen translator isn't downloaded yet (when autoDownload=false).
     * 2. Runs ONE Detector -> close -> ONE OCR session across uncached pages in the burst.
     * 3. Translates visible page N FIRST (high priority), then background-prefetches N+1, N+2
     *    using the warm LLM + cached static prefix.
     */
    suspend fun translateBurst(
        pages: List<BurstPage>,
        language: String,
        profile: String,
        chapterKey: String = "",
        totalChapterPages: Int = 0,
        autoDownload: Boolean = false,
        contextForPage: suspend (Int) -> TranslationContext,
        loadCached: suspend (Int) -> TranslatedPage?,
        save: suspend (Int, TranslatedPage) -> Unit,
        onPageDone: (suspend (Int, TranslatedPage) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        if (pages.isEmpty()) return@withContext
        val lang = language.lowercase().substringBefore('-')
        val resolvedProfile = normalizeProfile(profile)
        require(lang in listOf("en", "ko", "zh", "ja", "ru")) { "Выбери язык главы в читалке" }
        if (lang == "ru") return@withContext

        val anyUncached = pages.any { item ->
            val existing = loadCached(item.index)
            existing == null || existing.language != lang || existing.profile != resolvedProfile
        }
        if (!anyUncached) return@withContext

        val focusPage = pages.first().index
        if (!autoDownload && resolvedProfile != "fast" && !models.isInstalled(resolvedProfile)) {
            val spec = manifest.getValue(resolvedProfile).spec
            emitMissingOrPartialModelStatus(resolvedProfile, focusPage)
            throw ModelNotInstalledException(resolvedProfile, spec.name, spec.bytes)
        }

        cancelIdleUnload()
        _prefetch.update {
            it.copy(
                chapterKey = chapterKey,
                activePage = focusPage,
                inFlightPage = focusPage,
                prefetchingPage = null,
                totalPages = totalChapterPages
            )
        }
        try {
            // Pass 1: Burst-OCR all pages missing OCR in Room inside ONE ONNX session pair.
            Stages.burstOcr(
                items = pages,
                language = lang,
                loadCached = { loadCached(it.index) },
                beforeOcr = {
                    if (canCoexistOcrAndLlm()) {
                        warmEngine?.trimTransientMemory()
                    } else {
                        unloadWarmLocked()
                    }
                },
                open = {
                    _status.value = TranslationStatus.DetectingText(focusPage)
                    val detector = if (lang == "ja") models.requireFiles("detector", autoDownload = true) else null
                    val japanese = if (lang == "ja") models.requireFiles("mangaocr", autoDownload = true) else null
                    OcrPage(app, detector, japanese, lang)
                },
                recognizeAll = { ocr, missing, onReady ->
                    ocr.scanBurst(
                        files = missing.map { it.file },
                        onPageReady = { pos, page -> onReady(missing[pos], page) },
                        onProgress = { stage, done, total ->
                            // Only drive foreground banner when visible page itself still needs OCR.
                            if (missing.any { it.index == focusPage }) {
                                _status.value = if (stage == "detect") {
                                    TranslationStatus.DetectingText(focusPage)
                                } else {
                                    TranslationStatus.RecognizingOcr(done, total, focusPage)
                                }
                            }
                        }
                    )
                },
                save = { item, page -> save(item.index, page) }
            )

            // Pass 2: Translate each page in order (focus page FIRST, then lookahead N+1, N+2).
            if (resolvedProfile == "fast") {
                translateBurstFast(pages, lang, resolvedProfile, focusPage, loadCached, save, onPageDone)
            } else {
                for (item in pages) {
                    val isPrefetch = item.index != focusPage
                    _prefetch.update {
                        it.copy(
                            activePage = focusPage,
                            inFlightPage = item.index,
                            prefetchingPage = if (isPrefetch) item.index else null
                        )
                    }
                    var ranLlm = false
                    val result = Stages.translateCached(
                        language = lang,
                        profile = resolvedProfile,
                        loadCached = { loadCached(item.index) },
                        translate = { page ->
                            if (!hasTranslatableBubbles(page.bubbles)) {
                                passThroughNonTranslatable(page.bubbles)
                            } else {
                                ranLlm = true
                                val ctx = contextForPage(item.index)
                                translateWithLlmLocked(page, resolvedProfile, ctx, item.index, isPrefetch, autoDownload)
                            }
                        },
                        save = { save(item.index, it) }
                    )
                    if (result != null) {
                        if (!isPrefetch) {
                            _status.value = TranslationStatus.Done(result.bubbles.size, fromCache = false, pageIndex = item.index)
                        }
                        onPageDone?.invoke(item.index, result)
                        if (isPrefetch && ranLlm) {
                            paceForPrefetchIfNeeded { true }
                        }
                    }
                }
            }
            _status.value = TranslationStatus.Idle
        } catch (e: CancellationException) {
            if (memoryPressureAborted.compareAndSet(true, false)) {
                val mp = MemoryPressureException()
                val (title, msg) = formatError(mp, resolvedProfile)
                _status.value = TranslationStatus.Error(title, msg, resolvedProfile, focusPage)
                throw mp
            }
            throw e
        } catch (e: ModelNotInstalledException) {
            emitMissingOrPartialModelStatus(e.profileId, focusPage)
            throw e
        } catch (e: Throwable) {
            val (title, msg) = formatError(e, resolvedProfile)
            _status.value = TranslationStatus.Error(title, msg, resolvedProfile, focusPage)
            throw e
        } finally {
            _prefetch.update { it.copy(inFlightPage = null, prefetchingPage = null) }
            if (warmEngine != null) scheduleIdleUnload(IDLE_UNLOAD_MS)
        }
    }

    /**
     * Single-page Reader translation supporting dynamic foreground promotion:
     * if [isPrefetchNow] starts `true` (background prefetch of N+1) and the user swipes onto
     * this page mid-translation, [isPrefetchNow] flips to `false` and live progress immediately
     * drives the foreground Reader banner with zero cancellation or wasted GPU work!
     */
    suspend fun translateForReader(
        file: File,
        language: String,
        profile: String,
        context: TranslationContext,
        pageIndex: Int,
        isPrefetchNow: () -> Boolean,
        loadCached: suspend () -> TranslatedPage?,
        save: suspend (TranslatedPage) -> Unit
    ): TranslatedPage = withContext(Dispatchers.IO) {
        val lang = language.lowercase().substringBefore('-')
        val resolvedProfile = normalizeProfile(profile)
        require(lang in listOf("en", "ko", "zh", "ja", "ru")) { "Выбери язык главы в читалке" }
        if (lang == "ru") {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, options)
            require(options.outWidth > 0 && options.outHeight > 0) { "Не удалось открыть страницу" }
            return@withContext TranslatedPage(options.outWidth, options.outHeight, lang, emptyList(), resolvedProfile)
        }
        val preCached = loadCached()?.takeIf { it.language == lang && it.profile == resolvedProfile }
        if (preCached != null) {
            return@withContext preCached
        }
        if (resolvedProfile != "fast" && !models.isInstalled(resolvedProfile)) {
            val spec = manifest.getValue(resolvedProfile).spec
            if (!isPrefetchNow()) emitMissingOrPartialModelStatus(resolvedProfile, pageIndex)
            throw ModelNotInstalledException(resolvedProfile, spec.name, spec.bytes)
        }
        cancelIdleUnload()
        var pageStartedAtMs = 0L
        var ranLlm = false
        val runBody: suspend () -> TranslatedPage = {
            Stages.process(
                cached = null,
                language = lang,
                profile = resolvedProfile,
                loadCached = loadCached,
                beforeOcr = {
                    if (canCoexistOcrAndLlm()) {
                        warmEngine?.trimTransientMemory()
                    } else {
                        unloadWarmLocked()
                    }
                },
                open = {
                    pageStartedAtMs = System.currentTimeMillis()
                    reportReaderStage(
                        pageIndex, isPrefetchNow,
                        TranslationStatus.DetectingText(pageIndex, startedAtMs = pageStartedAtMs),
                        "OCR"
                    )
                    val detector = if (lang == "ja") models.requireFiles("detector", autoDownload = true) else null
                    val japanese = if (lang == "ja") models.requireFiles("mangaocr", autoDownload = true) else null
                    OcrPage(app, detector, japanese, lang)
                },
                recognize = { ocr ->
                    ocr.scan(file) { stage, done, total ->
                        val st = if (stage == "detect") {
                            TranslationStatus.DetectingText(pageIndex, startedAtMs = pageStartedAtMs)
                        } else {
                            TranslationStatus.RecognizingOcr(done, total, pageIndex, startedAtMs = pageStartedAtMs)
                        }
                        val label = if (stage == "detect") "OCR" else "OCR $done/$total"
                        reportReaderStage(pageIndex, isPrefetchNow, st, label)
                    }
                },
                translate = { page ->
                    if (!hasTranslatableBubbles(page.bubbles)) {
                        passThroughNonTranslatable(page.bubbles)
                    } else {
                        if (pageStartedAtMs == 0L) pageStartedAtMs = System.currentTimeMillis()
                        ranLlm = (resolvedProfile != "fast")
                        readerEngineActive = true
                        try {
                            translateBubblesLocked(
                                page = page,
                                profile = resolvedProfile,
                                context = context,
                                pageIndex = pageIndex,
                                isPrefetchNow = isPrefetchNow,
                                autoDownload = false,
                                startedAtMs = pageStartedAtMs
                            )
                        } finally {
                            readerEngineActive = false
                        }
                    }
                },
                save = save
            )
        }
        try {
            val result = if (!isPrefetchNow()) {
                Stages.withForegroundPriority { runBody() }
            } else {
                runBody()
            }
            if (!isPrefetchNow()) {
                _status.value = TranslationStatus.Done(result.bubbles.size, fromCache = false, pageIndex = pageIndex)
            }
            paceForBackgroundEco()
            if (ranLlm) {
                paceForPrefetchIfNeeded(isPrefetchNow)
            }
            result
        } catch (e: CancellationException) {
            if (memoryPressureAborted.compareAndSet(true, false)) {
                val mp = MemoryPressureException()
                if (!isPrefetchNow()) {
                    val (title, msg) = formatError(mp, resolvedProfile)
                    _status.value = TranslationStatus.Error(title, msg, resolvedProfile, pageIndex)
                }
                throw mp
            }
            if (!isPrefetchNow()) {
                _status.update { cur ->
                    if (cur is TranslationStatus.Done || cur is TranslationStatus.Error) cur else TranslationStatus.Idle
                }
            }
            throw e
        } catch (e: ModelNotInstalledException) {
            if (!isPrefetchNow()) emitMissingOrPartialModelStatus(e.profileId, pageIndex)
            throw e
        } catch (e: Throwable) {
            if (!isPrefetchNow()) {
                val (title, msg) = formatError(e, resolvedProfile)
                _status.value = TranslationStatus.Error(title, msg, resolvedProfile, pageIndex)
            }
            throw e
        } finally {
            if (inFlightPageIndex == pageIndex) {
                inFlightPageIndex = -1
                inFlightStatus = null
            }
            _prefetch.update {
                if (it.prefetchingPage == pageIndex) it.copy(prefetchingPage = null, prefetchStage = "") else it
            }
            if (warmEngine != null && !lifecycleGuard.hasActiveWorker) {
                if (lifecycleGuard.isAppInBackground) {
                    lifecycleGuard.onAppBackground(urgent = false)
                } else {
                    val delayMs = readerUnload.postWorkUnloadDelayMs(hasActiveWorker = false)
                    if (delayMs != null) scheduleIdleUnload(delayMs)
                }
            }
        }
    }

    /**
     * Pass 1 of 2-pass chapter worker / Reader pre-OCR batch:
     * - JA: runs ONE ComicDetector -> close -> ONE Manga-OCR session across the chunk.
     * - EN/KO/ZH: runs direct ML Kit directly without loading the 95 MB CPU ComicDetector.
     * Preserves any warm LLM when [canCoexistOcrAndLlm] allows (trimming transient KV caches only);
     * unloads warm LLM only on tight-RAM devices.
     */
    suspend fun ocrBatch(
        pages: List<BurstPage>,
        language: String,
        loadCached: suspend (Int) -> TranslatedPage?,
        save: suspend (Int, TranslatedPage) -> Unit,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        if (pages.isEmpty()) return@withContext
        val lang = language.lowercase().substringBefore('-')
        if (lang == "ru") return@withContext
        if (memoryPressureAborted.compareAndSet(true, false)) throw MemoryPressureException()
        Stages.burstOcr(
            items = pages,
            language = lang,
            loadCached = { loadCached(it.index) },
            beforeOcr = {
                if (canCoexistOcrAndLlm()) {
                    warmEngine?.trimTransientMemory()
                } else {
                    unloadWarmLocked()
                }
            },
            open = {
                val detector = if (lang == "ja") models.requireFiles("detector", autoDownload = true) else null
                val japanese = if (lang == "ja") models.requireFiles("mangaocr", autoDownload = true) else null
                OcrPage(app, detector, japanese, lang)
            },
            recognizeAll = { ocr, missing, onReady ->
                ocr.scanBurst(
                    files = missing.map { it.file },
                    onPageReady = { pos, page -> onReady(missing[pos], page) },
                    onProgress = onProgress
                )
            },
            save = { item, page -> save(item.index, page) }
        )
    }

    /** Short human-readable label for notifications (e.g. "TranslateGemma4 Sub", "PLaMo-3", "Hy-MT3", "ML Kit"). */
    fun translatorLabel(profile: String): String = formatTranslatorLabel(profile)

    /**
     * Pass 2 of 2-pass chapter worker: translate already-OCR'd page indices in ONE warm LLM session.
     * Never silently downloads multi-GB models inside the shared gate, yields to foreground Reader
     * between pages, and leaves warm engine lifecycle to [runAsBackgroundWorker].
     */
    suspend fun translateCachedPages(
        pageIndices: List<Int>,
        language: String,
        profile: String,
        contextForPage: suspend (Int) -> TranslationContext,
        loadCached: suspend (Int) -> TranslatedPage?,
        save: suspend (Int, TranslatedPage) -> Unit,
        onPageDone: suspend (Int, TranslatedPage) -> Unit,
        onProgress: ((WorkerTranslationUpdate) -> Unit)? = null
    ) = withContext(Dispatchers.IO) {
        if (pageIndices.isEmpty()) return@withContext
        val lang = language.lowercase().substringBefore('-')
        val resolvedProfile = normalizeProfile(profile)
        if (lang == "ru") return@withContext
        ensureTranslatorReadyForWorker(resolvedProfile)
        cancelIdleUnload()
        if (resolvedProfile == "fast") {
            var client: Translator? = null
            try {
                for ((pos, idx) in pageIndices.withIndex()) {
                    if (memoryPressureAborted.compareAndSet(true, false)) throw MemoryPressureException()
                    Stages.yieldToForegroundIfWaiting()
                    val peek = loadCached(idx)?.takeIf { it.language == lang }
                    if (peek != null && peek.profile != resolvedProfile && hasTranslatableBubbles(peek.bubbles) && client == null) {
                        if (warmEngine != null) Stages.exclusive { unloadWarmLocked() }
                        onProgress?.invoke(
                            WorkerTranslationUpdate(
                                pageIndex = idx,
                                phase = EnginePhase.LOADING_MODEL,
                                modelName = "ML Kit",
                                backendLabel = "ML Kit"
                            )
                        )
                        val options = TranslatorOptions.Builder()
                            .setSourceLanguage(requireNotNull(TranslateLanguage.fromLanguageTag(lang)))
                            .setTargetLanguage(TranslateLanguage.RUSSIAN)
                            .build()
                        client = Translation.getClient(options).also { created ->
                            try {
                                created.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                            } catch (t: Throwable) {
                                runCatching { created.close() }
                                throw t
                            }
                        }
                    }
                    var ranMlKit = false
                    val result = Stages.translateCached(
                        language = lang,
                        profile = resolvedProfile,
                        loadCached = { loadCached(idx) },
                        translate = { page ->
                            if (!hasTranslatableBubbles(page.bubbles)) {
                                passThroughNonTranslatable(page.bubbles)
                            } else {
                                ranMlKit = true
                                onProgress?.invoke(
                                    WorkerTranslationUpdate(
                                        pageIndex = idx,
                                        phase = EnginePhase.GENERATING,
                                        modelName = "ML Kit",
                                        backendLabel = "ML Kit",
                                        bubbleDone = 0,
                                        bubbleTotal = page.bubbles.size
                                    )
                                )
                                val activeClient = client
                                if (activeClient != null) {
                                    translatePageWithMlKit(activeClient, page)
                                } else {
                                    translateFast(page)
                                }
                            }
                        },
                        save = { save(idx, it) }
                    )
                    if (result != null) {
                        onPageDone(idx, result)
                        if (ranMlKit && pos < pageIndices.lastIndex) paceForBackgroundEco()
                    }
                }
            } finally {
                runCatching { client?.close() }
            }
        } else {
            for ((pos, idx) in pageIndices.withIndex()) {
                if (memoryPressureAborted.compareAndSet(true, false)) throw MemoryPressureException()
                Stages.yieldToForegroundIfWaiting()
                var ranLlm = false
                val result = Stages.translateCached(
                    language = lang,
                    profile = resolvedProfile,
                    loadCached = { loadCached(idx) },
                    translate = { page ->
                        if (!hasTranslatableBubbles(page.bubbles)) {
                            passThroughNonTranslatable(page.bubbles)
                        } else {
                            ranLlm = true
                            val ctx = contextForPage(idx)
                            translateWithLlmLocked(
                                page = page,
                                profile = resolvedProfile,
                                context = ctx,
                                pageIndex = -1,
                                isPrefetchNow = { true },
                                autoDownload = false,
                                workerPageIndex = idx,
                                onWorkerProgress = onProgress
                            )
                        }
                    },
                    save = { save(idx, it) }
                )
                if (result != null) {
                    onPageDone(idx, result)
                    if (ranLlm && pos < pageIndices.lastIndex) {
                        paceForBackgroundEco()
                        paceForPrefetchIfNeeded { true }
                    }
                }
            }
        }
    }

    /** Fail fast with an actionable message if the chosen translator model isn't downloaded yet. */
    fun ensureTranslatorReadyForWorker(profile: String) {
        val resolved = normalizeProfile(profile)
        if (resolved == "fast") return
        if (models.isInstalled(resolved)) return
        val spec = manifest.getValue(resolved).spec
        val state = models.states.value[resolved]
        if (state?.running == true) {
            throw IllegalStateException("Дождись загрузки модели «${spec.name}» во вкладке «Офлайн»")
        }
        throw IllegalStateException("Модель «${spec.name}» не скачана — загрузи её во вкладке «Офлайн»")
    }

    private suspend fun translateBubblesLocked(
        page: TranslatedPage,
        profile: String,
        context: TranslationContext,
        pageIndex: Int,
        isPrefetch: Boolean = false,
        isPrefetchNow: () -> Boolean = { isPrefetch },
        autoDownload: Boolean,
        startedAtMs: Long = System.currentTimeMillis()
    ): List<SpeechBubble> {
        if (page.language.equals("ru", ignoreCase = true) || !hasTranslatableBubbles(page.bubbles)) {
            return passThroughNonTranslatable(page.bubbles)
        }
        return when (profile) {
            "fast" -> {
                if (warmEngine != null) unloadWarmLocked()
                if (pageIndex >= 0) {
                    reportReaderStage(
                        pageIndex, isPrefetchNow,
                        TranslationStatus.Translating(
                            modelName = "ML Kit",
                            backendLabel = "ML Kit",
                            bubbleCount = page.bubbles.size,
                            pageIndex = pageIndex,
                            startedAtMs = startedAtMs,
                            isPrefetch = false
                        ),
                        "перевод…"
                    )
                }
                translateFast(page)
            }
            else -> translateWithLlmLocked(page, profile, context, pageIndex, isPrefetchNow, autoDownload, startedAtMs)
        }
    }

    private suspend fun translateWithLlmLocked(
        page: TranslatedPage,
        profile: String,
        context: TranslationContext,
        pageIndex: Int,
        isPrefetch: Boolean,
        autoDownload: Boolean
    ): List<SpeechBubble> = translateWithLlmLocked(
        page = page,
        profile = profile,
        context = context,
        pageIndex = pageIndex,
        isPrefetchNow = { isPrefetch },
        autoDownload = autoDownload
    )

    private suspend fun translateWithLlmLocked(
        page: TranslatedPage,
        profile: String,
        context: TranslationContext,
        pageIndex: Int,
        isPrefetchNow: () -> Boolean,
        autoDownload: Boolean,
        startedAtMs: Long = System.currentTimeMillis(),
        workerPageIndex: Int = -1,
        onWorkerProgress: ((WorkerTranslationUpdate) -> Unit)? = null
    ): List<SpeechBubble> {
        if (page.language.equals("ru", ignoreCase = true) || !hasTranslatableBubbles(page.bubbles)) {
            return passThroughNonTranslatable(page.bubbles)
        }
        if (memoryPressureAborted.compareAndSet(true, false)) throw MemoryPressureException()
        val (engine, spec) = ensureWarmEngine(
            profile = profile,
            pageIndex = if (isPrefetchNow()) -1 else pageIndex,
            autoDownload = autoDownload,
            onWorkerLoad = onWorkerProgress?.let { cb ->
                { modelName, backendLabel ->
                    cb(
                        WorkerTranslationUpdate(
                            pageIndex = workerPageIndex,
                            phase = EnginePhase.LOADING_MODEL,
                            modelName = modelName,
                            backendLabel = backendLabel,
                            bubbleDone = 0,
                            bubbleTotal = page.bubbles.size,
                            tokens = 0
                        )
                    )
                }
            }
        )
        val backendStr = shortBackend(engine.activeBackend, spec)
        if (pageIndex >= 0) {
            reportReaderStage(
                pageIndex, isPrefetchNow,
                TranslationStatus.Translating(
                    modelName = spec.name,
                    backendLabel = backendStr,
                    bubbleCount = page.bubbles.size,
                    generatedTokens = 0,
                    pageIndex = pageIndex,
                    startedAtMs = startedAtMs,
                    isPrefetch = false
                ),
                "перевод…"
            )
        }
        val progressListener: EngineProgressListener? = if (pageIndex >= 0 || onWorkerProgress != null) {
            { phase, tokens ->
                if (pageIndex >= 0) {
                    val phaseText = when (phase) {
                        EnginePhase.LOADING_MODEL -> "Загружаю"
                        EnginePhase.PREPARING_PREFIX -> "Готовлю контекст"
                        EnginePhase.PREFILLING -> "Анализирую реплики"
                        EnginePhase.GENERATING -> "Перевожу"
                    }
                    val compact = when {
                        tokens > 0 -> "$tokens ток."
                        phase == EnginePhase.LOADING_MODEL -> "модель…"
                        phase == EnginePhase.PREFILLING -> "анализ…"
                        else -> "перевод…"
                    }
                    reportReaderStage(
                        pageIndex, isPrefetchNow,
                        TranslationStatus.Translating(
                            modelName = spec.name,
                            backendLabel = backendStr,
                            bubbleCount = page.bubbles.size,
                            generatedTokens = tokens,
                            pageIndex = pageIndex,
                            phaseLabel = phaseText,
                            startedAtMs = startedAtMs,
                            isPrefetch = false
                        ),
                        compact
                    )
                }
                onWorkerProgress?.invoke(
                    WorkerTranslationUpdate(
                        pageIndex = workerPageIndex,
                        phase = phase,
                        modelName = spec.name,
                        backendLabel = backendStr,
                        bubbleDone = 0,
                        bubbleTotal = page.bubbles.size,
                        tokens = tokens
                    )
                )
            }
        } else null
        val completed = AtomicBoolean(false)
        return coroutineScope {
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!completed.get()) engine.cancel()
                }
            }
            try {
                runInterruptible {
                    val initialPrefetch = isPrefetchNow()
                    activeLlmIsPrefetch = initialPrefetch
                    applyGpuPacing(engine, isPrefetch = initialPrefetch)
                    if (isPerBubbleModelFamily(spec.family)) {
                        val staticPrefix = if (spec.family == ModelFamily.PLAMO3) {
                            Batch.PLAMO3_PREFIX
                        } else {
                            Batch.buildGemma4SubPrefix(page.language, context)
                        }
                        engine.preparePrefix(staticPrefix, onProgress = progressListener)
                        var totalPrefillMs = 0L
                        var totalDecodeMs = 0L
                        var totalPromptTokens = 0
                        var totalOutputTokens = 0
                        var anyPrefixReused = false
                        var currentBubbleIdx = 0
                        val bubbleCount = page.bubbles.size
                        val perBubbleProgress: EngineProgressListener? = if (pageIndex >= 0 || onWorkerProgress != null) {
                            { phase, tokens ->
                                if (pageIndex >= 0) {
                                    val pos = "${currentBubbleIdx + 1}/$bubbleCount"
                                    val phaseText = when (phase) {
                                        EnginePhase.LOADING_MODEL -> "Загружаю"
                                        EnginePhase.PREPARING_PREFIX -> "Готовлю контекст"
                                        EnginePhase.PREFILLING -> "Анализирую $pos"
                                        EnginePhase.GENERATING -> "Перевожу $pos"
                                    }
                                    reportReaderStage(
                                        pageIndex, isPrefetchNow,
                                        TranslationStatus.Translating(
                                            modelName = spec.name,
                                            backendLabel = backendStr,
                                            bubbleCount = bubbleCount,
                                            generatedTokens = totalOutputTokens + tokens,
                                            pageIndex = pageIndex,
                                            phaseLabel = phaseText,
                                            startedAtMs = startedAtMs,
                                            isPrefetch = false
                                        ),
                                        pos
                                    )
                                }
                                onWorkerProgress?.invoke(
                                    WorkerTranslationUpdate(
                                        pageIndex = workerPageIndex,
                                        phase = phase,
                                        modelName = spec.name,
                                        backendLabel = backendStr,
                                        bubbleDone = currentBubbleIdx,
                                        bubbleTotal = bubbleCount,
                                        tokens = totalOutputTokens + tokens
                                    )
                                )
                            }
                        } else null
                        val onBubbleStart: (Int, Int) -> Unit = { idx, total ->
                            currentBubbleIdx = idx
                            val startedAsPrefetch = isPrefetchNow()
                            activeLlmIsPrefetch = startedAsPrefetch
                            val pacing = applyGpuPacing(engine, isPrefetch = startedAsPrefetch)
                            if (idx > 0 && pacing.interBubblePauseMs > 0L) {
                                pauseBetweenBubblesInterruptibly(
                                    pauseMs = pacing.interBubblePauseMs,
                                    startedAsPrefetch = startedAsPrefetch,
                                    isPrefetchNow = isPrefetchNow
                                )
                                val afterPrefetch = isPrefetchNow()
                                activeLlmIsPrefetch = afterPrefetch
                                applyGpuPacing(engine, isPrefetch = afterPrefetch)
                            }
                            if (pageIndex >= 0) {
                                val pos = "${idx + 1}/$total"
                                reportReaderStage(
                                    pageIndex, isPrefetchNow,
                                    TranslationStatus.Translating(
                                        modelName = spec.name,
                                        backendLabel = backendStr,
                                        bubbleCount = total,
                                        generatedTokens = totalOutputTokens,
                                        pageIndex = pageIndex,
                                        phaseLabel = "Перевожу $pos",
                                        startedAtMs = startedAtMs,
                                        isPrefetch = false
                                    ),
                                    pos
                                )
                            }
                            onWorkerProgress?.invoke(
                                WorkerTranslationUpdate(
                                    pageIndex = workerPageIndex,
                                    phase = EnginePhase.PREFILLING,
                                    modelName = spec.name,
                                    backendLabel = backendStr,
                                    bubbleDone = idx,
                                    bubbleTotal = total,
                                    tokens = totalOutputTokens
                                )
                            )
                        }
                        val runBubble: (String, SamplingConfig) -> String = { dynamicPrompt, sampling ->
                            val genPrefetch = isPrefetchNow()
                            activeLlmIsPrefetch = genPrefetch
                            applyGpuPacing(engine, isPrefetch = genPrefetch)
                            val result = engine.generate(
                                dynamicPrompt = dynamicPrompt,
                                grammar = null,
                                jsonSchema = null,
                                sampling = sampling,
                                onProgress = perBubbleProgress
                            )
                            totalPrefillMs += result.stats.prefillMs
                            totalDecodeMs += result.stats.decodeMs
                            totalPromptTokens += result.stats.promptTokens
                            totalOutputTokens += result.stats.outputTokens
                            if (result.stats.prefixReused) anyPrefixReused = true
                            result.text
                        }
                        val translated = if (spec.family == ModelFamily.PLAMO3) {
                            Batch.translatePlamo3(
                                language = page.language,
                                bubbles = page.bubbles,
                                previousLines = context.previousLines,
                                onBubbleStart = onBubbleStart,
                                generate = runBubble
                            )
                        } else {
                            Batch.translateGemma4Sub(
                                bubbles = page.bubbles,
                                previousLines = context.previousLines,
                                onBubbleStart = onBubbleStart,
                                generate = runBubble
                            )
                        }
                        _lastStats.value = GenerationStats(
                            backend = engine.activeBackend,
                            prefillMs = totalPrefillMs,
                            decodeMs = totalDecodeMs,
                            promptTokens = totalPromptTokens,
                            outputTokens = totalOutputTokens,
                            prefixReused = anyPrefixReused
                        )
                        translated
                    } else {
                        fun runPass(lines: List<SpeechBubble>, isRetry: Boolean): String {
                            val plan = Batch.plan(
                                family = spec.family,
                                language = page.language,
                                bubbles = lines,
                                context = context,
                                isLiteRt = spec.isLiteRt,
                                repeatPenaltyBoost = if (isRetry) 0.12f else 0f,
                                tempBoost = if (isRetry) 0.10f else 0f,
                                presencePenaltyBoost = if (isRetry) 0.25f else 0f,
                                frequencyPenaltyBoost = if (isRetry) 0.15f else 0f,
                                seed = if (isRetry) 1337 else 0
                            )
                            if (!isRetry) {
                                engine.preparePrefix(plan.prefix, onProgress = progressListener)
                            }
                            val genPrefetch = isPrefetchNow()
                            activeLlmIsPrefetch = genPrefetch
                            applyGpuPacing(engine, isPrefetch = genPrefetch)
                            val result = engine.generate(
                                dynamicPrompt = plan.dynamic,
                                grammar = if (spec.isLiteRt) null else plan.grammar,
                                jsonSchema = if (spec.isLiteRt) plan.jsonSchema else null,
                                sampling = plan.sampling,
                                onProgress = progressListener
                            )
                            _lastStats.value = result.stats
                            return result.text
                        }
                        Batch.translate(
                            bubbles = page.bubbles,
                            retryGenerate = { badLines -> runPass(badLines, isRetry = true) },
                            generate = { lines -> runPass(lines, isRetry = false) }
                        )
                    }
                }.also { completed.set(true) }
            } catch (e: CancellationException) {
                if (memoryPressureAborted.compareAndSet(true, false)) {
                    throw MemoryPressureException()
                }
                throw e
            } finally {
                activeLlmIsPrefetch = false
                if (powerMode == PowerMode.FOREGROUND) {
                    engine.setGpuTokenDelayMs(0)
                }
                watcher.cancel()
            }
        }
    }

    private suspend fun translateBurstFast(
        pages: List<BurstPage>,
        lang: String,
        profile: String,
        focusPage: Int,
        loadCached: suspend (Int) -> TranslatedPage?,
        save: suspend (Int, TranslatedPage) -> Unit,
        onPageDone: (suspend (Int, TranslatedPage) -> Unit)?
    ) {
        var client: Translator? = null
        try {
            for (item in pages) {
                val isPrefetch = item.index != focusPage
                val peek = loadCached(item.index)?.takeIf { it.language == lang }
                if (peek != null && peek.profile != profile && hasTranslatableBubbles(peek.bubbles) && client == null) {
                    if (warmEngine != null) Stages.exclusive { unloadWarmLocked() }
                    val options = TranslatorOptions.Builder()
                        .setSourceLanguage(requireNotNull(TranslateLanguage.fromLanguageTag(lang)))
                        .setTargetLanguage(TranslateLanguage.RUSSIAN)
                        .build()
                    _status.value = TranslationStatus.LoadingModel("ML Kit", "Google", focusPage)
                    client = Translation.getClient(options).also { created ->
                        try {
                            created.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                        } catch (t: Throwable) {
                            runCatching { created.close() }
                            throw t
                        }
                    }
                }
                val result = Stages.translateCached(
                    language = lang,
                    profile = profile,
                    loadCached = { loadCached(item.index) },
                    translate = { page ->
                        if (!hasTranslatableBubbles(page.bubbles)) {
                            passThroughNonTranslatable(page.bubbles)
                        } else {
                            if (!isPrefetch) {
                                _status.value = TranslationStatus.Translating(
                                    modelName = "ML Kit",
                                    backendLabel = "Google",
                                    bubbleCount = page.bubbles.size,
                                    pageIndex = item.index
                                )
                            }
                            val activeClient = client
                            if (activeClient != null) {
                                translatePageWithMlKit(activeClient, page)
                            } else {
                                translateFast(page)
                            }
                        }
                    },
                    save = { save(item.index, it) }
                )
                if (result != null) {
                    if (!isPrefetch) {
                        _status.value = TranslationStatus.Done(result.bubbles.size, fromCache = false, pageIndex = item.index)
                    }
                    onPageDone?.invoke(item.index, result)
                }
            }
        } finally {
            runCatching { client?.close() }
        }
    }

    private suspend fun translateFast(page: TranslatedPage): List<SpeechBubble> {
        if (!hasTranslatableBubbles(page.bubbles)) return passThroughNonTranslatable(page.bubbles)
        val options = TranslatorOptions.Builder()
            .setSourceLanguage(requireNotNull(TranslateLanguage.fromLanguageTag(page.language)))
            .setTargetLanguage(TranslateLanguage.RUSSIAN)
            .build()
        return Translation.getClient(options).use { translator ->
            translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            translatePageWithMlKit(translator, page)
        }
    }

    private suspend fun translatePageWithMlKit(
        translator: Translator,
        page: TranslatedPage
    ): List<SpeechBubble> = page.bubbles.map { bubble ->
        if (!isTranslatableBubbleText(bubble.original)) {
            return@map bubble.copy(ru = bubble.original.trim())
        }
        val ru = translator.translate(bubble.original).await().trim()
        check(ru.isNotEmpty()) { "ML Kit вернул пустой перевод" }
        bubble.copy(ru = ru)
    }

    companion object {
        private const val TAG = "KomaTranslator"
        private const val DEFAULT_CTX = 2048
        private const val IDLE_UNLOAD_MS = 90_000L
        private const val READER_CLOSED_UNLOAD_MS = 0L
    }
}
