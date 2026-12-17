@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalLayoutApi::class
)

package app.koma.reader.ui

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.koma.reader.Challenge
import app.koma.reader.R
import app.koma.reader.core.Manga
import app.koma.reader.core.RecommendationShelf
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.displayTitle
import app.koma.reader.core.languageTag
import app.koma.reader.storage.LibraryItem
import coil3.compose.AsyncImage
import coil3.request.crossfade
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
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
fun Discover(openSearch: (SearchFilter) -> Unit) {
    val model = vm
    val ops = actions.current
    val home by model.home.collectAsStateWithLifecycle()
    val library by model.books.collectAsStateWithLifecycle()
    val scroll = rememberLazyListState()
    val feed = home.feed
    val heroItems = feed.hero
    val recommendations = feed.recommendations
    var activeHero by remember { mutableStateOf<Manga?>(null) }
    val shownHero = remember(heroItems, activeHero) {
        activeHero?.let { cur -> heroItems.firstOrNull { it.key == cur.key } } ?: heroItems.firstOrNull()
    }
    val spotlight = remember(feed.hero, feed.shelves, recommendations) {
        val primaryKey = feed.hero.firstOrNull()?.key
        val pool = buildList {
            feed.shelves.forEach { addAll(it.items.take(4)) }
            addAll(recommendations.take(8))
            feed.hero.drop(1).forEach(::add)
        }.filter { it.key != primaryKey }.distinctBy { it.key }
        pool.firstOrNull { it.description.isNotBlank() && it.rating != null }
            ?: pool.firstOrNull { it.description.isNotBlank() }
            ?: pool.firstOrNull { it.rating != null }
            ?: pool.firstOrNull()
    }

    LaunchedEffect(scroll, recommendations.size, feed.hasMore, home.loading) {
        if (home.loading || !feed.hasMore) return@LaunchedEffect
        snapshotFlow {
            val layout = scroll.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
            last >= 0 && last >= layout.totalItemsCount - 6
        }.collect { nearEnd ->
            if (nearEnd) model.loadMore()
        }
    }

    PullToRefreshBox(
        isRefreshing = home.refreshing,
        onRefresh = { model.refresh() },
        modifier = Modifier.fillMaxSize()
    ) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val heroTopSpacer = (maxHeight * 0.085f).coerceIn(36.dp, 84.dp)
            AmbientHeroGlow(shownHero, isSystemInDarkTheme())
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding(),
                state = scroll,
                contentPadding = PaddingValues(top = 12.dp, bottom = 112.dp)
            ) {
                // 1c Editorial Home header: "Обзор" + Settings (Search is right under thumb in 1c Context FAB)
                item(key = "home-header") {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp)
                            .padding(bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("Обзор", style = MaterialTheme.typography.headlineMedium)
                        Square(R.drawable.ic_settings, "Настройки", action = ops.settings)
                    }
                }

                if (heroItems.isNotEmpty()) {
                    item(key = "home-hero") {
                        Spacer(Modifier.height(heroTopSpacer))
                        CenteredHeroCarousel(
                            books = heroItems,
                            library = library,
                            onActiveCoverChanged = { activeHero = it },
                            onOpen = { ops.open(it) },
                            onToggleBookmark = { manga, currentlySaved ->
                                model.action {
                                    if (currentlySaved) {
                                        val existing = library.firstOrNull {
                                            it.key == manga.key ||
                                                (manga.anilistId != null && it.manga.anilistId == manga.anilistId) ||
                                                (manga.malId != null && it.manga.malId == manga.malId)
                                        }
                                        if (existing != null) {
                                            model.dao.save(existing.copy(inLibrary = false))
                                            model.message("Убрано с полки")
                                        }
                                    } else {
                                        val resolved = model.resolve(manga)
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
                } else if (home.loading && feed.isEmpty) {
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

                if (!home.loading && !feed.isEmpty && feed.verificationUrl != null) {
                    item(key = "home-verify") {
                        Box(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                            Notice("Один из источников требует проверки в браузере") {
                                model.challenge.value = Challenge(feed.verificationUrl) { model.refresh() }
                            }
                        }
                    }
                }

                if (spotlight != null) {
                    item(key = "home-spotlight") {
                        EditorialSpotlightSection(
                            manga = spotlight,
                            onOpen = { ops.open(spotlight) }
                        )
                    }
                }

                items(feed.shelves, key = { "shelf-${it.id}" }) { shelf ->
                    CoverShelfRow(
                        shelf = shelf,
                        onOpen = ops.open,
                        onSeeAll = shelf.seeAllFilter?.let { filter -> { openSearch(filter) } }
                    )
                }

                if (recommendations.isNotEmpty()) {
                    item(key = "recommendations-header") {
                        ShelfHeader(
                            title = "Рекомендации",
                            subtitle = "",
                            onSeeAll = null,
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    }
                    items(
                        count = (recommendations.size + 1) / 2,
                        key = { row -> "recommendations-${recommendations[2 * row].key}" },
                        contentType = { "covers" }
                    ) { row ->
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            for (i in 0..1) {
                                val manga = recommendations.getOrNull(2 * row + i)
                                if (manga == null) Spacer(Modifier.weight(1f))
                                else CoverGridCard(manga, { ops.open(manga) }, Modifier.weight(1f))
                            }
                        }
                    }
                }

                if (home.loadingMore || home.loading && !feed.isEmpty && !home.refreshing) {
                    item(key = "loading-more") {
                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                            LoadingIndicator(Modifier.size(32.dp))
                        }
                    }
                } else if (!home.loading && (feed.isEmpty || feed.canRetry)) {
                    item(key = "home-retry") {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            if (feed.isEmpty) {
                                val errorText = feed.errors.values.distinct().joinToString(" · ")
                                    .ifBlank { "Не удалось загрузить подборки" }
                                Notice(errorText) {
                                    val url = feed.verificationUrl
                                    if (url != null) {
                                        model.challenge.value = Challenge(url) { model.refresh() }
                                    } else {
                                        model.refresh()
                                    }
                                }
                            } else {
                                Link("Загрузить ещё", R.drawable.ic_refresh) { model.loadMore(retry = true) }
                            }
                        }
                    }
                }
            }
        }
    }
}
@Composable
private fun AmbientHeroGlow(manga: Manga?, dark: Boolean) {
    val surface = C.surface
    val fallbackTint = C.primaryContainer.copy(alpha = if (dark) 0.24f else 0.16f)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(520.dp)
    ) {
        if (Build.VERSION.SDK_INT >= 31 && manga != null && manga.cover.isNotBlank()) {
            val cover = coverModel(manga)
            val glowModel = remember(cover) { cover.newBuilder().crossfade(280).build() }
            AsyncImage(
                model = glowModel,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().blur(48.dp).alpha(if (dark) 0.28f else 0.18f)
            )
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
    onActiveCoverChanged: (Manga) -> Unit,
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
                books.getOrNull(idx)?.let(onActiveCoverChanged)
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
                (activeBook.anilistId != null && it.manga.anilistId == activeBook.anilistId) ||
                (activeBook.malId != null && it.manga.malId == activeBook.malId))
        }

        // Caption, metadata & primary CTA cleanly BELOW the cover
        AnimatedContent(
            targetState = activeIndex to activeBook,
            transitionSpec = {
                if (targetState.first == initialState.first) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else {
                    val direction = if (targetState.first > initialState.first) 1 else -1
                    slideInHorizontally(tween(200)) { it * direction } togetherWith
                        slideOutHorizontally(tween(200)) { -it * direction }
                }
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
                val langTag = book.languageTag(model.sourceLanguage(book.sourceId), maxShown = 3)
                val rankLine = buildString {
                    append("НА ПИКЕ СЕГОДНЯ · #")
                    append(idx + 1)
                    book.rating?.let {
                        append(" · ")
                        append("%.1f".format(it))
                    }
                    langTag?.let {
                        append(" · ")
                        append(it)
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
                    text = book.displayTitle(),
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
private fun EditorialSpotlightSection(
    manga: Manga,
    onOpen: () -> Unit
) {
    val model = vm
    val langTag = manga.languageTag(model.sourceLanguage(manga.sourceId), maxShown = 2)
    val topMeta = meta(manga.rating?.let { "%.1f".format(it) }, langTag)
    val summary = remember(manga.description, manga.genres, manga.year, manga.sourceId) {
        manga.description
            .replace(Regex("""\s+"""), " ")
            .trim()
            .ifBlank {
                meta(
                    manga.genres.take(3).joinToString(" · "),
                    manga.year?.toString(),
                    model.label(manga.sourceId)
                )
            }
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 18.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Выбор дня", style = MaterialTheme.typography.titleLarge)
            if (topMeta.isNotEmpty()) {
                Text(
                    text = topMeta,
                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = C.onSurfaceVariant,
                    maxLines = 1
                )
            }
        }
        Surface(
            shape = RoundedCornerShape(22.dp),
            color = C.surfaceContainer,
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .clickable(onClick = onOpen)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Cover(
                    m = manga,
                    modifier = Modifier
                        .width(84.dp)
                        .height(124.dp)
                        .clip(RoundedCornerShape(14.dp))
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(5.dp)
                ) {
                    Text(
                        text = manga.displayTitle(),
                        style = MaterialTheme.typography.titleMedium,
                        color = C.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (summary.isNotEmpty()) {
                        Text(
                            text = summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = C.onSurfaceVariant,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Spacer(Modifier.height(3.dp))
                    Button(
                        onClick = onOpen,
                        shape = RoundedCornerShape(999.dp),
                        contentPadding = PaddingValues(horizontal = 15.dp, vertical = 0.dp),
                        modifier = Modifier.height(36.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = C.primary,
                            contentColor = C.onPrimary
                        )
                    ) {
                        Symbol(R.drawable.ic_play_arrow, null, size = 16, color = C.onPrimary)
                        Spacer(Modifier.width(5.dp))
                        Text("Открыть", style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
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
internal fun CoverGridCard(
    manga: Manga,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val model = vm
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 6.dp, bottomEnd = 6.dp))
            .clickable(onClick = onClick)
    ) {
        Cover(
            m = manga,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(RoundedCornerShape(16.dp))
        )
        Column(Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp, bottom = 4.dp)) {
            Text(
                text = manga.displayTitle(),
                style = MaterialTheme.typography.titleSmall,
                color = C.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            val langTag = manga.languageTag(model.sourceLanguage(manga.sourceId), maxShown = 2)
            val sub = meta(
                manga.rating?.let { "%.1f".format(it) } ?: manga.year?.toString(),
                langTag,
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
}
