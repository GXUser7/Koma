@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalLayoutApi::class
)

package app.koma.reader.ui

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.koma.reader.Challenge
import app.koma.reader.R
import app.koma.reader.core.CANONICAL_GENRES
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.OriginType
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.RecommendationShelf
import app.koma.reader.core.SearchFilter
import app.koma.reader.sources.HomeFeed
import app.koma.reader.sources.RecommendationEngine
import app.koma.reader.sources.VerificationRequired
import app.koma.reader.storage.LibraryItem
import coil3.compose.AsyncImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

val pagePadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 100.dp)

@Composable
fun Search(value: String, hint: String, update: (String) -> Unit, end: @Composable () -> Unit = {}) {
    val touch = remember { MutableInteractionSource() }
    val focused by touch.collectIsFocusedAsState()
    val shape = RoundedCornerShape(24.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(shape)
            .background(C.surfaceContainer)
            .then(if (focused) Modifier.border(2.dp, C.primary, shape) else Modifier)
            .padding(start = 15.dp, end = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Symbol(R.drawable.ic_search, color = C.onSurfaceVariant)
        BasicTextField(
            value = value,
            onValueChange = update,
            modifier = Modifier.weight(1f),
            singleLine = true,
            interactionSource = touch,
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = C.onSurface),
            cursorBrush = SolidColor(C.primary),
            decorationBox = { field ->
                Box {
                    if (value.isEmpty()) {
                        Text(
                            hint,
                            style = MaterialTheme.typography.bodyMedium,
                            color = C.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    field()
                }
            }
        )
        if (value.isNotEmpty()) {
            IconButton({ update("") }, Modifier.size(30.dp)) { Symbol(R.drawable.ic_close, "Очистить") }
        }
        end()
    }
}

@Composable
fun Discover() {
    val model = vm
    val prefs by model.settings.collectAsStateWithLifecycle()
    val legacyCatalog by model.catalog.collectAsStateWithLifecycle()
    val library by model.books.collectAsStateWithLifecycle()

    val recEngine = remember(model) { RecommendationEngine(model.sources, model.dao) }
    var homeFeed by remember { mutableStateOf(HomeFeed()) }
    var homeLoading by remember { mutableStateOf(true) }
    var homeRefreshTick by remember { mutableIntStateOf(0) }

    var searchMode by rememberSaveable { mutableStateOf(false) }
    var filter by remember { mutableStateOf(SearchFilter()) }
    var showFilterSheet by remember { mutableStateOf(false) }

    BackHandler(enabled = searchMode) {
        searchMode = false
        showFilterSheet = false
    }

    LaunchedEffect(prefs.priority, prefs.mirrors, homeRefreshTick) {
        homeLoading = true
        try {
            val loaded = recEngine.loadHome(
                priority = prefs.priority,
                forceRefresh = homeRefreshTick > 0
            ) { partial ->
                homeFeed = partial
            }
            homeFeed = loaded
        } catch (e: CancellationException) {
            throw e
        } finally {
            homeLoading = false
        }
    }

    fun openSearch(initialFilter: SearchFilter = filter) {
        filter = initialFilter
        searchMode = true
    }

    if (searchMode) {
        DiscoverSearchScreen(
            filter = filter,
            onFilterChange = { filter = it },
            onBack = { searchMode = false },
            onOpenFilters = { showFilterSheet = true }
        )
    } else {
        DiscoverHomeScreen(
            homeFeed = homeFeed,
            legacyTrending = legacyCatalog.trending,
            legacyPopular = legacyCatalog.popular,
            legacyLatest = legacyCatalog.latest,
            loading = homeLoading && homeFeed.hero.isEmpty() && homeFeed.shelves.isEmpty(),
            refreshing = homeLoading && (homeFeed.hero.isNotEmpty() || homeFeed.shelves.isNotEmpty()),
            library = library,
            onRefresh = {
                homeRefreshTick++
                model.refresh(true)
            },
            onOpenSearch = { openSearch(SearchFilter()) },
            onSeeAll = { shelfFilter -> openSearch(shelfFilter) }
        )
    }

    if (showFilterSheet) {
        CatalogFilterSheet(
            initial = filter,
            onDismiss = { showFilterSheet = false },
            onApply = { updated ->
                filter = updated
                showFilterSheet = false
            }
        )
    }
}

@Composable
private fun DiscoverHomeScreen(
    homeFeed: HomeFeed,
    legacyTrending: List<Manga>,
    legacyPopular: List<Manga>,
    legacyLatest: List<Manga>,
    loading: Boolean,
    refreshing: Boolean,
    library: List<LibraryItem>,
    onRefresh: () -> Unit,
    onOpenSearch: () -> Unit,
    onSeeAll: (SearchFilter) -> Unit
) {
    val model = vm
    val ops = actions.current
    val prefs by model.settings.collectAsStateWithLifecycle()
    val scroll = rememberLazyListState()
    val heroItems = remember(homeFeed.hero, legacyTrending) {
        homeFeed.hero.ifEmpty { legacyTrending }.take(8)
    }
    val shelves = remember(homeFeed.shelves, legacyPopular, legacyLatest) {
        if (homeFeed.shelves.isNotEmpty()) {
            homeFeed.shelves
        } else {
            buildList {
                if (legacyPopular.isNotEmpty()) {
                    add(
                        RecommendationShelf(
                            id = "for-you",
                            title = "Сейчас читают",
                            items = legacyPopular.take(16),
                            seeAllFilter = SearchFilter(sort = CatalogSort.POPULAR)
                        )
                    )
                }
                if (legacyLatest.isNotEmpty()) {
                    add(
                        RecommendationShelf(
                            id = "latest",
                            title = "Свежие релизы",
                            items = legacyLatest.take(18),
                            seeAllFilter = SearchFilter(sort = CatalogSort.UPDATED)
                        )
                    )
                }
            }
        }
    }

    var activeHeroCover by remember { mutableStateOf("") }
    LaunchedEffect(heroItems) {
        if (activeHeroCover.isBlank() && heroItems.isNotEmpty()) {
            activeHeroCover = heroItems.first().cover
        }
    }

    val horizontalShelves = remember(shelves) { shelves.filterNot { it.id == "latest" } }
    val latestShelf = remember(shelves) { shelves.firstOrNull { it.id == "latest" } }
    val latestRows = remember(latestShelf) { latestShelf?.items.orEmpty().chunked(2) }
    val dark = isSystemInDarkTheme()

    PullToRefreshBox(
        isRefreshing = refreshing,
        onRefresh = onRefresh,
        modifier = Modifier.fillMaxSize()
    ) {
        Box(Modifier.fillMaxSize()) {
            // Soft ambient cover bleed behind the centered hero carousel (no scrim over artwork!)
            AmbientHeroGlow(coverUrl = activeHeroCover, dark = dark)

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding(),
                state = scroll,
                contentPadding = PaddingValues(top = 12.dp, bottom = 112.dp)
            ) {
                // Home header: ONLY "Обзор" + Search button (NO Filters button on Home!)
                item(key = "home-header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Обзор", style = MaterialTheme.typography.headlineMedium)
                        Square(R.drawable.ic_search, "Поиск", action = onOpenSearch)
                    }
                }

                if (heroItems.isNotEmpty()) {
                    item(key = "home-hero") {
                        CenteredHeroCarousel(
                            books = heroItems,
                            library = library,
                            onActiveCoverChanged = { activeHeroCover = it },
                            onOpen = { ops.open(it) },
                            onToggleBookmark = { manga, currentlySaved ->
                                model.action {
                                    if (currentlySaved) {
                                        val existing = library.firstOrNull {
                                            it.key == manga.key ||
                                                (manga.anilistId != null && it.manga.anilistId == manga.anilistId)
                                        }
                                        if (existing != null) {
                                            model.dao.save(existing.copy(inLibrary = false))
                                            model.message("Убрано с полки")
                                        }
                                    } else {
                                        val resolved = if (manga.sourceId == "anilist") {
                                            withContext(Dispatchers.IO) {
                                                runCatching {
                                                    model.sources.resolve(manga, prefs.priority)
                                                }.getOrDefault(manga)
                                            }
                                        } else {
                                            manga
                                        }
                                        val existing = model.dao.item(resolved.key)
                                        model.dao.save(
                                            existing?.copy(inLibrary = true)
                                                ?: LibraryItem(resolved, inLibrary = true)
                                        )
                                        model.message("Добавлено на полку")
                                    }
                                }
                            }
                        )
                    }
                } else if (loading) {
                    item(key = "home-loading") {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(320.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            LoadingIndicator()
                        }
                    }
                }

                // Cover-first horizontal recommendation shelves ("Для тебя по полке", "Похоже на...", "Скрытые жемчужины")
                items(horizontalShelves, key = { "shelf-${it.id}" }) { shelf ->
                    CoverShelfRow(
                        shelf = shelf,
                        onOpen = { ops.open(it) },
                        onSeeAll = shelf.seeAllFilter?.let { sf -> { onSeeAll(sf) } }
                    )
                }

                // "Свежие релизы" — clean 2-column 2:3 cover grid (ZERO 44x60dp text rows!)
                if (latestShelf != null && latestRows.isNotEmpty()) {
                    item(key = "latest-header") {
                        ShelfHeader(
                            title = latestShelf.title,
                            subtitle = latestShelf.subtitle,
                            onSeeAll = latestShelf.seeAllFilter?.let { sf -> { onSeeAll(sf) } },
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    }
                    items(
                        items = latestRows,
                        key = { pair -> "latest-${pair.first().key}" }
                    ) { pair ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp)
                                .padding(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CoverGridCard(
                                manga = pair[0],
                                onClick = { ops.open(pair[0]) },
                                modifier = Modifier.weight(1f)
                            )
                            if (pair.size > 1) {
                                CoverGridCard(
                                    manga = pair[1],
                                    onClick = { ops.open(pair[1]) },
                                    modifier = Modifier.weight(1f)
                                )
                            } else {
                                Spacer(Modifier.weight(1f))
                            }
                        }
                    }
                }

                if (homeFeed.errors.isNotEmpty() && heroItems.isEmpty() && shelves.isEmpty()) {
                    item(key = "home-error") {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                            Notice(
                                text = homeFeed.errors.values.distinct().joinToString(" · "),
                                retry = {
                                    val url = homeFeed.verificationUrl
                                    if (url != null) {
                                        model.challenge.value = Challenge(url, onRefresh)
                                    } else {
                                        onRefresh()
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AmbientHeroGlow(coverUrl: String, dark: Boolean) {
    val surface = C.surface
    val fallbackTint = C.primaryContainer.copy(alpha = if (dark) 0.24f else 0.16f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(420.dp)
    ) {
        if (Build.VERSION.SDK_INT >= 31 && coverUrl.isNotBlank()) {
            Crossfade(targetState = coverUrl, label = "heroAmbientGlow") { url ->
                AsyncImage(
                    model = url,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxSize()
                        .blur(48.dp)
                        .alpha(if (dark) 0.28f else 0.18f)
                )
            }
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to fallbackTint,
                            0.65f to surface.copy(alpha = 0.5f),
                            1f to surface
                        )
                    )
            )
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to surface.copy(alpha = if (dark) 0.20f else 0.30f),
                        0.58f to surface.copy(alpha = 0.72f),
                        1f to surface
                    )
                )
        )
    }
}

@Composable
private fun CenteredHeroCarousel(
    books: List<Manga>,
    library: List<LibraryItem>,
    onActiveCoverChanged: (String) -> Unit,
    onOpen: (Manga) -> Unit,
    onToggleBookmark: (Manga, Boolean) -> Unit
) {
    val model = vm
    val scope = rememberCoroutineScope()
    val pager = rememberPagerState(pageCount = { books.size })

    LaunchedEffect(pager, books) {
        snapshotFlow { pager.currentPage }
            .distinctUntilChanged()
            .collect { idx ->
                books.getOrNull(idx)?.cover?.let(onActiveCoverChanged)
            }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val posterWidth = (maxWidth * 0.54f).coerceIn(192.dp, 238.dp)
            val posterHeight = posterWidth * 1.5f
            val horizontalPad = ((maxWidth - posterWidth) / 2f).coerceAtLeast(16.dp)

            HorizontalPager(
                state = pager,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(posterHeight),
                contentPadding = PaddingValues(horizontal = horizontalPad),
                pageSpacing = 12.dp,
                beyondViewportPageCount = 1
            ) { page ->
                val book = books[page]
                val pageOffset = ((pager.currentPage - page) + pager.currentPageOffsetFraction).let(::abs)
                val focusFraction = (1f - pageOffset.coerceIn(0f, 1f))
                val cardScale = 0.88f + 0.12f * focusFraction
                val cardAlpha = 0.46f + 0.54f * focusFraction

                Surface(
                    shape = RoundedCornerShape(22.dp),
                    color = C.surfaceContainerHigh,
                    shadowElevation = (2f + 10f * focusFraction).dp,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = cardScale
                            scaleY = cardScale
                            alpha = cardAlpha
                        }
                        .clip(RoundedCornerShape(22.dp))
                        .clickable {
                            if (page == pager.currentPage) onOpen(book)
                            else scope.launch { pager.animateScrollToPage(page) }
                        }
                ) {
                    // 100% unobstructed 2:3 manga cover art — zero dark scrim or text over artwork!
                    Cover(book, Modifier.fillMaxSize())
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        val activeIndex = pager.currentPage.coerceIn(books.indices)
        val activeBook = books[activeIndex]
        val isSaved = library.any {
            it.inLibrary && (it.key == activeBook.key ||
                (activeBook.anilistId != null && it.manga.anilistId == activeBook.anilistId))
        }

        // Caption, metadata & primary CTA cleanly BELOW the cover
        AnimatedContent(
            targetState = activeIndex to activeBook,
            transitionSpec = {
                fadeIn(spring(stiffness = Spring.StiffnessMedium)) togetherWith
                    fadeOut(spring(stiffness = Spring.StiffnessHigh))
            },
            label = "heroCaption"
        ) { (idx, book) ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val rankLine = buildString {
                    append("НА ПИКЕ СЕГОДНЯ · #")
                    append(idx + 1)
                    book.rating?.let {
                        append(" · ")
                        append("%.1f".format(it))
                    }
                }
                Text(
                    text = rankLine,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFeatureSettings = "tnum",
                        letterSpacing = 0.6.sp
                    ),
                    color = C.onSurfaceVariant,
                    maxLines = 1
                )
                Text(
                    text = book.title,
                    style = MaterialTheme.typography.headlineSmall,
                    color = C.onSurface,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                val metaLine = meta(
                    book.genres.take(2).joinToString(" · ").ifBlank { null },
                    book.year?.toString(),
                    model.label(book.sourceId)
                )
                if (metaLine.isNotEmpty()) {
                    Text(
                        text = metaLine,
                        style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                        color = C.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Primary Pill CTA "Открыть" + Bookmark square toggle
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Button(
                onClick = { onOpen(activeBook) },
                shape = RoundedCornerShape(999.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = C.primary,
                    contentColor = C.onPrimary
                ),
                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 10.dp),
                modifier = Modifier.height(42.dp)
            ) {
                Symbol(R.drawable.ic_play_arrow, null, size = 18, color = C.onPrimary)
                Spacer(Modifier.width(6.dp))
                Text("Открыть", style = MaterialTheme.typography.labelLarge, color = C.onPrimary)
            }

            val bookmarkBg by animateColorAsState(
                targetValue = if (isSaved) C.primaryContainer else C.surfaceContainerHighest,
                label = "heroBookmarkBg"
            )
            val bookmarkFg = if (isSaved) C.onPrimaryContainer else C.onSurface
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(bookmarkBg)
                    .clickable(role = Role.Button) { onToggleBookmark(activeBook, isSaved) },
                contentAlignment = Alignment.Center
            ) {
                Symbol(
                    id = if (isSaved) R.drawable.ic_check else R.drawable.ic_bookmark,
                    text = if (isSaved) "На полке" else "Добавить на полку",
                    size = 19,
                    color = bookmarkFg
                )
            }
        }

        // Clean M3E page indicator dots
        if (books.size > 1) {
            Row(
                modifier = Modifier.padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically
            ) {
                books.indices.forEach { i ->
                    val active = i == activeIndex
                    val dotWidth by animateDpAsState(if (active) 22.dp else 6.dp, label = "heroDotW")
                    Box(
                        Modifier
                            .size(dotWidth, 6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(if (active) C.primary else C.onSurfaceVariant.copy(alpha = 0.32f))
                    )
                }
            }
        }
    }
}

@Composable
private fun ShelfHeader(
    title: String,
    subtitle: String,
    onSeeAll: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 20.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = C.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (onSeeAll != null) {
            Link("Все", action = onSeeAll)
        }
    }
}

@Composable
private fun CoverShelfRow(
    shelf: RecommendationShelf,
    onOpen: (Manga) -> Unit,
    onSeeAll: (() -> Unit)?
) {
    Column(Modifier.fillMaxWidth()) {
        ShelfHeader(
            title = shelf.title,
            subtitle = shelf.subtitle,
            onSeeAll = onSeeAll,
            modifier = Modifier.padding(horizontal = 16.dp)
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            items(shelf.items, key = { "${shelf.id}:${it.key}" }) { manga ->
                CoverGridCard(
                    manga = manga,
                    onClick = { onOpen(manga) },
                    modifier = Modifier.width(132.dp)
                )
            }
        }
    }
}

@Composable
private fun CoverGridCard(
    manga: Manga,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val model = vm
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
    ) {
        Cover(
            m = manga,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(16.dp))
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = manga.title,
            style = MaterialTheme.typography.titleSmall,
            color = C.onSurface,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        val sub = meta(
            manga.rating?.let { "%.1f".format(it) },
            manga.year?.toString(),
            model.label(manga.sourceId)
        )
        if (sub.isNotEmpty()) {
            Spacer(Modifier.height(1.dp))
            Text(
                text = sub,
                style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                color = C.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DiscoverSearchScreen(
    filter: SearchFilter,
    onFilterChange: (SearchFilter) -> Unit,
    onBack: () -> Unit,
    onOpenFilters: () -> Unit
) {
    val model = vm
    val ops = actions.current
    val prefs by model.settings.collectAsStateWithLifecycle()
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val gridState = rememberLazyGridState()

    var results by remember { mutableStateOf<List<Manga>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var loadingMore by remember { mutableStateOf(false) }
    var hasMore by remember { mutableStateOf(true) }
    var loadedPage by remember { mutableIntStateOf(0) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var submitTick by remember { mutableIntStateOf(0) }
    var handledSubmitTick by remember { mutableIntStateOf(0) }

    val inputInteraction = remember { MutableInteractionSource() }
    val inputFocused by inputInteraction.collectIsFocusedAsState()
    var barVisible by remember { mutableStateOf(true) }
    var scrollAccum by remember { mutableFloatStateOf(0f) }

    val hideThresholdPx = with(density) { 24.dp.toPx() }
    val showThresholdPx = with(density) { 14.dp.toPx() }

    val nestedScrollConnection = remember(hideThresholdPx, showThresholdPx) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val dy = available.y
                if (dy < -1f) {
                    // User scrolling down toward more results -> hide bottom search bar smoothly
                    scrollAccum = if (scrollAccum < 0f) scrollAccum + dy else dy
                    if (scrollAccum <= -hideThresholdPx &&
                        !inputFocused &&
                        results.isNotEmpty() &&
                        (gridState.firstVisibleItemIndex > 0 || gridState.firstVisibleItemScrollOffset > 36)
                    ) {
                        barVisible = false
                    }
                } else if (dy > 1f) {
                    // User scrolling up -> reappear immediately
                    scrollAccum = if (scrollAccum > 0f) scrollAccum + dy else dy
                    if (scrollAccum >= showThresholdPx) {
                        barVisible = true
                    }
                }
                return Offset.Zero
            }
        }
    }

    LaunchedEffect(inputFocused, results.isEmpty(), gridState.canScrollBackward) {
        if (inputFocused || results.isEmpty() || !gridState.canScrollBackward) {
            barVisible = true
            scrollAccum = 0f
        }
    }

    // Fetch page 0 on filter / query / priority changes (debounced while typing; immediate on IME Search or filter change)
    val nonQueryFilter = remember(filter) { filter.copy(query = "") }
    var lastNonQueryFilter by remember { mutableStateOf(nonQueryFilter) }
    LaunchedEffect(filter, prefs.priority, prefs.mirrors, attempt, submitTick) {
        val forcedImmediate = submitTick != handledSubmitTick
        handledSubmitTick = submitTick
        val queryChangedOnly = !forcedImmediate && nonQueryFilter == lastNonQueryFilter && filter.query.isNotBlank()
        lastNonQueryFilter = nonQueryFilter
        error = null
        results = emptyList()
        loading = true
        loadedPage = 0
        hasMore = true
        if (gridState.firstVisibleItemIndex > 0) {
            gridState.scrollToItem(0)
        }
        if (queryChangedOnly) delay(320)
        val searchScope = this
        var finished = false
        try {
            val fetched = withContext(Dispatchers.IO) {
                model.sources.browse(filter, prefs.priority, page = 0) { partial ->
                    searchScope.launch(Dispatchers.Main.immediate) {
                        if (!finished) results = partial
                    }
                }
            }
            finished = true
            results = fetched
            hasMore = fetched.size >= 12
        } catch (e: Exception) {
            finished = true
            if (e is CancellationException) throw e
            if (e is VerificationRequired) {
                model.challenge.value = Challenge(e.url) { attempt++ }
            }
            error = e.message ?: "Источник не отвечает"
        } finally {
            finished = true
            loading = false
        }
    }

    // Load next page smoothly when reaching near the bottom of the 2-column grid
    val shouldLoadMore = !loading && !loadingMore && hasMore && results.isNotEmpty()
    LaunchedEffect(gridState, shouldLoadMore, filter, loadedPage) {
        if (!shouldLoadMore) return@LaunchedEffect
        snapshotFlow {
            val lastVisible = gridState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            val total = gridState.layoutInfo.totalItemsCount
            total > 0 && lastVisible >= total - 4
        }.distinctUntilChanged().collect { nearEnd ->
            if (!nearEnd || loadingMore || !hasMore) return@collect
            loadingMore = true
            try {
                val nextPage = loadedPage + 1
                val more = withContext(Dispatchers.IO) {
                    model.sources.browse(filter, prefs.priority, page = nextPage)
                }
                val existingKeys = results.mapTo(hashSetOf()) { it.key }
                val fresh = more.filterNot { it.key in existingKeys }
                if (fresh.isEmpty()) {
                    hasMore = false
                } else {
                    results = results + fresh
                    loadedPage = nextPage
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                hasMore = false
            } finally {
                loadingMore = false
            }
        }
    }

    val imeBottomPx = WindowInsets.ime.getBottom(density)
    val navBottomPx = WindowInsets.navigationBars.getBottom(density)
    val imeVisible = imeBottomPx > navBottomPx
    val dockClearance by animateDpAsState(
        targetValue = if (imeVisible) 10.dp else 82.dp,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium),
        label = "searchBarDockClearance"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .nestedScroll(nestedScrollConnection)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            // Minimal top strip: Back + flat tabular-nums result count & sort + quiet "Сбросить" (ZERO quick-tags strip!)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Square(R.drawable.ic_arrow_back, "Назад") {
                    focusManager.clearFocus()
                    onBack()
                }
                val summary = if (loading && results.isEmpty()) {
                    "Поиск…"
                } else {
                    val effectiveSort = if (filter.query.isNotBlank() && filter.sort == CatalogSort.POPULAR) {
                        CatalogSort.RELEVANCE.label
                    } else {
                        filter.sort.label
                    }
                    "${titlesCountLabel(results.size)} · $effectiveSort"
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                    color = C.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                if (filter.isActive) {
                    TextButton(
                        onClick = { onFilterChange(SearchFilter()) },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text("Сбросить", style = MaterialTheme.typography.labelLarge, color = C.primary)
                    }
                }
            }

            if (loading && results.isNotEmpty()) {
                LinearWavyProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp)
                )
            }

            // 100% pure unobstructed 2-column 2:3 cover grid
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    loading && results.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LoadingIndicator()
                        }
                    }
                    error != null && results.isEmpty() -> {
                        Box(Modifier.padding(16.dp)) {
                            Notice(error!!) { attempt++ }
                        }
                    }
                    results.isEmpty() -> {
                        Empty("Ничего не найдено. Попробуй изменить запрос или фильтры.")
                    }
                    else -> {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            state = gridState,
                            modifier = Modifier.fillMaxSize(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalArrangement = Arrangement.spacedBy(16.dp),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 6.dp,
                                bottom = 168.dp
                            )
                        ) {
                            items(results, key = Manga::key) { manga ->
                                CoverGridCard(
                                    manga = manga,
                                    onClick = {
                                        focusManager.clearFocus()
                                        ops.open(manga)
                                    }
                                )
                            }
                            if (loadingMore) {
                                item(span = { GridItemSpan(maxLineSpan) }, key = "search-loading-more") {
                                    Box(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        LoadingIndicator(Modifier.size(28.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Floating Bottom Search + Filters Bar (auto-hides on scroll down, reappears on scroll up!)
        AnimatedVisibility(
            visible = barVisible,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(start = 16.dp, end = 16.dp, bottom = dockClearance),
            enter = fadeIn(spring(stiffness = Spring.StiffnessMedium)) +
                slideInVertically(
                    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
                ) { it },
            exit = fadeOut(spring(stiffness = Spring.StiffnessMedium)) +
                slideOutVertically(
                    spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
                ) { it }
        ) {
            BottomSearchBar(
                query = filter.query,
                activeFilterCount = filter.activeFilterCount,
                interactionSource = inputInteraction,
                focused = inputFocused,
                onQueryChange = { q -> onFilterChange(filter.copy(query = q)) },
                onSubmit = {
                    focusManager.clearFocus()
                    submitTick++
                },
                onOpenFilters = {
                    focusManager.clearFocus()
                    onOpenFilters()
                }
            )
        }
    }
}

@Composable
private fun BottomSearchBar(
    query: String,
    activeFilterCount: Int,
    interactionSource: MutableInteractionSource,
    focused: Boolean,
    onQueryChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onOpenFilters: () -> Unit
) {
    val shape = RoundedCornerShape(24.dp)
    Surface(
        shape = shape,
        color = C.surfaceContainerHigh.copy(alpha = 0.97f),
        shadowElevation = 8.dp,
        modifier = Modifier
            .fillMaxWidth()
            .then(if (focused) Modifier.border(2.dp, C.primary, shape) else Modifier)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Symbol(R.drawable.ic_search, null, size = 20, color = C.onSurfaceVariant)
            BasicTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.weight(1f),
                singleLine = true,
                interactionSource = interactionSource,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = C.onSurface),
                cursorBrush = SolidColor(C.primary),
                decorationBox = { field ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                text = "Найти мангу, автора…",
                                style = MaterialTheme.typography.bodyMedium,
                                color = C.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        field()
                    }
                }
            )
            if (query.isNotEmpty()) {
                IconButton(onClick = { onQueryChange("") }, modifier = Modifier.size(32.dp)) {
                    Symbol(R.drawable.ic_close, "Очистить запрос", size = 18, color = C.onSurfaceVariant)
                }
            }

            // Distinct M3E Square/Tonal Filter button with numeric count ONLY when activeFilterCount > 0
            val hasFilters = activeFilterCount > 0
            val btnBg by animateColorAsState(
                targetValue = if (hasFilters) C.primaryContainer else C.surfaceContainerHighest,
                label = "filterBtnBg"
            )
            val btnFg = if (hasFilters) C.onPrimaryContainer else C.onSurface
            Row(
                modifier = Modifier
                    .height(40.dp)
                    .widthIn(min = 42.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(btnBg)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = LocalIndication.current,
                        role = Role.Button,
                        onClick = onOpenFilters
                    )
                    .padding(horizontal = if (hasFilters) 12.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Symbol(R.drawable.ic_tune, if (hasFilters) null else "Фильтры", size = 18, color = btnFg)
                if (hasFilters) {
                    Text(
                        text = activeFilterCount.toString(),
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = btnFg,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun CatalogFilterSheet(
    initial: SearchFilter,
    onDismiss: () -> Unit,
    onApply: (SearchFilter) -> Unit
) {
    val model = vm
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var draft by remember(initial) { mutableStateOf(initial) }

    val sortOptions = remember {
        listOf(
            CatalogSort.POPULAR,
            CatalogSort.RATING,
            CatalogSort.NEWEST,
            CatalogSort.UPDATED
        )
    }
    val selectedSortIndex = sortOptions.indexOf(draft.sort).let { if (it >= 0) it else 0 }

    val chipColors = FilterChipDefaults.filterChipColors(
        containerColor = C.surfaceContainerHigh,
        labelColor = C.onSurface,
        iconColor = C.onSurfaceVariant,
        selectedContainerColor = C.primaryContainer,
        selectedLabelColor = C.onPrimaryContainer,
        selectedLeadingIconColor = C.onPrimaryContainer
    )

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = C.surface,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 20.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Фильтры каталога",
                    style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.weight(1f)
                )
                Square(R.drawable.ic_close, "Закрыть", action = onDismiss)
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Sort — M3E Connected Button Group with proportional weights so all 4 labels fit cleanly
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterGroupLabel("СОРТИРОВКА")
                    SortConnectedGroup(
                        options = sortOptions,
                        selectedIndex = selectedSortIndex,
                        onSelect = { index -> draft = draft.copy(sort = sortOptions[index]) }
                    )
                }

                // Origin / Type — 8dp M3 Filter Chips
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterGroupLabel("ТИП И ЯЗЫК")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OriginType.entries.forEach { origin ->
                            val selected = origin in draft.origins
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    val next = if (selected) draft.origins - origin else draft.origins + origin
                                    draft = draft.copy(origins = next)
                                },
                                label = { Text(origin.label) },
                                shape = RoundedCornerShape(8.dp),
                                colors = chipColors,
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    borderColor = Color.Transparent,
                                    selectedBorderColor = Color.Transparent
                                ),
                                leadingIcon = if (selected) {
                                    { Symbol(R.drawable.ic_check, size = 15, color = C.onPrimaryContainer) }
                                } else null
                            )
                        }
                    }
                }

                // Publish Status — 8dp M3 Filter Chips
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterGroupLabel("СТАТУС")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PublishStatus.entries.forEach { status ->
                            val selected = status in draft.statuses
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    val next = if (selected) draft.statuses - status else draft.statuses + status
                                    draft = draft.copy(statuses = next)
                                },
                                label = { Text(status.label) },
                                shape = RoundedCornerShape(8.dp),
                                colors = chipColors,
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    borderColor = Color.Transparent,
                                    selectedBorderColor = Color.Transparent
                                ),
                                leadingIcon = if (selected) {
                                    { Symbol(R.drawable.ic_check, size = 15, color = C.onPrimaryContainer) }
                                } else null
                            )
                        }
                    }
                }

                // Canonical Genres — FlowRow of 8dp M3 Filter Chips
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterGroupLabel("ЖАНРЫ")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CANONICAL_GENRES.forEach { genre ->
                            val selected = genre in draft.genres
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    val next = if (selected) draft.genres - genre else draft.genres + genre
                                    draft = draft.copy(genres = next)
                                },
                                label = { Text(genre) },
                                shape = RoundedCornerShape(8.dp),
                                colors = chipColors,
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    borderColor = Color.Transparent,
                                    selectedBorderColor = Color.Transparent
                                ),
                                leadingIcon = if (selected) {
                                    { Symbol(R.drawable.ic_check, size = 15, color = C.onPrimaryContainer) }
                                } else null
                            )
                        }
                    }
                }

                // Sources — 8dp M3 Filter Chips ("Все", "AniList", MangaDex, ReManga, Rawkuma, ...)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterGroupLabel("ИСТОЧНИК")
                    val sourceChoices = remember(model.sources.descriptors) {
                        buildList<Pair<String?, String>> {
                            add(null to "Все")
                            add("anilist" to "AniList")
                            model.sources.descriptors.forEach { d ->
                                add(d.id to d.name)
                            }
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        sourceChoices.forEach { (id, label) ->
                            val selected = draft.sourceId == id
                            FilterChip(
                                selected = selected,
                                onClick = { draft = draft.copy(sourceId = id) },
                                label = { Text(label) },
                                shape = RoundedCornerShape(8.dp),
                                colors = chipColors,
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    borderColor = Color.Transparent,
                                    selectedBorderColor = Color.Transparent
                                ),
                                leadingIcon = if (selected) {
                                    { Symbol(R.drawable.ic_check, size = 15, color = C.onPrimaryContainer) }
                                } else null
                            )
                        }
                    }
                }
            }

            Spacer(Modifier.height(14.dp))

            // Footer: quiet TextButton "Сбросить" + primary pill CTA "Показать"
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TextButton(
                    onClick = { draft = SearchFilter(query = draft.query) },
                    enabled = draft.hasFilters
                ) {
                    Text(
                        text = "Сбросить",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (draft.hasFilters) C.primary else C.onSurfaceVariant.copy(alpha = 0.45f)
                    )
                }

                Button(
                    onClick = { onApply(draft) },
                    shape = RoundedCornerShape(999.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = C.primary,
                        contentColor = C.onPrimary
                    ),
                    contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp)
                ) {
                    val count = draft.activeFilterCount
                    Text(
                        text = if (count > 0) "Показать · $count" else "Показать",
                        style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                        color = C.onPrimary
                    )
                }
            }
        }
    }
}

@Composable
private fun SortConnectedGroup(
    options: List<CatalogSort>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val weights = remember(options) {
        options.map { opt ->
            when (opt) {
                CatalogSort.POPULAR -> 1.18f
                CatalogSort.RATING -> 0.86f
                CatalogSort.NEWEST -> 0.74f
                CatalogSort.UPDATED -> 1.22f
                CatalogSort.RELEVANCE -> 1.15f
            }
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        options.forEachIndexed { i, option ->
            val active = i == selectedIndex
            val outer by animateDpAsState(if (active) 20.dp else 14.dp, spring(), label = "sortCorner$i")
            val start = if (i == 0 || active) outer else 5.dp
            val end = if (i == options.lastIndex || active) outer else 5.dp
            val bg by animateColorAsState(
                targetValue = if (active) C.primaryContainer else C.surfaceContainerHigh,
                label = "sortBg$i"
            )
            val fg = if (active) C.onPrimaryContainer else C.onSurfaceVariant
            Box(
                modifier = Modifier
                    .weight(weights[i])
                    .height(40.dp)
                    .clip(RoundedCornerShape(start, end, end, start))
                    .background(bg)
                    .clickable(role = Role.Button) { onSelect(i) }
                    .padding(horizontal = 4.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = option.label,
                    style = MaterialTheme.typography.labelMedium,
                    color = fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun FilterGroupLabel(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall.copy(
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.7.sp
        ),
        color = C.onSurfaceVariant
    )
}

private fun titlesCountLabel(count: Int): String {
    val mod100 = count % 100
    val mod10 = count % 10
    val word = when {
        mod100 in 11..14 -> "тайтлов"
        mod10 == 1 -> "тайтл"
        mod10 in 2..4 -> "тайтла"
        else -> "тайтлов"
    }
    return "$count $word"
}
