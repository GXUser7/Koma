@file:OptIn(
    ExperimentalMaterial3Api::class,
    ExperimentalMaterial3ExpressiveApi::class,
    ExperimentalLayoutApi::class
)

package app.koma.reader.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import app.koma.reader.Challenge
import app.koma.reader.R
import app.koma.reader.core.CANONICAL_GENRES
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.OriginType
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import app.koma.reader.sources.Sources
import app.koma.reader.sources.VerificationRequired
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal val SearchFilterSaver = Saver<SearchFilter, String>(
    save = { f ->
        JSONObject()
            .put("q", f.query)
            .put("g", JSONArray(f.genres.toList()))
            .put("eg", JSONArray(f.excludedGenres.toList()))
            .put("o", JSONArray(f.origins.map { it.name }))
            .put("st", JSONArray(f.statuses.map { it.name }))
            .put("sort", f.sort.name)
            .put("src", f.sourceId ?: JSONObject.NULL)
            .toString()
    },
    restore = { raw ->
        runCatching {
            val obj = JSONObject(raw)
            fun JSONArray?.toStrings(): List<String> =
                if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).takeIf(String::isNotEmpty) }
            SearchFilter(
                query = obj.optString("q", ""),
                genres = obj.optJSONArray("g").toStrings().toSet(),
                excludedGenres = obj.optJSONArray("eg").toStrings().toSet(),
                origins = obj.optJSONArray("o").toStrings().mapNotNull { runCatching { OriginType.valueOf(it) }.getOrNull() }.toSet(),
                statuses = obj.optJSONArray("st").toStrings().mapNotNull { runCatching { PublishStatus.valueOf(it) }.getOrNull() }.toSet(),
                sort = runCatching { CatalogSort.valueOf(obj.optString("sort", CatalogSort.POPULAR.name)) }
                    .getOrDefault(CatalogSort.POPULAR),
                sourceId = if (obj.isNull("src")) null else obj.optString("src").takeIf(String::isNotBlank)
            )
        }.getOrNull()
    }
)

private class SearchViewModel(sources: Sources, initialFilter: SearchFilter) : ViewModel() {
    val session = SearchSession(viewModelScope) { filter, priority, page, onPartial ->
        val raw = sources.browse(filter, priority, page, onPartial)
        if (raw.isEmpty()) raw else sources.enrichMetadata(raw)
    }
    private val _filter = MutableStateFlow(initialFilter)
    val filter = _filter.asStateFlow()
    fun updateFilter(next: SearchFilter) {
        _filter.value = next
    }
}

@Composable
internal fun DiscoverSearchScreen(initialFilter: SearchFilter, onBack: () -> Unit) {
    val model = vm
    val ops = actions.current
    val prefs by model.settings.collectAsStateWithLifecycle()
    val density = LocalDensity.current
    val focusManager = LocalFocusManager.current
    val gridState = rememberLazyGridState()

    var savedFilter by rememberSaveable(stateSaver = SearchFilterSaver) { mutableStateOf(initialFilter) }
    var showFilterSheet by rememberSaveable { mutableStateOf(false) }
    val searchModel: SearchViewModel = viewModel { SearchViewModel(model.sources, savedFilter) }
    val filter by searchModel.filter.collectAsStateWithLifecycle()
    fun setFilter(next: SearchFilter) {
        savedFilter = next
        searchModel.updateFilter(next)
    }
    val session = searchModel.session
    val request = SearchRequest(filter, prefs.priority, prefs.mirrors)
    val retained by session.results.collectAsStateWithLifecycle()
    val state = retained.takeIf { it.request == request } ?: SearchResults()
    val results = state.items
    val loading = state.loading && state.page < 0
    val loadingMore = state.loading && state.page >= 0
    val error = state.error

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
                        gridState.layoutInfo.totalItemsCount > 0 &&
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

    LaunchedEffect(request) {
        val previous = session.results.value.request
        if (previous != null && previous != request) gridState.requestScrollToItem(0)
        session.search(request)
    }

    // The request runs in the destination scope, independent of the loading indicator.
    LaunchedEffect(gridState, request, state.page) {
        if (!state.hasMore) return@LaunchedEffect
        snapshotFlow {
            val layout = gridState.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()?.index ?: -1
            layout.totalItemsCount >= results.size && last >= results.size - 4
        }.collect { nearEnd ->
            if (nearEnd) session.more(request)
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
    val bottomEdgeTravelPx = with(density) { (dockClearance + 24.dp).roundToPx() } + maxOf(imeBottomPx, navBottomPx)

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
                        onClick = { setFilter(SearchFilter()) },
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

            Box(Modifier.weight(1f).fillMaxWidth()) {
                when {
                    loading && results.isEmpty() -> {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            LoadingIndicator()
                        }
                    }
                    error != null && results.isEmpty() -> {
                        Box(Modifier.padding(16.dp)) {
                            val retryAction: () -> Unit = if (error is VerificationRequired) {
                                { model.challenge.value = Challenge(error.url) { session.retry(error) } }
                            } else {
                                { session.retry(error) }
                            }
                            Notice(error.message ?: "Источник не отвечает", retryAction)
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
                            if (error != null) {
                                item(span = { GridItemSpan(maxLineSpan) }, key = "search-retry") {
                                    val retryAction: () -> Unit = if (error is VerificationRequired) {
                                        { model.challenge.value = Challenge(error.url) { session.retry(error) } }
                                    } else {
                                        { session.retry(error) }
                                    }
                                    Notice(error.message ?: "Не удалось загрузить ещё", retryAction)
                                }
                            } else if (loadingMore) {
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

        AnimatedVisibility(
            visible = barVisible,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars.union(WindowInsets.ime))
                .padding(start = 16.dp, end = 16.dp, bottom = dockClearance),
            enter = slideInVertically(tween(220)) { it + bottomEdgeTravelPx },
            exit = slideOutVertically(tween(180, easing = FastOutLinearInEasing)) { it + bottomEdgeTravelPx }
        ) {
            BottomSearchBar(
                query = filter.query,
                activeFilterCount = filter.activeFilterCount,
                interactionSource = inputInteraction,
                focused = inputFocused,
                onQueryChange = { q -> setFilter(filter.copy(query = q)) },
                onSubmit = {
                    focusManager.clearFocus()
                    gridState.requestScrollToItem(0)
                    session.search(request.copy(filter = filter), force = true)
                },
                onOpenFilters = {
                    focusManager.clearFocus()
                    showFilterSheet = true
                }
            )
        }
    }

    if (showFilterSheet) {
        CatalogFilterSheet(
            initial = filter,
            onDismiss = { showFilterSheet = false },
            onApply = {
                setFilter(it)
                showFilterSheet = false
            }
        )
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
    var draft by rememberSaveable(initial, stateSaver = SearchFilterSaver) { mutableStateOf(initial) }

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
