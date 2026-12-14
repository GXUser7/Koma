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
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.palette.graphics.Palette
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap

@Composable
fun Details(m: Manga) {
    val ctx = LocalContext.current
    val base = C
    val dark = isSystemInDarkTheme()
    val seed by produceState<Color?>(null, m.cover) {
        if (m.cover.isBlank()) return@produceState
        value = withContext(Dispatchers.IO) {
            val request = ImageRequest.Builder(ctx).data(m.cover).size(180).allowHardware(false).build()
            val bmp = ctx.imageLoader.execute(request).image?.toBitmap() ?: return@withContext null
            val palette = Palette.from(bmp).maximumColorCount(18).generate()
            (palette.vibrantSwatch ?: palette.mutedSwatch ?: palette.dominantSwatch)?.let { Color(it.rgb) }
        }
    }
    val scheme = seed?.let { color ->
        val accent = if (dark) lerp(color,Color.White,.56f) else lerp(color,Color.Black,.43f)
        base.copy(primary = accent, onPrimary = if (accent.luminance() < .3f) Color.White else Color.Black,
            primaryContainer = lerp(base.surface,color, if (dark) .36f else .22f),
            onPrimaryContainer = base.onSurface, surface = lerp(base.surface, color,.045f),
            surfaceContainer = lerp(base.surfaceContainer, color,.088f),
            surfaceContainerHigh = lerp(base.surfaceContainerHigh, color,.085f))
    } ?: base
    MaterialTheme(colorScheme = scheme) {
        Surface(Modifier.fillMaxSize(), color = C.surface) {
            Box {
                AsyncImage(m.cover, null, Modifier.fillMaxWidth().height(330.dp).blur(36.dp).alpha(.33f),
                    contentScale = ContentScale.Crop)
                Spacer(Modifier.fillMaxWidth().height(330.dp).background(Brush.verticalGradient(listOf(Color.Transparent,C.surface))))
                ChapterList(m)
            }
        }
    }
}

@Composable
private fun ChapterList(m: Manga) {
    val model = vm
    val ops = actions.current
    val ctx = LocalContext.current
    val saved by remember(m.key) { model.dao.observe(m.key) }.collectAsStateWithLifecycle(null)
    val book = saved ?: LibraryItem(m)
    val chapters by remember(m.key) { model.dao.chapters(m.key) }.collectAsStateWithLifecycle(emptyList())
    val busy by model.detailsBusy.collectAsStateWithLifecycle()
    val error by model.detailsError.collectAsStateWithLifecycle()
    val tasks by model.tasks.collectAsStateWithLifecycle()
    val languages = remember(chapters) { chapters.map { it.chapter.language }.distinct() }
    var lang by rememberSaveable(m.key) { mutableStateOf("") }
    val selected = lang.ifBlank { chapters.find { it.key == book.chapterKey }?.chapter?.language
        ?: listOf("ru","en","ja","ko","zh").firstOrNull { it in languages } ?: languages.firstOrNull().orEmpty() }
    val entries = remember(chapters,selected) { chapters.filter { it.chapter.language == selected } }
    var newest by rememberSaveable { mutableStateOf(true) }
    val visible = if (newest) entries else entries.asReversed()
    val read = entries.find { it.key == book.chapterKey && !it.read }
        ?: entries.lastOrNull { !it.read } ?: entries.firstOrNull()
    var binding by remember { mutableStateOf(false) }
    var glossaryOpen by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Chapter?>(null) }
    var expanded by rememberSaveable { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    fun requestNotificationsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 && !ctx.hasNotificationPermission()) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    val local = m.sourceId == "local"
    LazyColumn(Modifier.fillMaxSize().safeDrawingPadding(), contentPadding = PaddingValues(16.dp,12.dp,16.dp,42.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Square(R.drawable.ic_arrow_back, "Назад", action = ops.back)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Square(R.drawable.ic_menu_book, "Глоссарий", true) { glossaryOpen = true }
                    Square(R.drawable.ic_sync, "Трекеры", true) { binding = true }
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 17.dp), horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom) {
                Cover(m, Modifier.width(116.dp).height(164.dp).clip(RoundedCornerShape(20.dp)))
                Column(Modifier.padding(bottom = 3.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(m.title, style = MaterialTheme.typography.headlineSmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    if (m.author.isNotBlank()) Text(m.author, style = MaterialTheme.typography.titleSmall, color = C.primary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (m.status.isNotBlank() || m.year != null) Meta(meta(m.status, m.year?.toString()))
                    Meta(meta(model.label(m.sourceId), languages.joinToString(" / ") { it.uppercase() }))
                }
            }
            if (languages.size > 1) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                languages.forEach { value ->
                    FilterChip(value == selected, { lang = value }, { Text(value.uppercase()) }, shape = RoundedCornerShape(8.dp),
                        leadingIcon = if (value == selected) ({ Symbol(R.drawable.ic_check, size = 15) }) else null)
                }
            }
            if (read != null) ReadButton(book, read, entries, ::requestNotificationsIfNeeded)
            if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
            if (error != null) Notice(error!!, model::retryDetails)
            Spacer(Modifier.height(10.dp))
            val flags = listOf(book.inLibrary, book.follow, book.autoRu)
            val indices = if (local) listOf(0,2) else listOf(0,1,2)
            Connected(indices.map { listOf(if (book.inLibrary) "В полке" else "На полку", "Следить", "Авто RU")[it] },
                indices.indices.filter { flags[indices[it]] }.toSet(),
                indices.map { listOf(R.drawable.ic_bookmark,R.drawable.ic_notifications,R.drawable.ic_translate)[it] }) { index ->
                val next = when (indices[index]) {
                    0 -> book.copy(inLibrary = !book.inLibrary)
                    1 -> {
                        if (!book.follow) requestNotificationsIfNeeded()
                        book.copy(follow = !book.follow, inLibrary = !book.follow || book.inLibrary)
                    }
                    else -> {
                        if (!book.autoRu) requestNotificationsIfNeeded()
                        book.copy(autoRu = !book.autoRu)
                    }
                }
                model.action { model.dao.save(next) }
            }
            if (book.follow && !local) Toggle("Скачивать новые главы", book.autoDownload) {
                model.action { model.dao.save(book.copy(autoDownload = it)) }
            }
            if (m.description.isNotBlank() || m.genres.isNotEmpty()) {
                Column(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(C.surfaceContainer)
                    .clickable { expanded = !expanded }.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (m.genres.isNotEmpty()) Text(m.genres.joinToString(" · "), style = MaterialTheme.typography.labelSmall,
                        maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                    if (m.description.isNotBlank()) Text(m.description, style = MaterialTheme.typography.bodyMedium,
                        maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis, color = C.onSurfaceVariant)
                }
            }
            Section("Главы · ${entries.size}") {
                if (entries.size > 1) Link(if (newest) "Сначала новые" else "Сначала старые",R.drawable.ic_sort) { newest = !newest }
            }
            if (entries.isEmpty() && !busy && error == null) Empty("У источника пока нет глав")
        }
        itemsIndexed(visible, key = { _, it -> it.key }) { i, entry ->
            val ch = entry.chapter
            val task = tasks.firstOrNull { it.key == entry.key }
            Segment(i, entries.size, action = { ops.read(Reading(m,entry,book.autoRu)) }) {
                Column(Modifier.weight(1f)) {
                    Name(meta("Глава ${ch.number.short()}",ch.title), 2)
                    Meta(meta(elapsed(ch.publishedAt), ch.language.uppercase(), when {
                        local -> "С устройства"
                        entry.downloaded -> "CBZ"
                        entry.read -> "Прочитано"
                        entry.count > 0 -> "Стр. ${entry.page+1} / ${entry.count}"
                        else -> null
                    }))
                    if (task != null) TaskStatus(task)
                }
                when {
                    task != null -> TaskControl(task)
                    entry.downloaded && !ch.language.equals("ru", true) -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Square(R.drawable.ic_translate, "Предперевести главу") {
                            requestNotificationsIfNeeded()
                            model.action {
                                model.storage.enqueue(ch, translate = true, now = true)
                                model.message("Предперевод ${ch.caption()} в очереди")
                            }
                        }
                        Square(R.drawable.ic_delete, "Удалить с устройства") { deleting = ch }
                    }
                    entry.downloaded -> Square(R.drawable.ic_delete, "Удалить с устройства") { deleting = ch }
                    else -> Square(R.drawable.ic_download, if (book.autoRu && !ch.language.equals("ru", true)) "Скачать и перевести" else "Скачать") {
                        if (book.autoRu && !ch.language.equals("ru", true)) requestNotificationsIfNeeded()
                        model.action { model.storage.enqueue(ch, translate = book.autoRu, now = true) }
                    }
                }
            }
        }
    }
    deleting?.let { chapter ->
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Удалить ${chapter.caption()}?") },
            text = { Text(if (local) "Копия книги и её перевод будут удалены. Исходный файл останется на устройстве."
                else "Удалятся скачанная глава и кэш перевода.") },
            confirmButton = { TextButton({
                deleting = null
                model.action { model.storage.delete(chapter); if (local) ops.back() }
            }) { Text("Удалить") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Отмена") } })
    }
    if (binding) BindingDialog(book, entries) { binding = false }
    if (glossaryOpen) GlossaryDialog(m.key, m.title) { glossaryOpen = false }
}

@Suppress("DEPRECATION")
@Composable
private fun ReadButton(
    book: LibraryItem,
    next: ChapterItem,
    entries: List<ChapterItem>,
    onRequestNotifications: () -> Unit
) {
    val model = vm
    val ops = actions.current
    var menu by remember { mutableStateOf(false) }
    val batch = entries.asReversed().dropWhile { it.key != next.key }.distinctBy { it.number }.take(5)
    Box {
        SplitButtonLayout(
            leadingButton = {
                SplitButtonDefaults.LeadingButton(
                    onClick = { ops.read(Reading(book.manga, next, book.autoRu)) },
                    modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Symbol(R.drawable.ic_play_arrow)
                    Spacer(Modifier.width(8.dp))
                    Text("Читать гл. ${next.number.short()}", maxLines = 1)
                }
            }, trailingButton = {
                SplitButtonDefaults.TrailingButton(checked = menu, onCheckedChange = { menu = it },
                    modifier = Modifier.size(52.dp)) { Symbol(R.drawable.ic_arrow_drop_down, "Действия с главами", 22) }
            }, modifier = Modifier.fillMaxWidth(), spacing = 2.dp)
        Box(Modifier.align(Alignment.BottomEnd)) {
            DropdownMenu(menu, { menu = false }) {
                if (book.manga.sourceId != "local") {
                    val count = when (batch.size) { 1 -> "1 главу"; 5 -> "5 глав"; else -> "${batch.size} главы" }
                    DropdownMenuItem({ Text("Скачать и предперевести $count") }, {
                        menu = false
                        onRequestNotifications()
                        model.action {
                            batch.forEach { model.storage.enqueue(it.chapter, translate = true, now = true) }
                            model.message("Предперевод ($count) поставлен в очередь")
                        }
                    })
                    DropdownMenuItem({ Text("Скачать $count CBZ") }, {
                        menu = false
                        model.action { batch.forEach { model.storage.enqueue(it.chapter) } }
                    })
                } else DropdownMenuItem({ Text("Предперевести всю главу на RU") }, {
                    menu = false
                    onRequestNotifications()
                    model.action {
                        model.storage.enqueue(next.chapter, translate = true, now = true)
                        model.message("Предперевод главы поставлен в очередь")
                    }
                })
                DropdownMenuItem({ Text("Читать в оригинале") }, {
                    menu = false
                    ops.read(Reading(book.manga, next, false))
                })
            }
        }
    }
}
