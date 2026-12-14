@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.koma.reader.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.koma.reader.*
import app.koma.reader.R
import app.koma.reader.core.*
import app.koma.reader.storage.*
import coil3.compose.AsyncImage
import kotlinx.coroutines.*

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.grid.*
import androidx.work.WorkManager
import java.time.*
import java.time.format.DateTimeFormatter

@Composable
fun Library() {
    val model = vm
    val ops = actions.current
    val prefs by model.settings.collectAsStateWithLifecycle()
    val all by model.books.collectAsStateWithLifecycle()
    val books = all.filter { it.inLibrary }
    val last = books.firstOrNull { it.chapterKey.isNotBlank() }
    var filter by rememberSaveable { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val shown = (if (filter == 2) all else books).filter {
        (!search || it.manga.title.contains(query, true)) && when (filter) {
            1 -> it.lastRead > 0 && it.status == "CURRENT"
            2 -> it.downloaded > 0
            3 -> it.unread > 0
            else -> true
        }
    }
    LazyVerticalGrid(GridCells.Fixed(prefs.cols), Modifier.fillMaxSize().safeDrawingPadding(),
        horizontalArrangement = Arrangement.spacedBy(10.dp), contentPadding = pagePadding) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Column {
                Heading("Библиотека", meta("Тайтлов · ${books.size}", "Новых глав · ${books.sumOf { it.unread }}")) {
                    Square(if (search) R.drawable.ic_close else R.drawable.ic_search, "Поиск по полке") { search = !search }
                    Square(if (prefs.cols == 3) R.drawable.ic_grid_view else R.drawable.ic_view_agenda,
                        "Показать в ${5 - prefs.cols} колонки") { model.configure { it.copy(cols = 5 - it.cols) } }
                }
                if (search) Search(query, "Найти в библиотеке", { query = it })
                else if (last != null) Continue(last)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Все","Читаю","Скачано","Новые").forEachIndexed { i, title ->
                        FilterChip(filter == i, { filter = i }, { Text(title) }, shape = RoundedCornerShape(8.dp),
                            leadingIcon = if (filter == i) ({ Symbol(R.drawable.ic_check, size = 16) }) else null)
                    }
                }
                if (shown.isEmpty()) Empty(if (books.isEmpty()) "Добавь мангу из обзора или импортируй книгу во вкладке «Офлайн»." else "Здесь пока нет книг")
            }
        }
        items(shown, key = LibraryItem::key) { item ->
            val ch by produceState<ChapterItem?>(null, item.chapterKey) {
                if (item.chapterKey.isNotBlank()) value = model.dao.chapter(item.chapterKey)
            }
            Column(Modifier.padding(bottom = 13.dp).clip(RoundedCornerShape(14.dp)).clickable { ops.open(item.manga) }) {
                Box(Modifier.fillMaxWidth().aspectRatio(.71f).clip(RoundedCornerShape(17.dp))) {
                    Cover(item.manga, Modifier.matchParentSize())
                    if (item.unread > 0) Text(item.unread.toString(),
                        Modifier.align(Alignment.TopEnd).padding(6.dp).background(C.primary, RoundedCornerShape(9.dp))
                            .padding(horizontal = 7.dp, vertical = 3.dp), color = C.onPrimary, style = MaterialTheme.typography.labelMedium)
                    if (item.count > 0) LinearProgressIndicator(progress = { (item.page+1f) / item.count },
                        modifier = Modifier.align(Alignment.BottomCenter).padding(7.dp).fillMaxWidth().height(4.dp),
                        trackColor = Color.Black.copy(.45f), drawStopIndicator = {})
                }
                Spacer(Modifier.height(4.dp))
                Text(item.manga.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Meta(meta(ch?.chapter?.caption(), ch?.chapter?.language?.uppercase() ?: model.label(item.manga.sourceId)), 1)
            }
        }
    }
}

@Composable
private fun Continue(item: LibraryItem) {
    val model = vm
    val ops = actions.current
    val chapter by produceState<ChapterItem?>(null, item.chapterKey, item.page) { value = model.dao.chapter(item.chapterKey) }
    chapter?.let { entry ->
        val resume = { ops.read(Reading(item.manga, entry.copy(page = item.page), item.autoRu)) }
        Segment(0, 1, item.manga, resume) {
            Column(Modifier.weight(1f)) {
                Text("ПРОДОЛЖИТЬ", style = MaterialTheme.typography.labelSmall, color = C.primary)
                Name(meta(item.manga.title, entry.chapter.caption()))
                Meta(meta("Стр. ${item.page + 1} из ${item.count}", entry.chapter.language.uppercase()))
            }
            Square(R.drawable.ic_play_arrow, "Продолжить", primary = true, action = resume)
        }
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
    val books = all.associateBy { it.key }
    val feed by remember { model.dao.updates() }.collectAsStateWithLifecycle(emptyList())
    val checked by remember { model.dao.lastCheck() }.collectAsStateWithLifecycle(null)
    val tasks by model.tasks.collectAsStateWithLifecycle()
    val pref by model.settings.collectAsStateWithLifecycle()
    val work by remember { WorkManager.getInstance(model.app).getWorkInfosForUniqueWorkFlow(CHECK_NOW) }
        .collectAsStateWithLifecycle(emptyList())
    val busy = work.any { !it.state.isFinished }
    val days = feed.filter { books[it.mangaKey]?.follow == true }.groupBy {
        Instant.ofEpochMilli(it.added).atZone(ZoneId.systemDefault()).toLocalDate()
    }
    val now = LocalDate.now()
    LazyColumn(Modifier.fillMaxSize().safeDrawingPadding(), contentPadding = pagePadding) {
        item {
            Heading("Новое", meta(checked?.let { "Проверено ${elapsed(it)}" } ?: "Каждые ${pref.interval} ч",
                if (pref.wifi) "Wi-Fi" else null)) {
                Square(R.drawable.ic_refresh, "Проверить", label = true) { if (!busy) model.storage.checkNow() }
            }
            if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
        }
        items(all.filter { it.follow && it.error != null }) { item ->
            Notice(meta(item.manga.title, item.error)) { ops.open(item.manga) }
        }
        if (days.isEmpty() && !busy) item {
            Empty(if (all.none { it.follow }) "Нажми «Следить» в карточке манги, чтобы видеть новые главы." else "Новых глав пока нет")
        }
        days.forEach { (day, entries) ->
            item { Section(when (day) {
                now -> "Сегодня"
                now.minusDays(1) -> "Вчера"
                else -> day.format(DateTimeFormatter.ofPattern("dd.MM.yyyy"))
            }) }
            itemsIndexed(entries, key = { _, it -> it.key }) { i, entry ->
                val book = books.getValue(entry.mangaKey)
                val task = tasks.find { it.key == entry.key }
                val read = { ops.read(Reading(book.manga, entry, book.autoRu)) }
                Segment(i, entries.size, book.manga, read) {
                    Column(Modifier.weight(1f)) {
                        Name(book.manga.title)
                        Meta(meta(entry.chapter.caption(), entry.chapter.language.uppercase(),
                            if (entry.downloaded) "CBZ" else elapsed(entry.added)))
                        if (task != null) TaskStatus(task)
                    }
                    when {
                        task != null -> TaskControl(task)
                        entry.downloaded -> Square(R.drawable.ic_play_arrow, "Читать", action = read)
                        else -> Square(
                            R.drawable.ic_download,
                            if (book.autoRu && !entry.chapter.language.equals("ru", true)) "Скачать и перевести" else "Скачать"
                        ) {
                            if (book.autoRu && !entry.chapter.language.equals("ru", true)) requestNotificationsIfNeeded()
                            model.action { model.storage.enqueue(entry.chapter, translate = book.autoRu, now = true) }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TaskStatus(task: DownloadTask) {
    val model = vm
    val prefs by model.settings.collectAsStateWithLifecycle()
    val waitingForCharger = remember(task, prefs.charging) {
        model.storage.isTaskWaitingForCharger(task)
    }
    when (task.state) {
        "ERROR" -> Text(task.error ?: "Ошибка", color = C.error, style = MaterialTheme.typography.bodySmall, maxLines = 3)
        "PAUSED" -> Meta("На паузе")
        "QUEUED" -> Meta(if (waitingForCharger) "Ждёт зарядку" else "В очереди")
        else -> {
            Meta(meta(if (task.state == "TRANSLATING") "Перевод RU" else "Скачивание", "${(100 * task.progress).toInt()}%"))
            LinearWavyProgressIndicator(progress = { task.progress }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp))
        }
    }
}

@Composable
fun TaskControl(task: DownloadTask) {
    val model = vm
    val ctx = LocalContext.current
    val notifPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun requestNotificationsIfNeeded() {
        if (task.translate && Build.VERSION.SDK_INT >= 33 && !ctx.hasNotificationPermission()) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    when (task.state) {
        "ERROR" -> Link("Повторить", R.drawable.ic_refresh) {
            requestNotificationsIfNeeded()
            model.action { model.storage.now(task) }
        }
        "QUEUED", "PAUSED" -> Link("Сейчас", R.drawable.ic_play_arrow) {
            requestNotificationsIfNeeded()
            model.action { model.storage.now(task) }
        }
        else -> Square(R.drawable.ic_pause, "Пауза") { model.action { model.storage.pause(task) } }
    }
}

