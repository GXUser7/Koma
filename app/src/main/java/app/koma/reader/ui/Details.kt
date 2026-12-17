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
import coil3.request.allowHardware
import coil3.toBitmap

@Composable
fun Details(m: Manga) {
    val ctx = LocalContext.current
    val base = C
    val dark = isSystemInDarkTheme()
    val cover = coverModel(m)
    val seed by produceState<Color?>(null, cover) {
        if (m.cover.isBlank()) return@produceState
        value = withContext(Dispatchers.IO) {
            val request = cover.newBuilder().size(180).allowHardware(false).build()
            val bmp = ctx.imageLoader.execute(request).image?.toBitmap() ?: return@withContext null
            val palette = Palette.from(bmp).maximumColorCount(18).generate()
            (palette.vibrantSwatch ?: palette.mutedSwatch ?: palette.dominantSwatch)?.let { Color(it.rgb) }
        }
    }
    val scheme = seed?.let { color ->
        val accent = if (dark) lerp(color, Color.White, .56f) else lerp(color, Color.Black, .43f)
        val surfaceTint = lerp(base.surface, color, .045f)
        val containerTint = lerp(base.surfaceContainer, color, .088f)
        val containerHighTint = lerp(base.surfaceContainerHigh, color, .10f)
        val containerHighestTint = lerp(base.surfaceContainerHighest, color, if (dark) .14f else .09f)
        val secondaryTint = lerp(base.surfaceContainerHigh, color, if (dark) .22f else .14f)
        base.copy(
            primary = accent,
            onPrimary = if (accent.luminance() < .3f) Color.White else Color.Black,
            primaryContainer = lerp(base.surface, color, if (dark) .36f else .22f),
            onPrimaryContainer = base.onSurface,
            secondaryContainer = secondaryTint,
            onSecondaryContainer = base.onSurface,
            surface = surfaceTint,
            surfaceContainer = containerTint,
            surfaceContainerHigh = containerHighTint,
            surfaceContainerHighest = containerHighestTint
        )
    } ?: base
    MaterialTheme(colorScheme = scheme) {
        Surface(Modifier.fillMaxSize(), color = C.surface) {
            Box {
                AsyncImage(cover, null, Modifier.fillMaxWidth().height(330.dp).blur(36.dp).alpha(.33f),
                    contentScale = ContentScale.Crop)
                Spacer(Modifier.fillMaxWidth().height(330.dp).background(Brush.verticalGradient(listOf(Color.Transparent,C.surface))))
                ChapterList(m)
            }
        }
    }
}

internal enum class DetailsAction {
    LIBRARY,
    FOLLOW,
    AUTO_RU
}

internal fun isRussianLanguage(language: String?): Boolean {
    val normalized = language?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')
    return normalized == "ru"
}

internal fun resolveSelectedLanguage(
    explicitLang: String,
    chapterLanguages: List<String>,
    lastReadChapterLanguage: String?
): String {
    if (explicitLang.isNotBlank()) return explicitLang
    if (!lastReadChapterLanguage.isNullOrBlank()) return lastReadChapterLanguage
    return listOf("ru", "en", "ja", "ko", "zh").firstNotNullOfOrNull { pref ->
        chapterLanguages.firstOrNull { it.equals(pref, ignoreCase = true) }
    } ?: chapterLanguages.firstOrNull().orEmpty()
}

internal fun shouldShowAutoRu(
    selectedLanguage: String,
    availableLanguages: List<String>,
    sourceLanguage: String?
): Boolean {
    if (selectedLanguage.isNotBlank()) {
        return !isRussianLanguage(selectedLanguage)
    }
    if (availableLanguages.isNotEmpty()) {
        return !availableLanguages.all(::isRussianLanguage)
    }
    val src = sourceLanguage?.trim().orEmpty()
    if (src.isEmpty() || src.equals("multi", ignoreCase = true)) {
        return false
    }
    return !isRussianLanguage(src)
}

internal fun detailsActions(local: Boolean, showAutoRu: Boolean): List<DetailsAction> = buildList {
    add(DetailsAction.LIBRARY)
    if (!local) add(DetailsAction.FOLLOW)
    if (showAutoRu) add(DetailsAction.AUTO_RU)
}

internal fun effectiveAutoRu(bookAutoRu: Boolean, chapterLanguage: String?): Boolean =
    bookAutoRu && !isRussianLanguage(chapterLanguage)

internal fun orderChapters(entries: List<ChapterItem>, newestFirst: Boolean): List<ChapterItem> =
    if (newestFirst) entries else entries.asReversed()

internal fun chapterSortLabel(newestFirst: Boolean): String =
    if (newestFirst) "Сначала новые" else "Сначала старые"

@Composable
private fun ChapterList(m: Manga) {
    val model = vm
    val ops = actions.current
    val ctx = LocalContext.current
    val prefs by model.settings.collectAsStateWithLifecycle()
    val saved by remember(m.key) { model.dao.observe(m.key) }.collectAsStateWithLifecycle(null)
    val book = saved ?: LibraryItem(m)
    val activeManga = book.manga
    val chapters by remember(m.key) { model.dao.chapters(m.key) }.collectAsStateWithLifecycle(emptyList())
    val busy by model.detailsBusy.collectAsStateWithLifecycle()
    val error by model.detailsError.collectAsStateWithLifecycle()
    val verifyUrl by model.detailsVerifyUrl.collectAsStateWithLifecycle()
    val tasks by model.tasks.collectAsStateWithLifecycle()
    val languages = remember(chapters) {
        val order = listOf("ru", "en", "ja", "ko", "zh")
        chapters.map { it.chapter.language }.distinct().sortedWith(
            compareBy<String> { code ->
                val norm = code.lowercase().substringBefore('-').substringBefore('_')
                order.indexOf(norm).let { if (it >= 0) it else Int.MAX_VALUE }
            }.thenBy { it }
        )
    }
    var lang by rememberSaveable(m.key) { mutableStateOf("") }
    val lastReadLang = remember(chapters, book.chapterKey) {
        chapters.find { it.key == book.chapterKey }?.chapter?.language
    }
    val selected = resolveSelectedLanguage(lang, languages, lastReadLang)
    val entries = remember(chapters, selected) { chapters.filter { it.chapter.language == selected } }
    val activeSourceId = entries.firstOrNull()?.chapter?.sourceId ?: activeManga.sourceId
    val newest = prefs.chaptersNewest
    val visible = remember(entries, newest) { orderChapters(entries, newest) }
    val read = entries.find { it.key == book.chapterKey && !it.read }
        ?: entries.lastOrNull { !it.read } ?: entries.firstOrNull()
    val sourceLanguage = remember(activeSourceId) { model.sourceLanguage(activeSourceId) }
    val showAutoRu = shouldShowAutoRu(selected, languages, sourceLanguage)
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
                Square(R.drawable.ic_arrow_back, "Назад", tonal = true, action = ops.back)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Square(R.drawable.ic_menu_book, "Глоссарий", true) { glossaryOpen = true }
                    Square(R.drawable.ic_sync, "Трекеры", true) { binding = true }
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 17.dp), horizontalArrangement = Arrangement.spacedBy(14.dp),
                verticalAlignment = Alignment.Bottom) {
                Cover(activeManga, Modifier.width(116.dp).height(164.dp).clip(RoundedCornerShape(20.dp)))
                Column(Modifier.padding(bottom = 3.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(activeManga.displayTitle(), style = MaterialTheme.typography.headlineSmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                    if (activeManga.author.isNotBlank()) Text(activeManga.author, style = MaterialTheme.typography.titleSmall, color = C.primary,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (activeManga.status.isNotBlank() || activeManga.year != null) Meta(meta(activeManga.status, activeManga.year?.toString()))
                    val langDisplay = languages.ifEmpty { activeManga.effectiveLanguages(sourceLanguage) }
                    Meta(meta(model.label(activeSourceId), langDisplay.joinToString(" / ") { it.uppercase() }))
                }
            }
            if (languages.size > 1) Row(
                Modifier.fillMaxWidth().padding(bottom = 10.dp).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(7.dp)
            ) {
                languages.forEach { value ->
                    val label = when (value.lowercase().substringBefore('-')) {
                        "ru" -> "Русский"
                        "en" -> "English"
                        "ja" -> "日本語"
                        "ko" -> "한국어"
                        "zh" -> "中文"
                        else -> value.uppercase()
                    }
                    val count = chapters.count { it.chapter.language == value }
                    ExpressiveChip(
                        label = "$label · $count",
                        selected = value == selected,
                        onClick = { lang = value }
                    )
                }
            }
            if (read != null) ReadButton(book, read, entries, ::requestNotificationsIfNeeded)
            if (busy) LinearWavyProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 6.dp))
            if (error != null) Notice(error!!) {
                val url = verifyUrl
                if (url != null) {
                    model.challenge.value = Challenge(url, model::retryDetails)
                } else {
                    model.retryDetails()
                }
            }
            Spacer(Modifier.height(10.dp))
            val actionButtons = detailsActions(local = local, showAutoRu = showAutoRu)
            Connected(
                labels = actionButtons.map { action ->
                    when (action) {
                        DetailsAction.LIBRARY -> if (book.inLibrary) "В полке" else "На полку"
                        DetailsAction.FOLLOW -> "Следить"
                        DetailsAction.AUTO_RU -> "Авто RU"
                    }
                },
                selected = actionButtons.indices.filter { idx ->
                    when (actionButtons[idx]) {
                        DetailsAction.LIBRARY -> book.inLibrary
                        DetailsAction.FOLLOW -> book.follow
                        DetailsAction.AUTO_RU -> book.autoRu
                    }
                }.toSet(),
                icons = actionButtons.map { action ->
                    when (action) {
                        DetailsAction.LIBRARY -> R.drawable.ic_bookmark
                        DetailsAction.FOLLOW -> R.drawable.ic_notifications
                        DetailsAction.AUTO_RU -> R.drawable.ic_translate
                    }
                }
            ) { index ->
                val next = when (actionButtons[index]) {
                    DetailsAction.LIBRARY -> book.copy(inLibrary = !book.inLibrary)
                    DetailsAction.FOLLOW -> {
                        if (!book.follow) requestNotificationsIfNeeded()
                        book.copy(follow = !book.follow, inLibrary = !book.follow || book.inLibrary)
                    }
                    DetailsAction.AUTO_RU -> {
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
                if (entries.size > 1) Link(chapterSortLabel(newest), R.drawable.ic_sort) {
                    model.configure { it.copy(chaptersNewest = !it.chaptersNewest) }
                }
            }
            if (entries.isEmpty() && !busy && error == null) Empty("У источника пока нет глав")
        }
        itemsIndexed(visible, key = { _, it -> it.key }) { i, entry ->
            val ch = entry.chapter
            val task = tasks.firstOrNull { it.key == entry.key }
            val chapterIsRu = isRussianLanguage(ch.language)
            val translateChapter = effectiveAutoRu(book.autoRu, ch.language)
            Segment(i, entries.size, action = { ops.read(Reading(activeManga, entry, translateChapter)) }) {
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
                    entry.downloaded && !chapterIsRu -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
                    else -> Square(R.drawable.ic_download, if (translateChapter) "Скачать и перевести" else "Скачать") {
                        if (translateChapter) requestNotificationsIfNeeded()
                        model.action { model.storage.enqueue(ch, translate = translateChapter, now = true) }
                    }
                }
            }
        }
    }
    deleting?.let { chapter ->
        val chapterIsRu = isRussianLanguage(chapter.language)
        AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Удалить ${chapter.caption()}?") },
            text = { Text(when {
                local && chapterIsRu -> "Копия книги будет удалена. Исходный файл останется на устройстве."
                local -> "Копия книги и её перевод будут удалены. Исходный файл останется на устройстве."
                chapterIsRu -> "Скачанная глава будет удалена с устройства."
                else -> "Удалятся скачанная глава и кэш перевода."
            }) },
            confirmButton = { TextButton({
                deleting = null
                model.action { model.storage.delete(chapter); if (local) ops.back() }
            }) { Text("Удалить") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Отмена") } })
    }
    if (binding) BindingDialog(book, entries) { binding = false }
    if (glossaryOpen) GlossaryDialog(m.key, activeManga.displayTitle()) { glossaryOpen = false }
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
    val local = book.manga.sourceId == "local"
    val canTranslate = !isRussianLanguage(next.chapter.language)
    val openNext = { ops.read(Reading(book.manga, next, effectiveAutoRu(book.autoRu, next.chapter.language))) }
    if (local && !canTranslate) {
        Button(onClick = openNext, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Symbol(R.drawable.ic_play_arrow)
            Spacer(Modifier.width(8.dp))
            Text("Читать гл. ${next.number.short()}", maxLines = 1)
        }
        return
    }
    val batch = entries.asReversed().dropWhile { it.key != next.key }.distinctBy { it.number }.take(5)
    Box {
        SplitButtonLayout(
            leadingButton = {
                SplitButtonDefaults.LeadingButton(
                    onClick = openNext,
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
                if (!local) {
                    val count = when (batch.size) { 1 -> "1 главу"; 5 -> "5 глав"; else -> "${batch.size} главы" }
                    if (canTranslate) {
                        DropdownMenuItem({ Text("Скачать и предперевести $count") }, {
                            menu = false
                            onRequestNotifications()
                            model.action {
                                batch.forEach {
                                    model.storage.enqueue(
                                        it.chapter,
                                        translate = !isRussianLanguage(it.chapter.language),
                                        now = true
                                    )
                                }
                                model.message("Предперевод ($count) поставлен в очередь")
                            }
                        })
                    }
                    DropdownMenuItem({ Text("Скачать $count CBZ") }, {
                        menu = false
                        model.action { batch.forEach { model.storage.enqueue(it.chapter) } }
                    })
                } else if (canTranslate) {
                    DropdownMenuItem({ Text("Предперевести всю главу на RU") }, {
                        menu = false
                        onRequestNotifications()
                        model.action {
                            model.storage.enqueue(next.chapter, translate = true, now = true)
                            model.message("Предперевод главы поставлен в очередь")
                        }
                    })
                }
                if (canTranslate) {
                    DropdownMenuItem({ Text("Читать в оригинале") }, {
                        menu = false
                        ops.read(Reading(book.manga, next, false))
                    })
                }
            }
        }
    }
}
