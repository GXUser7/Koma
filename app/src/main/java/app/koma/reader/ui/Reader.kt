@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.koma.reader.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.animateIntAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.koma.reader.*
import app.koma.reader.R
import app.koma.reader.core.*
import app.koma.reader.storage.*
import kotlinx.coroutines.*

import android.Manifest
import android.graphics.BitmapFactory
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.pager.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextAlign
import app.koma.reader.ml.*
import app.koma.reader.sources.VerificationRequired
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import me.saket.telephoto.ExperimentalTelephotoApi
import me.saket.telephoto.zoomable.*
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.spatial.CoordinateSpace
import me.saket.telephoto.zoomable.spatial.isSpecified

private var readerNotifAutoPrompted = false

@Composable
internal fun ReaderOverlay(
    visible: Boolean,
    edge: FocusDockSide,
    modifier: Modifier = Modifier,
    enterDelayMs: Int = 0,
    content: @Composable () -> Unit
) {
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val bars = WindowInsets.systemBars
    // Include the gap around the floating card and its shadow in the travel distance.
    val margin = with(density) { 20.dp.roundToPx() }
    val offset: (IntSize) -> IntOffset = { size ->
        when (edge) {
            FocusDockSide.LEFT -> IntOffset(-size.width - bars.getLeft(density, direction) - margin, 0)
            FocusDockSide.RIGHT -> IntOffset(size.width + bars.getRight(density, direction) + margin, 0)
            FocusDockSide.TOP -> IntOffset(0, -size.height - bars.getTop(density) - margin)
            else -> IntOffset(0, size.height + bars.getBottom(density) + margin)
        }
    }
    AnimatedVisibility(
        visible = visible,
        modifier = modifier,
        enter = slideIn(tween(durationMillis = 200, delayMillis = enterDelayMs), offset),
        exit = slideOut(tween(durationMillis = 160, easing = FastOutLinearInEasing), offset)
    ) { content() }
}

@Composable
fun Reader(book: Reading) {
    val model = vm
    val ops = actions.current
    val context = LocalContext.current
    val chapter = book.item.chapter
    val translator = model.storage.translator
    val manager = translator.models

    var pages by remember { mutableStateOf(model.cachedReaderPages(chapter.key).orEmpty()) }
    var failed by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var hud by rememberSaveable { mutableStateOf(true) }
    var lang by rememberSaveable { mutableStateOf(chapter.language.lowercase().substringBefore('-')) }
    var translated by rememberSaveable { mutableStateOf(book.ru && lang != "ru") }
    var page by rememberSaveable { mutableIntStateOf(book.item.page) }
    var mode by rememberSaveable { mutableIntStateOf(model.settings.value.mode) }
    var showSheet by remember { mutableStateOf(false) }
    var showGlossary by remember { mutableStateOf(false) }

    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun requestNotificationsIfNeeded(explicit: Boolean) {
        if (Build.VERSION.SDK_INT >= 33 && !context.hasNotificationPermission()) {
            if (explicit || !readerNotifAutoPrompted) {
                readerNotifAutoPrompted = true
                notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    val prefs by model.settings.collectAsStateWithLifecycle()
    val activeProfile = normalizeProfile(prefs.profile)
    val modelStates by manager.states.collectAsStateWithLifecycle()
    val liveStatus by translator.status.collectAsStateWithLifecycle()
    val controllerError by model.readerError.collectAsStateWithLifecycle()
    val effectiveStatus = if (controllerError != null && liveStatus !is TranslationStatus.Error) {
        controllerError!!
    } else {
        liveStatus
    }
    val prefetchState by translator.prefetch.collectAsStateWithLifecycle()
    val chapterTranslations by remember(chapter.key) {
        model.dao.observeChapterTranslations(chapter.key)
    }.collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()

    val cachedCount = remember(chapterTranslations, lang, activeProfile) {
        chapterTranslations.count { it.data.language == lang && it.data.profile == activeProfile }
    }
    val selectedModelState = if (activeProfile == "fast") ModelState(installed = true) else modelStates[activeProfile]
    val selectedInstalled = activeProfile == "fast" || selectedModelState?.installed == true

    LaunchedEffect(Unit) { manager.refresh() }

    // Track Reader open/close cleanly: ignore Activity recreation on rotation/theme change,
    // and let Option B background handoff finish when Activity is destroyed in background.
    DisposableEffect(Unit) {
        translator.onReaderOpened()
        onDispose {
            val changing = context.findActivity()?.isChangingConfigurations == true
            if (!changing) {
                model.onReaderDisposed()
            }
        }
    }

    LaunchedEffect(attempt) {
        if (attempt == 0 && pages.isNotEmpty()) {
            page = page.coerceIn(pages.indices)
            return@LaunchedEffect
        }
        failed = null
        try {
            val result = model.storage.pages(chapter)
            page = page.coerceIn(result.indices)
            pages = result
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            failed = e.message ?: "Ошибка открытия главы"
            if (e is VerificationRequired) model.challenge.value = Challenge(e.url) { attempt++ }
        }
    }

    // Derive cached translation synchronously from observed chapterTranslations so swiping to a
    // prefetched page renders on frame 0 with ZERO SQLite roundtrip flicker!
    val translationsByPage = remember(chapterTranslations) {
        chapterTranslations.associateBy({ it.page }, { it.data })
    }
    val cached = translationsByPage[page]
    val ru = translated && lang != "ru"
    val currentPageReady = cached?.let { it.language == lang && it.profile == activeProfile } == true

    // Automatically start translation ONLY when a downloading model transitions false -> true!
    var wasInstalled by remember(activeProfile) { mutableStateOf(selectedInstalled) }
    LaunchedEffect(selectedInstalled, activeProfile) {
        if (!wasInstalled && selectedInstalled && ru && pages.isNotEmpty() && page in pages.indices) {
            model.requestReaderTranslation(
                chapter = chapter,
                pages = pages,
                visiblePage = page,
                language = lang,
                profile = activeProfile,
                enabled = true,
                forceImmediate = true
            )
        }
        wasInstalled = selectedInstalled
    }

    LaunchedEffect(ru) {
        if (ru) requestNotificationsIfNeeded(explicit = false)
    }

    // Application-scoped priority demand scheduler:
    // - Always translates visible page N FIRST, then prefetches N+1, N+2 in background.
    // - Swiping onto an already-prefetching page promotes it in-place with ZERO cancellation.
    // - Swiping 1 page away lets the neighbor page finish cleanly ("Завершаю стр. P+1 → дальше эта…").
    // - Jumping 2+ pages away or switching model/language aborts ONLY Reader's old page immediately.
    LaunchedEffect(pages, page, ru, lang, activeProfile) {
        model.requestReaderTranslation(
            chapter = chapter,
            pages = pages,
            visiblePage = page,
            language = lang,
            profile = activeProfile,
            enabled = ru,
            forceImmediate = false
        )
    }

    val inFlightForChapter = prefetchState.inFlightPage?.takeIf { prefetchState.chapterKey == chapter.key }
    val finishingNeighborPage = if (
        ru && !currentPageReady &&
        inFlightForChapter != null &&
        abs(page - inFlightForChapter) == 1
    ) inFlightForChapter else null
    val inFlightCurrentPage = if (ru && !currentPageReady && inFlightForChapter == page) page else null

    val isCurrentBusy = ru && !currentPageReady && (
        finishingNeighborPage != null ||
            inFlightCurrentPage != null ||
            liveStatus is TranslationStatus.LoadingModel ||
            liveStatus is TranslationStatus.DetectingText ||
            liveStatus is TranslationStatus.RecognizingOcr ||
            (liveStatus is TranslationStatus.Translating && !(liveStatus as TranslationStatus.Translating).isPrefetch)
        )

    Box(Modifier.fillMaxSize().background(Color(0xff090a0e))) {
        if (pages.isEmpty()) {
            if (failed == null) LoadingIndicator(Modifier.align(Alignment.Center))
            else Box(Modifier.align(Alignment.Center).padding(16.dp)) { Notice(failed!!) { attempt++ } }
        }
        val hasPages = pages.isNotEmpty()
        val pager = rememberPagerState(page) { pages.size }
        val stream = rememberLazyListState(page)
        val webtoon = mode == 1
        val focus = mode == 3
        var focusStartAtLast by remember { mutableStateOf(false) }
        val current by remember(pager, stream, webtoon) {
            derivedStateOf {
                if (webtoon) stream.firstVisibleItemIndex else pager.currentPage
            }
        }
        LaunchedEffect(hasPages, mode) {
            if (hasPages && !focus) {
                if (webtoon) stream.scrollToItem(page) else pager.scrollToPage(page)
                snapshotFlow { current }.collect { index ->
                    if (index in pages.indices && index != page) {
                        page = index
                        model.progress(book, index, pages.size)
                    }
                }
            }
        }
        if (hasPages) {
            val toggle = { hud = !hud }
            when {
                focus -> {
                    FocusScan(
                        chapter = chapter,
                        pages = pages,
                        index = page,
                        lang = lang,
                        translated = ru,
                        profile = activeProfile,
                        overlay = translationsByPage[page],
                        startAtLastBubble = focusStartAtLast,
                        onToggleHud = toggle,
                        onPrevPage = {
                            if (page > 0) {
                                focusStartAtLast = true
                                val next = page - 1
                                page = next
                                model.progress(book, next, pages.size)
                            }
                        },
                        onNextPage = {
                            if (page < pages.lastIndex) {
                                focusStartAtLast = false
                                val next = page + 1
                                page = next
                                model.progress(book, next, pages.size)
                            }
                        }
                    )
                }
                webtoon -> {
                    LazyColumn(Modifier.fillMaxSize(), state = stream) {
                        items(pages.size) { index ->
                            Scan(
                                chapter = chapter, pages = pages, index = index, lang = lang,
                                translated = ru, profile = activeProfile,
                                overlay = translationsByPage[index],
                                webtoon = true, tap = toggle
                            )
                        }
                    }
                }
                else -> {
                    HorizontalPager(pager, Modifier.fillMaxSize(), reverseLayout = mode == 0) { index ->
                        Scan(
                            chapter = chapter, pages = pages, index = index, lang = lang,
                            translated = ru, profile = activeProfile,
                            overlay = translationsByPage[index],
                            webtoon = false, tap = toggle
                        )
                    }
                }
            }
        }

        // Top HUD + Exception-Based Live Translation Status Card
        val topDensity = LocalDensity.current
        val bannerGapPx = remember(topDensity) { with(topDensity) { 8.dp.roundToPx() } }
        var topHudHeightPx by remember { mutableIntStateOf(0) }
        val bannerOffsetY by animateIntAsState(
            targetValue = if (hud) topHudHeightPx + bannerGapPx else 0,
            animationSpec = tween(durationMillis = if (hud) 200 else 160),
            label = "translationBannerOffsetY"
        )
        Box(
            Modifier.align(Alignment.TopCenter)
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp)
        ) {
            ReaderOverlay(
                visible = hud,
                edge = FocusDockSide.TOP
            ) {
                Surface(
                    modifier = Modifier.onSizeChanged { if (it.height > 0) topHudHeightPx = it.height },
                    shape = RoundedCornerShape(22.dp),
                    color = C.surfaceContainer.copy(.97f),
                    shadowElevation = 6.dp
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Square(R.drawable.ic_arrow_back, "Назад", action = ops.back)
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    book.manga.displayTitle(), Modifier.weight(1f, fill = false),
                                    style = MaterialTheme.typography.titleMedium,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                                Name(" · " + chapter.caption())
                            }
                            // Unmistakably clickable model & language selector pill-chip opening BottomSheet
                            Row(
                                Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(C.surfaceContainerHighest)
                                    .clickable { showSheet = true }
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Symbol(R.drawable.ic_tune, null, 14, C.primary)
                                Text(
                                    text = if (lang == "ru") "Язык · RU"
                                    else "${lang.uppercase()} → RU · ${shortProfileName(activeProfile)}",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = C.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Symbol(R.drawable.ic_arrow_drop_down, "Настройки перевода", 16, C.primary)
                            }
                        }
                        if (ru && hasPages && page in pages.indices) {
                            Box(Modifier.alpha(if (isCurrentBusy) 0.45f else 1f)) {
                                Square(R.drawable.ic_restart_alt, "Перевести заново") {
                                    if (!isCurrentBusy) {
                                        model.retranslateReaderPage(chapter, pages, page, lang, activeProfile)
                                    }
                                }
                            }
                        }
                        // Explicit, unmistakable Translation ON/OFF toggle
                        Square(
                            id = R.drawable.ic_translate,
                            text = "Перевод",
                            label = true,
                            primary = ru
                        ) {
                            if (lang == "ru") {
                                showSheet = true
                            } else {
                                translated = !translated
                                if (translated) requestNotificationsIfNeeded(explicit = true)
                                else model.stopReaderTranslation(closingReader = false)
                            }
                        }
                    }
                }
            }

            // Exception-Based Floating Status Card — ONLY visible while translating, finishing neighbor,
            // downloading, missing/incomplete model, or errored. Hidden once current page is ready!
            if (ru && !currentPageReady && hasPages) {
                Box(Modifier.fillMaxWidth().offset { IntOffset(0, bannerOffsetY) }) {
                    TranslationStatusBanner(
                        status = effectiveStatus,
                        activeProfile = activeProfile,
                        modelState = selectedModelState,
                        finishingNeighborPage = finishingNeighborPage,
                        inFlightCurrentPage = inFlightCurrentPage,
                        onJumpToCurrentNow = {
                            model.requestReaderTranslation(chapter, pages, page, lang, activeProfile, enabled = true, forceImmediate = true)
                        },
                        onDownload = {
                            requestNotificationsIfNeeded(explicit = true)
                            manager.download(activeProfile)
                        },
                        onCancelDownload = { manager.pause(activeProfile) },
                        onStopTranslation = {
                            model.stopReaderTranslation(closingReader = false)
                            translated = false
                        },
                        onRetry = {
                            model.requestReaderTranslation(chapter, pages, page, lang, activeProfile, enabled = true, forceImmediate = true)
                        },
                        onChooseModel = { showSheet = true }
                    )
                }
            }
        }

        // Subtle compact background-prefetch pill — ONLY shown when next page is genuinely executing inside Stages.gate
        val bgPrefetchPage = prefetchState.prefetchingPage?.takeIf {
            ru && currentPageReady && prefetchState.chapterKey == chapter.key
        }
        val bgPrefetchSuffix = prefetchState.prefetchStage.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
        ReaderOverlay(
            visible = !hud && bgPrefetchPage != null,
            edge = if (focus) FocusDockSide.TOP else FocusDockSide.BOTTOM,
            enterDelayMs = 90,
            modifier = if (focus) {
                Modifier.align(Alignment.TopCenter).statusBarsPadding().padding(top = 12.dp)
            } else {
                Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 12.dp)
            }
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = C.surfaceContainerHigh.copy(alpha = 0.92f),
                shadowElevation = 4.dp
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Symbol(R.drawable.ic_translate, null, 14, C.primary)
                    Meta("В фоне: стр. ${(bgPrefetchPage ?: 0) + 1}$bgPrefetchSuffix", 1)
                }
            }
        }

        // Bottom HUD (M3E Page Slider + Prefetch/Cache summary + Reading Modes)
        ReaderOverlay(
            hud && hasPages,
            FocusDockSide.BOTTOM,
            Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp)
        ) {
            Surface(shape = RoundedCornerShape(24.dp), color = C.surfaceContainer.copy(.97f), shadowElevation = 6.dp) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    val footerMeta = when {
                        !ru -> null
                        bgPrefetchPage != null -> "В фоне стр. ${bgPrefetchPage + 1}$bgPrefetchSuffix"
                        cachedCount > 0 -> "Готово $cachedCount"
                        else -> null
                    }
                    PageSlider(page, pages.size, footerMeta) { index ->
                        focusStartAtLast = false
                        if (focus) {
                            if (index in pages.indices) {
                                page = index
                                model.progress(book, index, pages.size)
                            }
                        } else {
                            scope.launch { if (webtoon) stream.scrollToItem(index) else pager.scrollToPage(index) }
                        }
                    }
                    Spacer(Modifier.height(5.dp))
                    Connected(listOf("Манга ←", "Вебтун ↓", "Полотно", "Фокус"), setOf(mode.coerceIn(0, 3))) { index ->
                        focusStartAtLast = false
                        mode = index
                        model.configure { it.copy(mode = index) }
                    }
                }
            }
        }
    }

    if (showSheet) {
        ReaderTranslationSheet(
            chapter = chapter,
            totalPages = pages.size,
            cachedPages = cachedCount,
            lang = lang,
            translated = translated,
            activeProfile = activeProfile,
            modelStates = modelStates,
            onDismiss = { showSheet = false },
            onToggleTranslated = { on ->
                translated = on && lang != "ru"
                if (translated) requestNotificationsIfNeeded(explicit = true)
                else model.stopReaderTranslation(closingReader = false)
            },
            onSelectLang = { code ->
                lang = code
                if (code == "ru") {
                    translated = false
                    model.stopReaderTranslation(closingReader = false)
                }
            },
            onSelectProfile = { id ->
                model.configure { it.copy(profile = id) }
                if (lang != "ru") translated = true
            },
            onDownloadModel = { id ->
                requestNotificationsIfNeeded(explicit = true)
                manager.download(id)
            },
            onPauseDownload = { id -> manager.pause(id) },
            onRetranslatePage = {
                showSheet = false
                if (pages.isNotEmpty() && page in pages.indices) {
                    translated = true
                    model.retranslateReaderPage(chapter, pages, page, lang, activeProfile)
                }
            },
            onPretranslateChapter = {
                showSheet = false
                requestNotificationsIfNeeded(explicit = true)
                model.action {
                    model.storage.enqueue(chapter, translate = true, now = true, languageOverride = lang)
                    model.message("Предперевод главы поставлен в очередь")
                }
            },
            onOpenGlossary = {
                showSheet = false
                showGlossary = true
            }
        )
    }

    if (showGlossary) {
        GlossaryDialog(book.manga.key, book.manga.displayTitle()) { showGlossary = false }
    }
}

@Composable
private fun TranslationStatusBanner(
    status: TranslationStatus,
    activeProfile: String,
    modelState: ModelState?,
    finishingNeighborPage: Int?,
    inFlightCurrentPage: Int?,
    onJumpToCurrentNow: () -> Unit,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onStopTranslation: () -> Unit,
    onRetry: () -> Unit,
    onChooseModel: () -> Unit
) {
    val spec = modelSpecOrNull(activeProfile)

    // Case 1: Chosen model is actively downloading -> live % progress bar
    if (modelState?.running == true && spec != null) {
        val frac = (modelState.downloaded.toFloat() / spec.bytes).coerceIn(0f, 1f)
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = C.surfaceContainerHigh,
            shadowElevation = 6.dp
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Name("Скачиваю ${spec.name} · ${(frac * 100).toInt()}%", 1)
                        Meta("${bytes(modelState.downloaded)} / ${bytes(spec.bytes)} · Перевод начнётся сразу после загрузки", 1)
                    }
                    Square(R.drawable.ic_close, "Отмена", action = onCancelDownload)
                }
                LinearWavyProgressIndicator({ frac }, Modifier.fillMaxWidth())
            }
        }
        return
    }

    // Case 2a: Chosen model is partially downloaded (.part file on disk, paused/interrupted!)
    val incomplete = status as? TranslationStatus.ModelIncomplete
        ?: if (activeProfile != "fast" && modelState != null && !modelState.installed && modelState.downloaded > 0L && spec != null) {
            val pct = ((modelState.downloaded * 100L) / spec.bytes.coerceAtLeast(1L)).toInt().coerceIn(1, 99)
            TranslationStatus.ModelIncomplete(activeProfile, spec.name, pct, modelState.downloaded, spec.bytes, 0)
        } else null
    if (incomplete != null) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = C.surfaceContainerHigh,
            shadowElevation = 6.dp
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Name("${incomplete.modelName} недокачана (${incomplete.percent}%)", 1)
                Meta("${bytes(incomplete.downloadedBytes)} / ${bytes(incomplete.totalBytes)} · Докачай остаток или выбери другую модель.", 2)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Square(R.drawable.ic_download, "Докачать", label = true, primary = true, action = onDownload)
                    Square(R.drawable.ic_tune, "Выбрать другую", label = true, action = onChooseModel)
                }
            }
        }
        return
    }

    // Case 2b: Chosen model is NOT downloaded at all
    val missing = status as? TranslationStatus.ModelMissing
        ?: if (activeProfile != "fast" && modelState?.installed != true && spec != null) {
            TranslationStatus.ModelMissing(activeProfile, spec.name, spec.bytes, 0)
        } else null
    if (missing != null) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = C.surfaceContainerHigh,
            shadowElevation = 6.dp
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Name("Модель ${missing.modelName} не скачана", 1)
                Meta("Размер ${bytes(missing.sizeBytes)} · Скачай её или переключись на установленную модель.", 2)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Square(R.drawable.ic_download, "Скачать", label = true, primary = true, action = onDownload)
                    Square(R.drawable.ic_tune, "Выбрать другую", label = true, action = onChooseModel)
                }
            }
        }
        return
    }

    // Case 3: Real Error
    if (status is TranslationStatus.Error) {
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = C.errorContainer,
            shadowElevation = 6.dp
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Symbol(R.drawable.ic_error, color = C.onErrorContainer)
                    Column(Modifier.weight(1f)) {
                        Text(status.title, style = MaterialTheme.typography.titleSmall, color = C.onErrorContainer)
                        Text(status.message, style = MaterialTheme.typography.bodySmall, color = C.onErrorContainer, maxLines = 3)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Square(R.drawable.ic_refresh, "Повторить", label = true, primary = true, action = onRetry)
                    Square(R.drawable.ic_tune, "Сменить модель", label = true, action = onChooseModel)
                }
            }
        }
        return
    }

    // Case 4: Smart non-destructive peek (user swiped 1 page away while neighbor page is finishing)
    if (finishingNeighborPage != null) {
        val startedAt = when (status) {
            is TranslationStatus.LoadingModel -> status.startedAtMs
            is TranslationStatus.DetectingText -> status.startedAtMs
            is TranslationStatus.RecognizingOcr -> status.startedAtMs
            is TranslationStatus.Translating -> status.startedAtMs
            else -> remember(finishingNeighborPage) { System.currentTimeMillis() }
        }
        var elapsedSec by remember(startedAt) { mutableIntStateOf(0) }
        LaunchedEffect(startedAt) {
            while (isActive) {
                elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000L).toInt().coerceAtLeast(0)
                delay(1000L)
            }
        }
        val clock = "%d:%02d".format(elapsedSec / 60, elapsedSec % 60)
        Surface(
            shape = RoundedCornerShape(18.dp),
            color = C.surfaceContainerHigh,
            shadowElevation = 6.dp
        ) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f)) {
                        Name("Завершаю стр. ${finishingNeighborPage + 1} → дальше эта…", 1)
                        Meta("${shortProfileName(activeProfile)} · $clock", 1)
                    }
                    Square(R.drawable.ic_play_arrow, "Сразу эту", label = true, primary = true, action = onJumpToCurrentNow)
                }
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        return
    }

    // Case 5: Active stage (LoadingModel / DetectingText / RecognizingOcr / Translating,
    // or a freshly-promoted prefetch page before its next token callback fires).
    val startedAt = when (status) {
        is TranslationStatus.LoadingModel -> status.startedAtMs
        is TranslationStatus.DetectingText -> status.startedAtMs
        is TranslationStatus.RecognizingOcr -> status.startedAtMs
        is TranslationStatus.Translating -> status.startedAtMs
        else -> if (inFlightCurrentPage != null) remember(inFlightCurrentPage) { System.currentTimeMillis() } else null
    } ?: return

    var elapsedSec by remember(startedAt) { mutableIntStateOf(0) }
    LaunchedEffect(startedAt) {
        while (isActive) {
            elapsedSec = ((System.currentTimeMillis() - startedAt) / 1000L).toInt().coerceAtLeast(0)
            delay(1000L)
        }
    }
    val clock = "%d:%02d".format(elapsedSec / 60, elapsedSec % 60)

    val (headline, subline, progress) = when (status) {
        is TranslationStatus.LoadingModel -> Triple(
            "Загружаю ${status.modelName}…",
            "${status.backendLabel} · $clock",
            null
        )
        is TranslationStatus.DetectingText -> Triple(
            "Ищу реплики на странице…",
            "OCR детектор · $clock",
            null
        )
        is TranslationStatus.RecognizingOcr -> Triple(
            "Читаю текст ${status.done}/${status.total}…",
            "OCR · $clock",
            if (status.total > 0) (status.done.toFloat() / status.total).coerceIn(0f, 1f) else null
        )
        is TranslationStatus.Translating -> {
            val tokPart = if (status.generatedTokens > 0) " · ${status.generatedTokens} ток." else ""
            Triple(
                "${status.phaseLabel} ${status.bubbleCount} репл. · ${status.modelName}",
                "${status.backendLabel}$tokPart · $clock",
                null
            )
        }
        else -> if (inFlightCurrentPage != null) Triple(
            "Перевожу стр. ${inFlightCurrentPage + 1} · ${shortProfileName(activeProfile)}",
            "Подхватываю из фона · $clock",
            null
        ) else return
    }

    Surface(
        shape = RoundedCornerShape(18.dp),
        color = C.surfaceContainerHigh,
        shadowElevation = 6.dp
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f)) {
                    Name(headline, 1)
                    Meta(subline, 1)
                }
                Square(R.drawable.ic_close, "Стоп", action = onStopTranslation)
            }
            if (progress != null) {
                LinearWavyProgressIndicator({ progress }, Modifier.fillMaxWidth())
            } else {
                LinearWavyProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ReaderTranslationSheet(
    chapter: Chapter,
    totalPages: Int,
    cachedPages: Int,
    lang: String,
    translated: Boolean,
    activeProfile: String,
    modelStates: Map<String, ModelState>,
    onDismiss: () -> Unit,
    onToggleTranslated: (Boolean) -> Unit,
    onSelectLang: (String) -> Unit,
    onSelectProfile: (String) -> Unit,
    onDownloadModel: (String) -> Unit,
    onPauseDownload: (String) -> Unit,
    onRetranslatePage: () -> Unit,
    onPretranslateChapter: () -> Unit,
    onOpenGlossary: () -> Unit
) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = C.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Перевод главы", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
                Switch(checked = translated && lang != "ru", onCheckedChange = onToggleTranslated, enabled = lang != "ru")
            }

            // Source language filter chips (8dp M3 FilterChips, no pill soup!)
            Meta("Язык оригинала → RU", 1)
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("ja", "en", "ko", "zh", "ru").forEach { code ->
                    val selected = code == lang
                    FilterChip(
                        selected = selected,
                        onClick = { onSelectLang(code) },
                        label = { Text(code.uppercase()) },
                        shape = RoundedCornerShape(8.dp),
                        leadingIcon = if (selected) ({ Symbol(R.drawable.ic_check, size = 15) }) else null
                    )
                }
            }

            // Quick chapter & page actions
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (lang != "ru") {
                    Square(R.drawable.ic_restart_alt, "Перевести заново", label = true, action = onRetranslatePage)
                }
                Square(R.drawable.ic_menu_book, "Глоссарий", label = true, action = onOpenGlossary)
            }
            if (lang != "ru" && totalPages > 0) {
                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(C.surfaceContainer)
                        .clickable(onClick = onPretranslateChapter)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Symbol(R.drawable.ic_download, null, 20, C.primary)
                    Column(Modifier.weight(1f)) {
                        Name("Предперевести всю главу", 1)
                        Meta("Готово $cachedPages / $totalPages стр. · Вся глава откроется мгновенно", 1)
                    }
                    Symbol(R.drawable.ic_chevron_right, null, 18, C.onSurfaceVariant)
                }
            }

            // Selectable models directly inside Reader!
            Section("Модель перевода")
            translatorProfiles.forEachIndexed { i, id ->
                val spec = modelSpecOrNull(id)
                val state = if (id == "fast") ModelState(installed = true) else modelStates[id] ?: ModelState()
                val selected = id == activeProfile
                val topR = if (i == 0) 20.dp else 6.dp
                val botR = if (i == translatorProfiles.lastIndex) 20.dp else 6.dp
                val shape = RoundedCornerShape(topR, topR, botR, botR)
                val bg = if (selected) C.primaryContainer else C.surfaceContainer
                Row(
                    Modifier.fillMaxWidth()
                        .clip(shape)
                        .background(bg)
                        .then(if (selected) Modifier.border(1.5.dp, C.primary, shape) else Modifier)
                        .clickable {
                            if (state.installed) {
                                onSelectProfile(id)
                                onDismiss()
                            } else if (!state.running) {
                                onDownloadModel(id)
                                onSelectProfile(id)
                            }
                        }
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val fgPrimary = if (selected) C.onPrimaryContainer else C.onSurface
                    val fgSecondary = if (selected) C.onPrimaryContainer.copy(alpha = 0.78f) else C.onSurfaceVariant
                    if (selected) Symbol(R.drawable.ic_check, "Выбрана", 18, C.onPrimaryContainer)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            profileName(id),
                            style = MaterialTheme.typography.titleSmall,
                            color = fgPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            profileSubtitle(id),
                            style = MaterialTheme.typography.bodySmall,
                            color = fgSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (state.running && spec != null) {
                            val frac = (state.downloaded.toFloat() / spec.bytes).coerceIn(0f, 1f)
                            LinearWavyProgressIndicator({ frac }, Modifier.fillMaxWidth().padding(top = 3.dp))
                        }
                    }
                    when {
                        state.running -> Square(R.drawable.ic_close, "Отмена") { onPauseDownload(id) }
                        !state.installed && spec != null -> Square(
                            R.drawable.ic_download,
                            bytes(spec.bytes),
                            label = true
                        ) {
                            onDownloadModel(id)
                            onSelectProfile(id)
                        }
                        selected -> Text("Выбрана", style = MaterialTheme.typography.labelSmall, color = C.onPrimaryContainer)
                    }
                }
            }

            Spacer(Modifier.height(2.dp))
            Meta("Можно свободно листать — текущая страница всегда в приоритете, ещё 2 переводятся заранее в фоне.", 3)
            Meta("Удерживай палец на реплике, чтобы подсмотреть оригинал.", 2)
        }
    }
}

@Composable
private fun PageSlider(page: Int, count: Int, statusMeta: String? = null, jump: (Int) -> Unit) {
    val touch = remember { MutableInteractionSource() }
    var value by remember(page) { mutableStateOf<Float?>(null) }
    val max = (count - 1).coerceAtLeast(1)
    val pos = value ?: page.toFloat()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Name("${pos.roundToInt() + 1} / $count")
            statusMeta?.let { Meta("· $it", 1) }
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val trackWidth = maxWidth
            Slider(
                value = pos, onValueChange = { value = it }, enabled = count > 1, valueRange = 0f..max.toFloat(),
                onValueChangeFinished = { value?.let { jump(it.roundToInt()) }; value = null }, interactionSource = touch,
                thumb = { SliderDefaults.Thumb(touch, isVertical = false, thumbSize = DpSize(4.dp, 36.dp)) },
                track = {
                    SliderDefaults.Track(
                        sliderState = it, modifier = Modifier.height(16.dp),
                        thumbTrackGapSize = 6.dp, trackInsideCornerSize = 3.dp
                    )
                }
            )
            if (value != null) {
                Text(
                    "${pos.roundToInt() + 1}", color = C.onPrimary, style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.align(Alignment.CenterStart)
                        .offset(x = (trackWidth - 38.dp) * (pos / max), y = (-19).dp)
                        .background(C.primary, RoundedCornerShape(15.dp))
                        .padding(horizontal = 12.dp, vertical = 5.dp)
                )
            }
        }
    }
}

private data class ScanFile(val file: File, val ratio: Float)

@Composable
private fun FocusScan(
    chapter: Chapter,
    pages: List<Page>,
    index: Int,
    lang: String,
    translated: Boolean,
    profile: String,
    overlay: TranslatedPage?,
    startAtLastBubble: Boolean,
    onToggleHud: () -> Unit,
    onPrevPage: () -> Unit,
    onNextPage: () -> Unit
) {
    val model = vm
    var image by remember(chapter.key, index) { mutableStateOf<File?>(null) }
    var imageError by remember(chapter.key, index) { mutableStateOf<String?>(null) }
    var retry by remember(chapter.key, index) { mutableIntStateOf(0) }
    val readyLayer = overlay?.takeIf { translated && it.language == lang && it.profile == profile }

    LaunchedEffect(chapter.key, index, retry) {
        imageError = null
        try {
            image = withContext(Dispatchers.IO) {
                val file = model.storage.pageFile(chapter, pages, index)
                val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, opt)
                require(opt.outWidth > 0 && opt.outHeight > 0) { "Не удалось прочитать страницу" }
                file
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            imageError = e.message ?: "Ошибка загрузки"
            if (e is VerificationRequired) model.challenge.value = Challenge(e.url) { retry++ }
        }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val file = image
        if (file != null) {
            FocusPageView(
                imageModel = file,
                pageIndex = index,
                totalPages = pages.size,
                translation = readyLayer,
                translationEnabled = translated,
                startAtLastBubble = startAtLastBubble,
                onToggleHud = onToggleHud,
                onPrevPage = onPrevPage,
                onNextPage = onNextPage,
                modifier = Modifier.fillMaxSize()
            )
        } else if (imageError != null) {
            Box(Modifier.padding(18.dp)) {
                Notice(imageError!!) { retry++ }
            }
        } else {
            LoadingIndicator()
        }
    }
}

@Composable
private fun Scan(
    chapter: Chapter,
    pages: List<Page>,
    index: Int,
    lang: String,
    translated: Boolean,
    profile: String,
    overlay: TranslatedPage?,
    webtoon: Boolean,
    tap: () -> Unit
) {
    val model = vm
    var image by remember { mutableStateOf<ScanFile?>(null) }
    var imageError by remember { mutableStateOf<String?>(null) }
    var retry by remember(chapter.key, index) { mutableIntStateOf(0) }
    val readyLayer = overlay?.takeIf { translated && it.language == lang && it.profile == profile }
    LaunchedEffect(index, retry) {
        imageError = null
        try {
            image = withContext(Dispatchers.IO) {
                val file = model.storage.pageFile(chapter, pages, index)
                val opt = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(file.path, opt)
                require(opt.outWidth > 0 && opt.outHeight > 0) { "Не удалось прочитать страницу" }
                ScanFile(file, opt.outWidth.toFloat() / opt.outHeight)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            imageError = e.message ?: "Ошибка загрузки"
            if (e is VerificationRequired) model.challenge.value = Challenge(e.url) { retry++ }
        }
    }
    val modifier = if (webtoon) Modifier.fillMaxWidth().aspectRatio(image?.ratio ?: .7f) else Modifier.fillMaxSize()
    Box(modifier, contentAlignment = Alignment.Center) {
        image?.let { scan ->
            ZoomPage(scan.file, index, readyLayer, tap)
        }
        if (imageError != null) Box(Modifier.padding(18.dp)) {
            Notice(imageError!!) { retry++ }
        } else if (image == null) {
            LoadingIndicator()
        }
    }
}

@OptIn(ExperimentalTelephotoApi::class)
@Composable
private fun ZoomPage(file: File, index: Int, layer: TranslatedPage?, tap: () -> Unit) {
    val state = rememberZoomableImageState()
    val measurer = rememberTextMeasurer(cacheSize = 64)
    var peek by remember(layer) { mutableStateOf<Int?>(null) }
    val hitBoxes = remember(layer) { mutableMapOf<Int, Rect>() }
    fun bounds(): Rect = with(state.zoomableState.coordinateSystem) {
        val area = contentBounds(clipToViewport = false)
        if (area.isSpecified) area.rectIn(CoordinateSpace.Viewport) else Rect.Zero
    }
    Box(Modifier.fillMaxSize().clipToBounds().pointerInput(layer) {
        val bubbles = layer?.bubbles ?: return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val hit = bubbles.find { hitBoxes[it.id]?.contains(down.position) == true } ?: return@awaitEachGesture
            try {
                val movedOrReleased = withTimeoutOrNull(250L) {
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.singleOrNull() ?: break
                    } while (change.pressed && (change.position - down.position).getDistance() <= viewConfiguration.touchSlop)
                    true
                }
                if (movedOrReleased == true) return@awaitEachGesture
                peek = hit.id
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull() ?: break
                    if (!change.pressed || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                }
            } finally { peek = null }
        }
    }) {
        ZoomableAsyncImage(
            file, "Страница ${index + 1}", Modifier.fillMaxSize(), state = state,
            onClick = { tap() }, onLongClick = {}
        )
        if (layer != null) Canvas(Modifier.matchParentSize()) {
            val screen = bounds()
            if (screen.width <= 0f) return@Canvas
            for (bubble in layer.bubbles) {
                if (bubble.id == peek || bubble.ru.isBlank()) continue
                val r = bubble.bounds(screen)
                if (r.width < 3 || r.height < 3 || !r.overlaps(Rect(Offset.Zero, size))) continue
                val fill = Color(bubble.color)
                drawRoundRect(fill, r.topLeft, r.size, CornerRadius(minOf(r.width, r.height) * .14f))
                // Japanese vertical lettering is often only a single glyph wide. Keep its
                // mask narrow and expand just the Russian caption into the free space.
                val desired = if (r.height > r.width * 1.28f)
                    maxOf(r.width, minOf(r.width * 2.6f, screen.width * .21f)) else r.width
                var leftLimit = screen.left
                var rightLimit = screen.right
                for (other in layer.bubbles) {
                    if (other.id == bubble.id) continue
                    val neighbor = other.bounds(screen)
                    if (neighbor.bottom <= r.top || neighbor.top >= r.bottom) continue
                    if (neighbor.right <= r.left) leftLimit = maxOf(leftLimit, (neighbor.right + r.left) / 2)
                    if (neighbor.left >= r.right) rightLimit = minOf(rightLimit, (neighbor.left + r.right) / 2)
                }
                val span = minOf(desired, rightLimit - leftLimit)
                val x = (r.center.x - span / 2).coerceIn(leftLimit, maxOf(leftLimit, rightLimit - span))
                val width = (span * .90f).roundToInt().coerceIn(1, 16000)
                val height = (r.height * .91f).roundToInt().coerceIn(1, 16000)
                val sentence = bubble.ru.trim().replace(Regex("^[–—-] +"), "—\u00a0")
                fun layout(px: Int) = measurer.measure(
                    sentence,
                    TextStyle(
                        fontFamily = body, fontWeight = FontWeight.Bold, fontSize = px.toFloat().toSp(),
                        lineHeight = (px * 1.08f).toSp(), textAlign = TextAlign.Center,
                        color = if (fill.luminance() > .18f) Color.Black else Color.White
                    ),
                    constraints = Constraints.fixedWidth(width)
                )
                var low = 1
                var high = minOf(height, (screen.width * .035f).roundToInt().coerceAtLeast(1), 220)
                while (low < high) {
                    val mid = (low + high + 1) / 2
                    val test = layout(mid)
                    val cutsWord = (1 until test.lineCount).any {
                        val offset = test.getLineStart(it)
                        val prev = sentence.getOrNull(offset - 1)
                        val next = sentence.getOrNull(offset)
                        (prev?.isLetterOrDigit() == true && next?.isLetterOrDigit() == true) ||
                            (next != null && next in ".,!?;:…»)]")
                    }
                    if (test.size.height <= height && !cutsWord) low = mid else high = mid - 1
                }
                val result = layout(low)
                val h = minOf(r.height, result.size.height + low * .85f)
                val caption = Rect(x, r.center.y - h / 2, x + span, r.center.y + h / 2)
                hitBoxes[bubble.id] = Rect(caption.left, r.top, caption.right, r.bottom)
                drawRoundRect(fill, caption.topLeft, caption.size, CornerRadius(minOf(span, h) * .23f))
                clipRect(caption.left, r.top, caption.right, r.bottom) {
                    drawText(result, topLeft = caption.center - Offset(width * .5f, result.size.height * .5f))
                }
            }
        }
    }
}

private fun SpeechBubble.bounds(r: Rect) = Rect(
    r.left + left * r.width, r.top + top * r.height,
    r.left + right * r.width, r.top + bottom * r.height
)
