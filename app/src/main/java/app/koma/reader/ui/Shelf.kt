@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.koma.reader.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkManager
import app.koma.reader.R
import app.koma.reader.Reading
import app.koma.reader.core.displayTitle
import app.koma.reader.core.languageTag
import app.koma.reader.storage.CHECK_NOW
import app.koma.reader.storage.ChapterItem
import app.koma.reader.storage.DownloadTask
import app.koma.reader.storage.LibraryItem
import app.koma.reader.storage.TaskLiveInfo
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal enum class LibraryFilter(val baseLabel: String) {
    ALL("Все"),
    READING("Читаю"),
    UNREAD("Новые"),
    DOWNLOADED("CBZ"),
    COMPLETED("Завершено")
}

internal enum class LibrarySort(val label: String) {
    RECENT("Недавние"),
    TITLE("По алфавиту"),
    UNREAD("По новым"),
    DOWNLOADED("По CBZ")
}

internal fun filterAndSortLibrary(
    all: List<LibraryItem>,
    filter: LibraryFilter,
    sort: LibrarySort,
    query: String,
    deviceLang: String = java.util.Locale.getDefault().language
): List<LibraryItem> {
    val q = query.trim()
    val pool = if (filter == LibraryFilter.DOWNLOADED) all else all.filter { it.inLibrary }
    val filtered = pool.filter { item ->
        val matchesQuery = q.isEmpty() ||
            item.manga.title.contains(q, ignoreCase = true) ||
            item.manga.displayTitle(deviceLang).contains(q, ignoreCase = true) ||
            item.manga.aliases.any { it.contains(q, ignoreCase = true) }
        matchesQuery && when (filter) {
            LibraryFilter.ALL -> true
            LibraryFilter.READING -> item.lastRead > 0 && item.status == "CURRENT"
            LibraryFilter.UNREAD -> item.unread > 0
            LibraryFilter.DOWNLOADED -> item.downloaded > 0
            LibraryFilter.COMPLETED -> item.status == "COMPLETED"
        }
    }
    return when (sort) {
        LibrarySort.RECENT -> filtered.sortedWith(
            compareByDescending<LibraryItem> { it.lastRead }
                .thenByDescending { it.unread }
                .thenBy { it.manga.displayTitle(deviceLang).lowercase() }
        )
        LibrarySort.TITLE -> filtered.sortedBy { it.manga.displayTitle(deviceLang).lowercase() }
        LibrarySort.UNREAD -> filtered.sortedWith(
            compareByDescending<LibraryItem> { it.unread }.thenByDescending { it.lastRead }
        )
        LibrarySort.DOWNLOADED -> filtered.sortedWith(
            compareByDescending<LibraryItem> { it.downloaded }.thenByDescending { it.lastRead }
        )
    }
}

internal data class MangaUpdateGroup(
    val day: LocalDate,
    val mangaKey: String,
    val chapters: List<ChapterItem>
)

internal fun groupUpdatesByDayAndManga(
    feed: List<ChapterItem>,
    followedKeys: Set<String>,
    zone: ZoneId = ZoneId.systemDefault()
): List<Pair<LocalDate, List<MangaUpdateGroup>>> {
    val byDay = feed
        .filter { it.mangaKey in followedKeys }
        .groupBy { Instant.ofEpochMilli(it.added).atZone(zone).toLocalDate() }
        .toList()
        .sortedByDescending { it.first }

    return byDay.map { (day, entries) ->
        val grouped = linkedMapOf<String, MutableList<ChapterItem>>()
        for (entry in entries) {
            grouped.getOrPut(entry.mangaKey) { mutableListOf() }.add(entry)
        }
        val groups = grouped.map { (mangaKey, list) ->
            val ordered = list.sortedWith(
                compareByDescending<ChapterItem> { it.chapter.number }.thenByDescending { it.added }
            )
            MangaUpdateGroup(day = day, mangaKey = mangaKey, chapters = ordered)
        }
        day to groups
    }
}

internal fun chapterRangeSummary(chapters: List<ChapterItem>): String {
    if (chapters.isEmpty()) return ""
    if (chapters.size == 1) {
        val ch = chapters.single().chapter
        return meta(ch.caption(), ch.title.takeIf { it.isNotBlank() })
    }
    val minNum = chapters.minOf { it.chapter.number }
    val maxNum = chapters.maxOf { it.chapter.number }
    val range = if (minNum == maxNum) "Гл. ${maxNum.short()}" else "Гл. ${minNum.short()}–${maxNum.short()}"
    val suffix = when {
        chapters.size % 100 in 11..14 -> "${chapters.size} новых"
        chapters.size % 10 == 1 -> "${chapters.size} новая"
        chapters.size % 10 in 2..4 -> "${chapters.size} новые"
        else -> "${chapters.size} новых"
    }
    return "$range · $suffix"
}

private fun titlesPhrase(n: Int): String = when {
    n % 100 in 11..14 -> "$n тайтлов"
    n % 10 == 1 -> "$n тайтл"
    n % 10 in 2..4 -> "$n тайтла"
    else -> "$n тайтлов"
}

private fun chaptersPhrase(n: Int): String = when {
    n % 100 in 11..14 -> "$n глав"
    n % 10 == 1 -> "$n глава"
    n % 10 in 2..4 -> "$n главы"
    else -> "$n глав"
}

@Composable
fun Library() {
    val model = vm
    val ops = actions.current
    val all by model.books.collectAsStateWithLifecycle()
    val books = remember(all) { all.filter { it.inLibrary } }
    val last = remember(books) { books.firstOrNull { it.chapterKey.isNotBlank() } }
    val unreadTotal = remember(books) { books.sumOf { it.unread } }
    val downloadedCount = remember(all) { all.count { it.downloaded > 0 } }

    var filterIdx by rememberSaveable { mutableIntStateOf(0) }
    var sortIdx by rememberSaveable { mutableIntStateOf(0) }
    var listMode by rememberSaveable { mutableStateOf(false) }
    var search by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var sortMenuOpen by remember { mutableStateOf(false) }

    val activeFilter = LibraryFilter.entries[filterIdx.coerceIn(0, LibraryFilter.entries.lastIndex)]
    val activeSort = LibrarySort.entries[sortIdx.coerceIn(0, LibrarySort.entries.lastIndex)]

    val shown = remember(all, activeFilter, activeSort, search, query) {
        filterAndSortLibrary(
            all = all,
            filter = activeFilter,
            sort = activeSort,
            query = if (search) query else ""
        )
    }

    val headerMeta = meta(
        titlesPhrase(books.size),
        downloadedCount.takeIf { it > 0 }?.let { "$it скачано" },
        unreadTotal.takeIf { it > 0 }?.let { "$it новых" }
    )

    LazyVerticalGrid(
        columns = GridCells.Fixed(if (listMode) 1 else 3),
        modifier = Modifier
            .fillMaxSize()
            .safeDrawingPadding(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 112.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }, key = "library-header") {
            Column {
                Heading("Полка", headerMeta) {
                    Square(
                        id = if (search) R.drawable.ic_close else R.drawable.ic_search,
                        text = if (search) "Закрыть поиск" else "Поиск по полке"
                    ) {
                        search = !search
                        if (!search) query = ""
                    }
                    Square(R.drawable.ic_settings, "Настройки", action = ops.settings)
                }

                if (search) {
                    Search(query, "Найти на полке", { query = it })
                    Spacer(Modifier.height(10.dp))
                } else if (last != null) {
                    ContinueHero(last)
                    Spacer(Modifier.height(10.dp))
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp)
                ) {
                    LibraryFilter.entries.forEachIndexed { idx, entry ->
                        val chipLabel = when (entry) {
                            LibraryFilter.UNREAD -> if (unreadTotal > 0) "${entry.baseLabel} · $unreadTotal" else entry.baseLabel
                            LibraryFilter.DOWNLOADED -> if (downloadedCount > 0) "${entry.baseLabel} · $downloadedCount" else entry.baseLabel
                            else -> entry.baseLabel
                        }
                        val selected = filterIdx == idx
                        ExpressiveChip(
                            label = chipLabel,
                            selected = selected,
                            onClick = { filterIdx = idx }
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Box(Modifier.width(172.dp)) {
                        Connected(
                            labels = listOf("Сетка", "Список"),
                            selected = setOf(if (listMode) 1 else 0),
                            icons = listOf(R.drawable.ic_grid_view, R.drawable.ic_view_agenda)
                        ) { idx ->
                            listMode = idx == 1
                        }
                    }
                    Box {
                        Link(activeSort.label, R.drawable.ic_sort) { sortMenuOpen = true }
                        DropdownMenu(
                            expanded = sortMenuOpen,
                            onDismissRequest = { sortMenuOpen = false }
                        ) {
                            LibrarySort.entries.forEachIndexed { idx, option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    leadingIcon = if (idx == sortIdx) ({ Symbol(R.drawable.ic_check, size = 16, color = C.primary) }) else null,
                                    onClick = {
                                        sortIdx = idx
                                        sortMenuOpen = false
                                    }
                                )
                            }
                        }
                    }
                }

                if (shown.isEmpty()) {
                    Empty(
                        if (books.isEmpty()) "Добавь мангу из обзора или импортируй книгу во вкладке «Офлайн»."
                        else "Здесь пока нет книг"
                    )
                }
            }
        }

        if (listMode) {
            items(shown.size, key = { idx -> "list-${shown[idx].key}" }) { idx ->
                val item = shown[idx]
                LibraryListRow(item = item, index = idx, size = shown.size)
            }
        } else {
            items(shown, key = LibraryItem::key) { item ->
                LibraryGridCard(item = item)
            }
        }
    }
}

@Composable
private fun ContinueHero(item: LibraryItem) {
    val model = vm
    val ops = actions.current
    val chapter by produceState<ChapterItem?>(null, item.chapterKey, item.page) {
        value = model.dao.chapter(item.chapterKey)
    }
    chapter?.let { entry ->
        val autoRuActive = effectiveAutoRu(item.autoRu, entry.chapter.language)
        val resume = { ops.read(Reading(item.manga, entry.copy(page = item.page), autoRuActive)) }
        val langNote = if (autoRuActive) "${entry.chapter.language.uppercase()} → RU" else entry.chapter.language.uppercase()
        val extraNote = meta(
            if (entry.downloaded) "CBZ" else null,
            item.unread.takeIf { it > 0 }?.let { "$it новые" }
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(C.surfaceContainer)
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(C.primaryContainer.copy(alpha = 0.50f), C.surfaceContainer)
                    )
                )
                .clickable(onClick = resume)
                .padding(13.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Cover(
                    m = item.manga,
                    modifier = Modifier
                        .size(60.dp, 86.dp)
                        .clip(RoundedCornerShape(13.dp))
                )
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Text(
                        text = "СЕЙЧАС ЧИТАЕШЬ",
                        style = MaterialTheme.typography.labelSmall,
                        color = C.primary
                    )
                    Name(item.manga.displayTitle())
                    Meta(
                        meta(
                            entry.chapter.caption(),
                            if (item.count > 0) "Стр. ${item.page + 1} / ${item.count}" else null,
                            langNote
                        ),
                        lines = 1
                    )
                    if (item.count > 0) {
                        LinearProgressIndicator(
                            progress = { ((item.page + 1f) / item.count).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 3.dp)
                                .height(4.dp)
                                .clip(RoundedCornerShape(2.dp)),
                            trackColor = C.surfaceContainerHighest,
                            drawStopIndicator = {}
                        )
                    }
                    Row(
                        modifier = Modifier.padding(top = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = resume,
                            shape = RoundedCornerShape(999.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                            modifier = Modifier.height(34.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = C.primary,
                                contentColor = C.onPrimary
                            )
                        ) {
                            Symbol(R.drawable.ic_play_arrow, null, size = 16, color = C.onPrimary)
                            Spacer(Modifier.width(4.dp))
                            Text("Читать", style = MaterialTheme.typography.labelLarge)
                        }
                        if (extraNote.isNotEmpty()) {
                            Meta(extraNote, lines = 1)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryGridCard(item: LibraryItem) {
    val model = vm
    val ops = actions.current
    val ch by produceState<ChapterItem?>(null, item.chapterKey) {
        if (item.chapterKey.isNotBlank()) value = model.dao.chapter(item.chapterKey)
    }
    Column(
        modifier = Modifier
            .padding(bottom = 12.dp)
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp, bottomStart = 6.dp, bottomEnd = 6.dp))
            .clickable { ops.open(item.manga) }
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.70f)
                .clip(RoundedCornerShape(16.dp))
        ) {
            Cover(item.manga, Modifier.matchParentSize())
            if (item.unread > 0) {
                Text(
                    text = "+${item.unread}",
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp)
                        .background(C.primary, RoundedCornerShape(8.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                    color = C.onPrimary,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
        if (item.count > 0) {
            LinearProgressIndicator(
                progress = { ((item.page + 1f) / item.count).coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp)
                    .height(3.5.dp)
                    .clip(RoundedCornerShape(2.dp)),
                trackColor = C.surfaceContainerHighest,
                drawStopIndicator = {}
            )
        }
        Column(Modifier.padding(start = 2.dp, end = 2.dp, top = 5.dp, bottom = 2.dp)) {
            Text(
                text = item.manga.displayTitle(),
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Meta(
                meta(
                    ch?.chapter?.caption(),
                    ch?.chapter?.language?.uppercase()
                        ?: item.manga.languageTag(model.sourceLanguage(item.manga.sourceId), maxShown = 2)
                        ?: model.label(item.manga.sourceId),
                    if (item.downloaded > 0) "CBZ" else null
                ),
                lines = 1
            )
        }
    }
}

@Composable
private fun LibraryListRow(item: LibraryItem, index: Int, size: Int) {
    val model = vm
    val ops = actions.current
    val ch by produceState<ChapterItem?>(null, item.chapterKey, item.page) {
        if (item.chapterKey.isNotBlank()) value = model.dao.chapter(item.chapterKey)
    }
    val topR = if (index == 0) 20.dp else 8.dp
    val botR = if (index == size - 1) 20.dp else 8.dp
    val resumeOrOpen = {
        val entry = ch
        if (entry != null) {
            ops.read(Reading(item.manga, entry.copy(page = item.page), effectiveAutoRu(item.autoRu, entry.chapter.language)))
        } else {
            ops.open(item.manga)
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 3.dp)
            .clip(RoundedCornerShape(topStart = topR, topEnd = topR, bottomStart = botR, bottomEnd = botR))
            .background(C.surfaceContainer)
            .clickable { ops.open(item.manga) }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Cover(item.manga, Modifier.size(48.dp, 68.dp).clip(RoundedCornerShape(12.dp)))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Name(item.manga.displayTitle())
            Meta(
                meta(
                    ch?.chapter?.caption(),
                    if (item.count > 0) "Стр. ${item.page + 1}/${item.count}" else null,
                    ch?.chapter?.language?.uppercase()
                        ?: item.manga.languageTag(model.sourceLanguage(item.manga.sourceId), maxShown = 2),
                    if (item.downloaded > 0) "CBZ" else null,
                    item.unread.takeIf { it > 0 }?.let { "+$it" }
                ),
                lines = 1
            )
            if (item.count > 0) {
                LinearProgressIndicator(
                    progress = { ((item.page + 1f) / item.count).coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth(0.75f)
                        .padding(top = 2.dp)
                        .height(3.5.dp)
                        .clip(RoundedCornerShape(2.dp)),
                    trackColor = C.surfaceContainerHighest,
                    drawStopIndicator = {}
                )
            }
        }
        Square(R.drawable.ic_play_arrow, "Читать", tonal = true, action = resumeOrOpen)
    }
}

@Composable
fun Updates() {
    val model = vm
    val ops = actions.current
    val ctx = LocalContext.current
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && !ctx.hasNotificationPermission()) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val all by model.books.collectAsStateWithLifecycle()
    val books = remember(all) { all.associateBy { it.key } }
    val followedKeys = remember(all) { all.filter { it.follow }.mapTo(hashSetOf()) { it.key } }
    val feed by remember { model.dao.updates() }.collectAsStateWithLifecycle(emptyList())
    val checked by remember { model.dao.lastCheck() }.collectAsStateWithLifecycle(null)
    val tasks by model.tasks.collectAsStateWithLifecycle()
    val pref by model.settings.collectAsStateWithLifecycle()
    val work by remember { WorkManager.getInstance(model.app).getWorkInfosForUniqueWorkFlow(CHECK_NOW) }
        .collectAsStateWithLifecycle(emptyList())
    val busy = work.any { !it.state.isFinished }

    val dayGroups = remember(feed, followedKeys) {
        groupUpdatesByDayAndManga(feed, followedKeys)
    }
    val followedEntries = remember(dayGroups) {
        dayGroups.flatMap { (_, groups) -> groups.flatMap { it.chapters } }
    }
    val pendingDownloads = remember(followedEntries, tasks) {
        val activeKeys = tasks.mapTo(hashSetOf()) { it.key }
        followedEntries.filter { !it.downloaded && it.key !in activeKeys }
    }
    val freshManga = remember(dayGroups) {
        val seen = hashSetOf<String>()
        buildList {
            for ((_, groups) in dayGroups) {
                for (g in groups) {
                    if (seen.add(g.mangaKey)) add(g)
                }
            }
        }.take(10)
    }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }
    val now = LocalDate.now()

    PullToRefreshBox(
        isRefreshing = busy,
        onRefresh = { if (!busy) model.storage.checkNow() },
        modifier = Modifier.fillMaxSize()
    ) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .safeDrawingPadding(),
            contentPadding = PaddingValues(start = 16.dp, top = 12.dp, end = 16.dp, bottom = 112.dp)
        ) {
            item(key = "updates-header") {
                val subtitle = meta(
                    followedEntries.size.takeIf { it > 0 }?.let { chaptersPhrase(it) },
                    checked?.let { elapsed(it) } ?: "Каждые ${pref.interval} ч",
                    if (pref.wifi) "Wi-Fi" else null
                )
                Heading("Новое", subtitle) {
                    if (pendingDownloads.isNotEmpty()) {
                        Square(R.drawable.ic_download, "Все", label = true) {
                            val needsNotif = pendingDownloads.any { entry ->
                                val book = books[entry.mangaKey]
                                book != null && effectiveAutoRu(book.autoRu, entry.chapter.language)
                            }
                            if (needsNotif) requestNotificationsIfNeeded()
                            model.action {
                                for (entry in pendingDownloads) {
                                    val book = books[entry.mangaKey] ?: continue
                                    val tr = effectiveAutoRu(book.autoRu, entry.chapter.language)
                                    model.storage.enqueue(entry.chapter, translate = tr, now = false)
                                }
                                model.message("В очереди · ${chaptersPhrase(pendingDownloads.size)}")
                            }
                        }
                    }
                    Square(R.drawable.ic_refresh, "Проверить") { if (!busy) model.storage.checkNow() }
                }
                if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 6.dp))
            }

            items(all.filter { it.follow && it.error != null }, key = { "err-${it.key}" }) { item ->
                Notice(meta(item.manga.displayTitle(), item.error)) { ops.open(item.manga) }
            }

            if (dayGroups.isEmpty() && !busy) {
                item(key = "updates-empty") {
                    Empty(
                        if (all.none { it.follow }) "Нажми «Следить» в карточке манги, чтобы видеть новые главы."
                        else "Новых глав пока нет"
                    )
                }
            }

            // 1b "Только что вышли" horizontal poster strip
            if (freshManga.isNotEmpty()) {
                item(key = "updates-fresh-strip") {
                    Column(Modifier.padding(bottom = 4.dp)) {
                        Section("Только что вышли")
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(11.dp),
                            contentPadding = PaddingValues(bottom = 6.dp)
                        ) {
                            items(freshManga, key = { "fresh-${it.mangaKey}" }) { group ->
                                val book = books[group.mangaKey] ?: return@items
                                val lead = group.chapters.lastOrNull { !it.read } ?: group.chapters.first()
                                Column(
                                    modifier = Modifier
                                        .width(96.dp)
                                        .clip(RoundedCornerShape(topStart = 15.dp, topEnd = 15.dp, bottomStart = 6.dp, bottomEnd = 6.dp))
                                        .clickable {
                                            ops.read(
                                                Reading(
                                                    book.manga,
                                                    lead,
                                                    effectiveAutoRu(book.autoRu, lead.chapter.language)
                                                )
                                            )
                                        }
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(2f / 3f)
                                            .clip(RoundedCornerShape(15.dp))
                                    ) {
                                        Cover(book.manga, Modifier.matchParentSize())
                                        Text(
                                            text = "+${group.chapters.size} гл.",
                                            modifier = Modifier
                                                .align(Alignment.TopEnd)
                                                .padding(6.dp)
                                                .background(C.primary, RoundedCornerShape(8.dp))
                                                .padding(horizontal = 6.dp, vertical = 2.dp),
                                            color = C.onPrimary,
                                            style = MaterialTheme.typography.labelSmall
                                        )
                                    }
                                    Spacer(Modifier.height(5.dp))
                                    Text(
                                        text = book.manga.displayTitle(),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = C.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }

            dayGroups.forEach { (day, groups) ->
                item(key = "day-$day") {
                    Section(
                        when (day) {
                            now -> "Сегодня"
                            now.minusDays(1) -> "Вчера"
                            else -> day.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
                        }
                    )
                }
                items(groups, key = { g -> "grp-${g.day}-${g.mangaKey}" }) { group ->
                    val book = books[group.mangaKey] ?: return@items
                    val groupId = "${group.day}:${group.mangaKey}"
                    val isOpen = expanded[groupId] == true
                    val leadEntry = group.chapters.lastOrNull { !it.read } ?: group.chapters.first()
                    val activeTask = group.chapters.firstNotNullOfOrNull { ch -> tasks.find { it.key == ch.key } }
                    val undownloaded = group.chapters.filter { !it.downloaded }
                    val allDownloaded = undownloaded.isEmpty()
                    val needsTranslate = undownloaded.any { effectiveAutoRu(book.autoRu, it.chapter.language) }
                    val primaryLang = leadEntry.chapter.language.uppercase()
                    val latestAdded = group.chapters.maxOf { it.added }
                    val readLead = {
                        ops.read(Reading(book.manga, leadEntry, effectiveAutoRu(book.autoRu, leadEntry.chapter.language)))
                    }

                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = C.surfaceContainer,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(bottom = 8.dp)
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Cover(
                                    m = book.manga,
                                    modifier = Modifier
                                        .size(48.dp, 68.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { ops.open(book.manga) }
                                )
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable {
                                            if (group.chapters.size > 1) expanded[groupId] = !isOpen
                                            else readLead()
                                        },
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Name(book.manga.displayTitle())
                                    Text(
                                        text = chapterRangeSummary(group.chapters),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = C.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Meta(
                                        meta(
                                            primaryLang,
                                            model.label(leadEntry.chapter.sourceId),
                                            if (allDownloaded) "CBZ" else elapsed(latestAdded)
                                        ),
                                        lines = 1
                                    )
                                    if (activeTask != null) TaskStatus(activeTask)
                                }
                                when {
                                    activeTask != null -> TaskControl(activeTask)
                                    allDownloaded -> Square(R.drawable.ic_play_arrow, "Читать", primary = true, action = readLead)
                                    else -> Square(
                                        id = if (needsTranslate) R.drawable.ic_translate else R.drawable.ic_download,
                                        text = if (needsTranslate) "Скачать и перевести" else "Скачать",
                                        tonal = true
                                    ) {
                                        if (needsTranslate) requestNotificationsIfNeeded()
                                        model.action {
                                            for (ch in undownloaded) {
                                                val tr = effectiveAutoRu(book.autoRu, ch.chapter.language)
                                                model.storage.enqueue(ch.chapter, translate = tr, now = undownloaded.size == 1)
                                            }
                                            if (undownloaded.size > 1) {
                                                model.message("В очереди · ${chaptersPhrase(undownloaded.size)}")
                                            }
                                        }
                                    }
                                }
                            }

                            if (group.chapters.size > 1) {
                                AnimatedVisibility(
                                    visible = isOpen,
                                    enter = expandVertically() + fadeIn(),
                                    exit = shrinkVertically() + fadeOut()
                                ) {
                                    Column(Modifier.padding(top = 10.dp)) {
                                        HorizontalDivider(color = C.outlineVariant.copy(alpha = 0.32f))
                                        Spacer(Modifier.height(6.dp))
                                        group.chapters.forEach { entry ->
                                            val tr = effectiveAutoRu(book.autoRu, entry.chapter.language)
                                            val openCh = { ops.read(Reading(book.manga, entry, tr)) }
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(10.dp))
                                                    .clickable(role = Role.Button, onClick = openCh)
                                                    .padding(vertical = 5.dp, horizontal = 4.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                                            ) {
                                                Column(Modifier.weight(1f)) {
                                                    Text(
                                                        text = meta(entry.chapter.caption(), entry.chapter.title.takeIf { it.isNotBlank() }),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = C.onSurface,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    if (entry.downloaded) {
                                                        Meta("CBZ", lines = 1)
                                                    }
                                                }
                                                Link("Читать", action = openCh)
                                            }
                                        }
                                    }
                                }
                                Row(
                                    modifier = Modifier.padding(top = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Link(
                                        text = if (isOpen) "Свернуть" else "Показать все ${chaptersPhrase(group.chapters.size)}",
                                        action = { expanded[groupId] = !isOpen }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

internal data class TaskStatusDisplay(
    val text: String,
    val showProgressBar: Boolean = false,
    val indeterminate: Boolean = false,
    val progress: Float = 0f,
    val isError: Boolean = false
)

internal fun resolveTaskStatusDisplay(
    task: DownloadTask,
    waitingForCharger: Boolean,
    live: TaskLiveInfo?
): TaskStatusDisplay = when (task.state) {
    "ERROR" -> TaskStatusDisplay(
        text = task.error ?: "Ошибка",
        isError = true
    )
    "PAUSED" -> TaskStatusDisplay(text = "На паузе")
    "QUEUED" -> TaskStatusDisplay(text = if (waitingForCharger) "Ждёт зарядку" else "В очереди")
    else -> {
        val clamped = task.progress.coerceIn(0f, 1f)
        val pct = (100 * clamped).toInt()
        val liveText = live?.text?.trim().orEmpty()
        val indeterminate = live?.indeterminate ?: (clamped <= 0f)
        val baseText = liveText.ifEmpty {
            if (task.state == "TRANSLATING") "Перевод RU" else "Скачивание"
        }
        val text = if (!indeterminate && '%' !in baseText) {
            meta(baseText, "$pct%")
        } else {
            baseText
        }
        TaskStatusDisplay(
            text = text,
            showProgressBar = true,
            indeterminate = indeterminate,
            progress = clamped
        )
    }
}

@Composable
fun TaskStatus(task: DownloadTask) {
    val model = vm
    val prefs by model.settings.collectAsStateWithLifecycle()
    val live by remember(task.key) {
        model.storage.liveTaskInfo.map { it[task.key] }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(model.storage.liveTaskInfo.value[task.key])
    val waitingForCharger = remember(task, prefs.charging) {
        model.storage.isTaskWaitingForCharger(task)
    }
    val display = resolveTaskStatusDisplay(
        task = task,
        waitingForCharger = waitingForCharger,
        live = live
    )
    if (display.isError) {
        Text(display.text, color = C.error, style = MaterialTheme.typography.bodySmall, maxLines = 3)
    } else {
        Meta(display.text)
        if (display.showProgressBar) {
            if (display.indeterminate) {
                LinearWavyProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
            } else {
                LinearWavyProgressIndicator(
                    progress = { display.progress },
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                )
            }
        }
    }
}

@Composable
fun TaskControl(task: DownloadTask) {
    val model = vm
    val ctx = LocalContext.current
    val prefs by model.settings.collectAsStateWithLifecycle()
    val waitingForCharger = remember(task, prefs.charging) {
        model.storage.isTaskWaitingForCharger(task)
    }
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun requestNotificationsIfNeeded() {
        if (task.translate && Build.VERSION.SDK_INT >= 33 && !ctx.hasNotificationPermission()) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        when (task.state) {
            "ERROR" -> Square(R.drawable.ic_refresh, "Повторить", tonal = true) {
                requestNotificationsIfNeeded()
                model.action { model.storage.now(task) }
            }
            "PAUSED" -> Square(R.drawable.ic_play_arrow, "Продолжить", primary = true) {
                requestNotificationsIfNeeded()
                model.action { model.storage.now(task) }
            }
            "QUEUED" -> if (waitingForCharger) {
                Square(R.drawable.ic_play_arrow, "Запустить сейчас", tonal = true) {
                    requestNotificationsIfNeeded()
                    model.action { model.storage.now(task) }
                }
            } else {
                Square(R.drawable.ic_pause, "Пауза", tonal = true) {
                    model.action { model.storage.pause(task) }
                }
            }
            else -> Square(R.drawable.ic_pause, "Пауза", tonal = true) {
                model.action { model.storage.pause(task) }
            }
        }
        Square(R.drawable.ic_close, "Отменить загрузку") {
            model.action { model.storage.cancel(task) }
        }
    }
}
