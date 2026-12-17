@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package app.koma.reader.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.koma.reader.*
import app.koma.reader.R
import app.koma.reader.core.displayTitle
import app.koma.reader.ml.*
import coil3.imageLoader
import kotlinx.coroutines.*

import android.Manifest
import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

internal fun Context.hasNotificationPermission(): Boolean =
    Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

internal fun Context.openNotificationSettings() {
    val intent = if (Build.VERSION.SDK_INT >= 26) {
        Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(AndroidSettings.EXTRA_APP_PACKAGE, packageName)
    } else {
        Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
    }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    runCatching { startActivity(intent) }.onFailure {
        val fallback = Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { startActivity(fallback) }
    }
}

const val GB = 1073741824L
fun bytes(value: Long): String = if (value >= GB) "%.2f ГБ".format(value.toDouble() / GB)
    else "${value / 1048576} МБ"

fun profileName(id: String): String = when (normalizeProfile(id)) {
    "gemma4_sub_e4b" -> "TranslateGemma4 Sub · E4B"
    "plamo3_2b" -> "PLaMo-3 · 2B (JA/EN)"
    "hymt3_7b" -> "Hy-MT3 · 7B (Макс. качество)"
    "litert_hymt3" -> "Hy-MT3 · GPU (LiteRT)"
    "hymt3" -> "Hy-MT3 · 1.8B (CPU)"
    "fast" -> "ML Kit · Быстрый"
    else -> id
}

fun shortProfileName(id: String): String = when (normalizeProfile(id)) {
    "gemma4_sub_e4b" -> "Gemma4 Sub E4B"
    "plamo3_2b" -> "PLaMo-3 2B"
    "hymt3_7b" -> "Hy-MT3 7B"
    "litert_hymt3" -> "Hy-MT3 GPU"
    "hymt3" -> "Hy-MT3 CPU"
    "fast" -> "ML Kit"
    else -> id
}

fun profileSubtitle(id: String): String = when (normalizeProfile(id)) {
    "gemma4_sub_e4b" -> "Живой перевод диалогов · EN 4.8/5 · JA 4.4/5 · 12–16 ГБ"
    "plamo3_2b" -> "Живой перевод манги · 1.68 ГБ · 6–8+ ГБ"
    "hymt3_7b" -> "Студийный перевод 4.53/5 · 12–16 ГБ · Vulkan/OpenCL GPU"
    "litert_hymt3" -> "Быстрый GPU без нагрева · 3.85/5 · 6–8+ ГБ"
    "hymt3" -> "Vulkan GPU / CPU для любых телефонов · 3.85/5 · 6+ ГБ"
    "fast" -> "Без загрузки ИИ · ~30 МБ на язык · Google ML Kit"
    else -> ""
}

private fun backendLabel(kind: BackendKind?): String? = when (kind) {
    BackendKind.LLAMA_VULKAN -> "Vulkan GPU"
    BackendKind.LLAMA_OPENCL -> "OpenCL GPU"
    BackendKind.LLAMA_CPU -> "ARM CPU"
    BackendKind.LITERT_NPU -> "LiteRT NPU"
    BackendKind.LITERT_GPU -> "LiteRT GPU"
    BackendKind.LITERT_CPU -> "LiteRT CPU"
    null -> null
}

private data class Usage(val total: Long, val free: Long, val cache: Long, val chapters: Long, val space: Long)

@Composable
fun Offline(importTrigger: Int = 0) {
    val model = vm
    val ops = actions.current
    val prefs by model.settings.collectAsStateWithLifecycle()
    val tasks by model.tasks.collectAsStateWithLifecycle()
    val titles by model.books.collectAsStateWithLifecycle()
    val translator = model.storage.translator
    val manager = translator.models
    val states by manager.states.collectAsStateWithLifecycle()
    val activeBackend by translator.activeBackend.collectAsStateWithLifecycle()
    val loadedProfile by translator.loadedProfile.collectAsStateWithLifecycle()
    val models = states.values.sumOf { it.downloaded }
    val ctx = LocalContext.current
    var refresh by remember { mutableIntStateOf(0) }
    var notificationsGranted by remember { mutableStateOf(ctx.hasNotificationPermission()) }
    var askedNotifOnce by rememberSaveable { mutableStateOf(false) }
    var notifAskedAtMs by remember { mutableLongStateOf(0L) }
    val lifecycleOwner = LocalLifecycleOwner.current

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsGranted = ctx.hasNotificationPermission()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        notificationsGranted = granted
        if (!granted && Build.VERSION.SDK_INT >= 33) {
            val activity = ctx.findActivity()
            val canAskAgain = activity != null &&
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)
            val autoDenied = (System.currentTimeMillis() - notifAskedAtMs) < 400L
            if (!canAskAgain && (askedNotifOnce || autoDenied)) {
                ctx.openNotificationSettings()
            }
        }
        askedNotifOnce = true
    }

    LaunchedEffect(Unit) { manager.refresh() }

    val usage by produceState(Usage(0, 0, 0, 0, 0), refresh, tasks.size) {
        while (isActive) {
            value = withContext(Dispatchers.IO) {
                val info = ActivityManager.MemoryInfo()
                ctx.getSystemService(ActivityManager::class.java)!!.getMemoryInfo(info)
                Usage(
                    info.totalMem, info.availMem,
                    model.storage.cacheBytes() + (ctx.imageLoader.diskCache?.size ?: 0),
                    model.storage.chapterBytes(), ctx.filesDir.usableSpace
                )
            }
            delay(3500)
        }
    }
    var importing by remember { mutableStateOf(false) }
    var importMenu by remember { mutableStateOf(false) }
    var lastHandledImportTrigger by remember { mutableIntStateOf(importTrigger) }
    LaunchedEffect(importTrigger) {
        if (importTrigger > lastHandledImportTrigger) {
            lastHandledImportTrigger = importTrigger
            importMenu = true
        }
    }
    var lang by rememberSaveable { mutableStateOf("en") }
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) model.action {
            importing = true
            try { ops.open(model.storage.importLocal(uri, language = lang)) } finally { importing = false }
        }
    }
    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) model.action {
            importing = true
            try { ops.open(model.storage.importLocal(uri, true, lang)) } finally { importing = false }
        }
    }

    val activeProfile = normalizeProfile(prefs.profile)
    val selectedSpec = modelSpecOrNull(activeProfile)
    val selectedInstalled = activeProfile == "fast" || states[activeProfile]?.installed == true
    val needs = selectedSpec?.estRamGb ?: 0.45
    var remove by remember { mutableStateOf<String?>(null) }
    fun ramShortageLabel(spec: AiModelSpec?): String? {
        if (spec == null || usage.total <= 0L || spec.minRamGb <= 0.0) return null
        val totalGb = usage.total.toDouble() / GB
        return if (totalGb + 0.5 < spec.minRamGb) {
            if (spec.minRamGb >= 10.0) "12+ ГБ ОЗУ" else "8+ ГБ ОЗУ"
        } else null
    }

    LazyColumn(Modifier.fillMaxSize().safeDrawingPadding(), contentPadding = pagePadding) {
        item {
            Heading("Офлайн и ИИ", "CBZ-архивы · Перевод на телефоне") {
                Square(R.drawable.ic_settings, "Настройки", action = ops.settings)
                Square(R.drawable.ic_file_open, "Импортировать") { importMenu = true }
            }
            if (importing) LinearWavyProgressIndicator(Modifier.fillMaxWidth())

            // Hero card: Active translator summary + RAM bar
            Column(
                Modifier.fillMaxWidth()
                    .background(C.surfaceContainer, RoundedCornerShape(22.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Meta("Активный переводчик", 1)
                    Spacer(Modifier.weight(1f))
                    backendLabel(activeBackend)?.let { Meta(it, 1) }
                }
                Text(profileName(activeProfile), style = MaterialTheme.typography.titleLarge)
                Meta(profileSubtitle(activeProfile), 2)
                Meta("В читалке нажми «Перевод» сверху, чтобы перевести страницу.", 2)
                if (!selectedInstalled && selectedSpec != null) {
                    val activeState = states[activeProfile]
                    Spacer(Modifier.height(4.dp))
                    if (activeState?.running == true) {
                        val pct = (activeState.downloaded.toFloat() / selectedSpec.bytes).coerceIn(0f, 1f)
                        Meta("Скачивается · ${(pct * 100).toInt()}% · ${bytes(activeState.downloaded)} / ${bytes(selectedSpec.bytes)}")
                        LinearWavyProgressIndicator({ pct }, Modifier.fillMaxWidth())
                    } else {
                        Notice("Выбранная модель ещё не скачана. Скачай её ниже или выбери другую.")
                    }
                }
                val estimate = (needs * GB).toLong()
                val loadedId = loadedProfile
                val alreadyResident = loadedId == activeProfile && activeBackend != null
                val occupied = (usage.total - usage.free).coerceAtLeast(0L)
                Scale(occupied, 0L, 0L, usage.free.coerceAtLeast(0L))
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(Modifier.weight(1f)) {
                        Meta(
                            meta(
                                "Занято ${bytes(occupied)}",
                                when {
                                    alreadyResident -> "В памяти"
                                    loadedId != null -> "В памяти: ${shortProfileName(loadedId)}"
                                    else -> "Не загружена (~${bytes(estimate)} при переводе)"
                                },
                                "ОЗУ ${bytes(usage.total)}"
                            ),
                            2
                        )
                    }
                    if (loadedId != null) {
                        Link("Выгрузить") { model.action { translator.unloadWarm() } }
                    }
                }
                if (!alreadyResident && usage.free in 1 until estimate) {
                    Text("Мало свободной памяти для этого профиля", color = C.error, style = MaterialTheme.typography.bodySmall)
                }
                ramShortageLabel(selectedSpec)?.let { required ->
                    Notice("${selectedSpec?.name} рассчитана на $required. Возможна остановка перевода.")
                }
            }

            // Section 1: Selectable translation models (1-tap selection for downloaded models!)
            Section("Модели перевода")
            Meta("Нажми на скачанную модель, чтобы сделать её активной.")
            Spacer(Modifier.height(8.dp))
        }

        itemsIndexed(translatorProfiles, key = { _, id -> "tr_$id" }) { i, id ->
            val spec = modelSpecOrNull(id)
            val state = if (id == "fast") ModelState(installed = true) else states.getValue(id)
            val selected = id == activeProfile
            val shapeTop = if (i == 0) 22.dp else 8.dp
            val shapeBottom = if (i == translatorProfiles.lastIndex) 22.dp else 8.dp
            val cardShape = RoundedCornerShape(shapeTop, shapeTop, shapeBottom, shapeBottom)
            val containerColor = if (selected) C.primaryContainer else C.surfaceContainer
            val borderMod = if (selected) Modifier.border(2.dp, C.primary, cardShape) else Modifier
            val clickMod = if (state.installed) {
                Modifier.clickable {
                    model.configure { it.copy(profile = id) }
                }
            } else {
                Modifier
            }
            Row(
                Modifier.fillMaxWidth()
                    .padding(bottom = 3.dp)
                    .clip(cardShape)
                    .background(containerColor)
                    .then(borderMod)
                    .then(clickMod)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val fgPrimary = if (selected) C.onPrimaryContainer else C.onSurface
                val fgSecondary = if (selected) C.onPrimaryContainer.copy(alpha = 0.78f) else C.onSurfaceVariant
                if (selected) {
                    Symbol(R.drawable.ic_check, "Выбрана", size = 20, color = C.onPrimaryContainer)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            profileName(id),
                            style = MaterialTheme.typography.titleMedium,
                            color = fgPrimary,
                            modifier = Modifier.weight(1f, fill = false),
                            maxLines = 1
                        )
                        if (selected) {
                            Text("Выбрана", style = MaterialTheme.typography.labelMedium, color = C.onPrimaryContainer)
                        }
                    }
                    Text(
                        profileSubtitle(id),
                        style = MaterialTheme.typography.bodySmall,
                        color = fgSecondary,
                        maxLines = 2
                    )
                    if (spec != null) {
                        val sizeText = when {
                            state.installed || state.downloaded == 0L -> bytes(spec.bytes)
                            else -> "${bytes(state.downloaded)} / ${bytes(spec.bytes)}"
                        }
                        Text(
                            meta(spec.kind, sizeText),
                            style = MaterialTheme.typography.bodySmall,
                            color = fgSecondary,
                            maxLines = 1
                        )
                        ramShortageLabel(spec)?.let { required ->
                            Text("Рекомендуется $required", color = C.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (state.running && spec != null) {
                        val frac = (state.downloaded.toFloat() / spec.bytes).coerceIn(0f, 1f)
                        LinearWavyProgressIndicator({ frac }, Modifier.fillMaxWidth().padding(top = 4.dp))
                    }
                    state.error?.let {
                        Text(it, color = C.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
                when {
                    id == "fast" -> {
                        if (!selected) Link("Выбрать") { model.configure { it.copy(profile = id) } }
                    }
                    state.running -> {
                        Square(R.drawable.ic_close, "Отмена") { manager.pause(id) }
                    }
                    state.installed -> {
                        if (!selected) Link("Выбрать") { model.configure { it.copy(profile = id) } }
                        Square(R.drawable.ic_delete, "Удалить модель") { remove = id }
                    }
                    else -> {
                        val dlLabel = if (state.downloaded > 0L) "Продолжить"
                        else "Скачать · ${spec?.let { bytes(it.bytes) }.orEmpty()}"
                        Square(R.drawable.ic_download, dlLabel, label = true) {
                            if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted && !askedNotifOnce) {
                                notifAskedAtMs = System.currentTimeMillis()
                                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                            manager.download(id)
                        }
                        if (state.downloaded > 0L) Square(R.drawable.ic_delete, "Удалить") { remove = id }
                    }
                }
            }
        }

        // Section 2: OCR Components (clearly separated from translators!)
        item {
            Section("Распознавание текста (OCR)")
            Meta("Компоненты поиска реплик и чтения японского текста. Скачиваются автоматически при первом переводе.")
            Spacer(Modifier.height(8.dp))
        }
        itemsIndexed(manager.ocrSpecs, key = { _, spec -> "ocr_${spec.id}" }) { i, spec ->
            val state = states.getValue(spec.id)
            Segment(i, manager.ocrSpecs.size) {
                Column(Modifier.weight(1f)) {
                    Name(spec.name, 2)
                    Meta(
                        meta(
                            spec.kind,
                            if (state.installed || state.downloaded == 0L) bytes(spec.bytes)
                            else "${bytes(state.downloaded)} / ${bytes(spec.bytes)}"
                        )
                    )
                    if (spec.note.isNotBlank()) Meta(spec.note, 1)
                    if (state.running) {
                        LinearWavyProgressIndicator({ state.downloaded.toFloat() / spec.bytes }, Modifier.fillMaxWidth())
                    }
                    state.error?.let { Text(it, color = C.error, style = MaterialTheme.typography.bodySmall) }
                }
                if (state.running) Square(R.drawable.ic_pause, "Пауза") { manager.pause(spec.id) }
                else {
                    if (!state.installed) Square(
                        R.drawable.ic_download,
                        if (state.downloaded > 0L) "Продолжить" else "Скачать",
                        label = true
                    ) {
                        if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted && !askedNotifOnce) {
                            notifAskedAtMs = System.currentTimeMillis()
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        manager.download(spec.id)
                    }
                    if (state.downloaded > 0L) Square(R.drawable.ic_delete, "Удалить") { remove = spec.id }
                }
            }
        }

        // Section 3: Background Pre-translation Queue
        item {
            val hasActive = tasks.any { it.state !in listOf("PAUSED", "ERROR") }
            val failedTasks = tasks.filter { it.state == "ERROR" }
            Section("Очередь предперевода") {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (failedTasks.isNotEmpty()) Link("Очистить") {
                        model.action { failedTasks.forEach { model.storage.cancel(it) } }
                    }
                    if (hasActive) Link("Пауза") {
                        model.action { tasks.forEach { model.storage.pause(it) } }
                    }
                }
            }
            if (Build.VERSION.SDK_INT >= 33 && !notificationsGranted) {
                Surface(
                    shape = RoundedCornerShape(18.dp),
                    color = C.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Symbol(R.drawable.ic_notifications, null, 20, C.primary)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Name("Уведомления выключены", 1)
                            Meta("Включите уведомления, чтобы видеть прогресс фонового перевода", 2)
                        }
                        Square(R.drawable.ic_notifications, "Включить", label = true, primary = true) {
                            notifAskedAtMs = System.currentTimeMillis()
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }
            }
            if (tasks.isEmpty()) Meta("Выбери «Скачать + перевести» в карточке манги или «Предперевести всю главу» в читалке.")
        }
        itemsIndexed(tasks, key = { _, task -> task.key }) { i, task ->
            val ch = task.chapter
            val book = titles.find {
                it.key == "${ch.sourceId}:${ch.mangaId}" ||
                    it.manga.altSources.any { ref -> ref.sourceId == ch.sourceId && ref.id == ch.mangaId }
            }
            Segment(i, tasks.size, book?.manga, book?.let { { ops.open(it.manga) } }) {
                Column(Modifier.weight(1f)) {
                    Name(meta(book?.manga?.displayTitle(), ch.caption()), 2)
                    TaskStatus(task)
                }
                TaskControl(task)
            }
        }

        // Storage usage card
        item {
            Column(Modifier.padding(top = 12.dp).fillMaxWidth().background(C.surfaceContainer, RoundedCornerShape(22.dp)).padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Name("Занято ${bytes(models + usage.chapters + usage.cache)}")
                    Spacer(Modifier.weight(1f))
                    TextButton({
                        model.action {
                            withContext(Dispatchers.IO) {
                                model.storage.clearCache()
                                ctx.imageLoader.diskCache?.clear()
                            }
                            refresh++
                        }
                    }) { Text("Очистить кэш") }
                }
                Scale(models, usage.chapters, usage.cache)
                Meta("Модели ${bytes(models)} · CBZ и книги ${bytes(usage.chapters)} · Кэш ${bytes(usage.cache)}")
                Meta("Свободно ${bytes(usage.space)}")
            }
        }
    }

    if (importMenu) AlertDialog(
        onDismissRequest = { importMenu = false },
        title = { Text("Импорт книги") },
        text = {
            Column {
                Meta("Язык оригинала")
                val languages = listOf("en", "ja", "ko", "zh", "ru")
                Connected(languages.map { it.uppercase() }, setOf(languages.indexOf(lang))) { lang = languages[it] }
                Spacer(Modifier.height(12.dp))
                Link("CBZ, ZIP или PDF", R.drawable.ic_file_open) { importMenu = false; file.launch(arrayOf("*/*")) }
                Link("Папка с изображениями", R.drawable.ic_folder_open) { importMenu = false; tree.launch(null) }
            }
        },
        confirmButton = { TextButton({ importMenu = false }) { Text("Закрыть") } }
    )

    remove?.let { id ->
        AlertDialog(
            onDismissRequest = { remove = null },
            title = { Text("Удалить ${manager.specs.first { it.id == id }.name}?") },
            text = { Text("Для следующего перевода придётся скачать модель снова.") },
            confirmButton = { TextButton({ manager.delete(id); remove = null }) { Text("Удалить") } },
            dismissButton = { TextButton({ remove = null }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun Scale(first: Long, second: Long, third: Long, unused: Long = 0) {
    val colors = listOf(C.primary, C.tertiary, C.onSurfaceVariant, C.surfaceContainerHighest)
    val values = listOf(first, second, third, unused)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 7.dp).height(9.dp)
            .clip(RoundedCornerShape(5.dp)).background(C.surfaceContainerHighest),
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        values.forEachIndexed { i, amount ->
            if (amount > 0) Box(Modifier.weight(amount.toFloat() / values.sum().toFloat()).fillMaxHeight().background(colors[i]))
        }
    }
}
