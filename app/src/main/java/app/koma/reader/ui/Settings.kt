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

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.*
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.koma.reader.trackers.*
import kotlinx.serialization.json.Json

@Composable
fun Toggle(title: String, checked: Boolean, set: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Switch(checked,set)
    }
}

@Composable
private fun Panel(title: String, close: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.safeDrawingPadding().imePadding().padding(14.dp).widthIn(max = 500.dp).fillMaxWidth(),
            shape = RoundedCornerShape(26.dp),color = C.surface) {
            Column(Modifier.padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(title, Modifier.weight(1f),style = MaterialTheme.typography.headlineSmall)
                    Square(R.drawable.ic_close,"Закрыть",action = close)
                }
                Spacer(Modifier.height(10.dp))
                Column(Modifier.verticalScroll(rememberScrollState()),content = content)
            }
        }
    }
}

@Composable
fun Settings(close: () -> Unit) {
    val model = vm
    val pref by model.settings.collectAsStateWithLifecycle()
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        uri?.let { model.action { model.storage.exportBackup(it); model.message("Библиотека сохранена") } }
    }
    val restore = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { model.action { model.message("Импортировано книг · ${model.storage.importBackup(it)}") } }
    }
    var selected by remember { mutableStateOf<SourceDescriptor?>(null) }
    var auth by remember { mutableStateOf<Provider?>(null) }
    val options = listOf(6,12,24)
    Panel("Настройки",close) {
        Section("Проверять главы")
        Connected(options.map { "$it ч" }, setOf(options.indexOf(pref.interval))) { i ->
            model.configure { it.copy(interval = options[i]) }
        }
        Toggle("Только по Wi-Fi",pref.wifi) { value -> model.configure { it.copy(wifi = value) } }
        Toggle("Предпереводить только на зарядке",pref.charging) { value -> model.configure { it.copy(charging = value) } }
        Meta("Касается автоскачивания новых глав. Ручной запуск переводит сразу.")
        Section("Трекеры")
        Provider.entries.forEachIndexed { i,p ->
            Segment(i,2,action = { auth = p }) {
                Name(p.title)
                Spacer(Modifier.weight(1f))
                Link("Настроить",R.drawable.ic_link) { auth = p }
            }
        }
        Section("Библиотека")
        Row {
            Link("Экспорт JSON",R.drawable.ic_download) { export.launch("Koma.json") }
            Link("Импорт",R.drawable.ic_file_open) { restore.launch(arrayOf("application/json","text/plain")) }
        }
        Section("Источники")
        Meta("Обзор и поиск охватывают все каталоги. Выбранные источники идут первыми при подборе перевода.")
        Spacer(Modifier.height(8.dp))
        val sources = model.sources.descriptors.sortedBy { d -> pref.priority.indexOf(d.id).takeIf { it >= 0 } ?: Int.MAX_VALUE }
        sources.forEachIndexed { i,d ->
            Segment(i,sources.size,action = { selected = d }) {
                val n = pref.priority.indexOf(d.id)
                Column(Modifier.weight(1f)) {
                    Name(meta(if (n >= 0) "${n+1}" else null,d.name))
                    Meta(meta(d.language.uppercase(),pref.mirrors[d.id]?.ifBlank { null } ?: d.domains.firstOrNull()))
                }
                Symbol(R.drawable.ic_chevron_right,"Настроить ${d.name}")
            }
        }
    }
    auth?.let { Account(it) { auth = null } }
    selected?.let { d ->
        var host by remember { mutableStateOf(pref.mirrors[d.id].orEmpty()) }
        var error by remember { mutableStateOf<String?>(null) }
        var web by remember { mutableStateOf<String?>(null) }
        val enabled = d.id in pref.priority
        Panel(d.name,{ selected = null }) {
            Toggle("Искать здесь",enabled) { on ->
                if (!on && pref.priority.size == 1) error = "Оставь хотя бы один источник"
                else model.configure { it.copy(priority = if (on) it.priority + d.id else it.priority - d.id) }
            }
            Link("Искать в первую очередь") {
                model.configure { it.copy(priority = listOf(d.id) + (it.priority - d.id)) }
            }
            OutlinedTextField(host,{ host = it },Modifier.fillMaxWidth(),label = { Text("Домен или зеркало") },
                placeholder = { Text(d.domains.firstOrNull().orEmpty()) },singleLine = true)
            d.domains.forEach { preset -> Link(preset) { host = preset } }
            Link("Войти на сайт",R.drawable.ic_link) {
                val raw = host.ifBlank { d.domains.firstOrNull().orEmpty() }.trim().removePrefix("https://").trimEnd('/')
                val target = runCatching { java.net.IDN.toASCII(raw) }.getOrDefault("")
                if (target.matches(Regex("[a-zA-Z0-9.-]+[.][a-zA-Z0-9-]+"))) web = "https://$target/"
                else error = "Укажи корректный домен"
            }
            error?.let { Notice(it) }
            Button({
                model.action {
                    try {
                        model.app.change { it.copy(mirrors = it.mirrors + (d.id to host)) }
                        model.refresh()
                        selected = null
                    } catch (e: Exception) { error = e.message }
                }
            },Modifier.fillMaxWidth()) { Text("Сохранить") }
        }
        web?.let { Browser(it) { web = null; model.refresh() } }
    }
}

@Composable
private fun Account(p: Provider, close: () -> Unit) {
    val model = vm
    val ctx = LocalContext.current
    val api = model.app.trackers
    var id by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var authorized by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var user by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        runCatching { api.credentials(p) }.onSuccess {
            id = it.first
            secret = it.second
            authorized = it.third
        }.onFailure { error = it.message }
    }
    Panel(p.title,close) {
        Meta("Адрес возврата · ${p.redirect}")
        OutlinedTextField(id,{ id = it },Modifier.fillMaxWidth(),singleLine = true,label = { Text("Client ID") })
        OutlinedTextField(secret,{ secret = it },Modifier.fillMaxWidth(),singleLine = true,
            visualTransformation = PasswordVisualTransformation(),label = { Text("Client secret") })
        if (p == Provider.SHIKIMORI) Meta("Для публичного клиента с PKCE оставь secret пустым.")
        error?.let { Notice(it) }
        user?.let { Name(it) }
        if (!authorized) Button({
            model.action {
                try {
                    val url = api.authorize(p,id.trim(),secret.trim())
                    CustomTabsIntent.Builder().build().launchUrl(ctx,url)
                    close()
                } catch (e: Exception) { error = e.message }
            }
        },Modifier.fillMaxWidth()) { Text("Войти через ${p.title}") }
        else {
            Link("Проверить подключение", R.drawable.ic_refresh) {
                model.action {
                    try { user = api.verify(p); error = null }
                    catch (e: Exception) { error = e.message }
                }
            }
            Link("Отключить и удалить привязки") { model.action { api.disconnect(p); close() } }
        }
    }
}

@Composable
fun BindingDialog(book: LibraryItem, entries: List<ChapterItem>, close: () -> Unit) {
    val model = vm
    var tracker by remember { mutableStateOf(Provider.ANILIST) }
    var id by remember { mutableStateOf("") }
    var score by remember { mutableStateOf("") }
    var progress by remember { mutableStateOf("") }
    var status by remember { mutableStateOf(book.status) }
    var error by remember { mutableStateOf<String?>(null) }
    var bound by remember { mutableStateOf(false) }
    var login by remember { mutableStateOf(false) }
    var revision by remember { mutableIntStateOf(0) }
    LaunchedEffect(tracker,revision) {
        val data = model.dao.bindings(book.key).find { it.tracker == tracker.name }?.let { Json.decodeFromString<Progress>(it.payload) }
        bound = data != null
        val guessed = if (tracker == Provider.ANILIST) book.manga.anilistId else book.manga.malId
        id = (data?.id ?: guessed)?.toString().orEmpty()
        status = data?.status ?: book.status
        score = data?.score?.toString().orEmpty()
        progress = (data?.chapter ?: entries.filter { it.read }.maxOfOrNull { it.number.toInt() } ?: 0).toString()
        error = null
    }
    Panel("Трекеры",close) {
        Connected(Provider.entries.map { it.title },setOf(tracker.ordinal)) { tracker = Provider.entries[it] }
        OutlinedTextField(id,{ id = it.filter(Char::isDigit) },Modifier.fillMaxWidth(),
            singleLine = true,label = { Text("ID манги в ${tracker.title}") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(progress,{ progress = it.filter(Char::isDigit) },Modifier.weight(1f),singleLine = true,label = { Text("Прочитано") })
            OutlinedTextField(score,{ score = it.filter(Char::isDigit) },Modifier.weight(1f),singleLine = true,label = { Text("Оценка 0–10") })
        }
        readingStatuses.forEach { (code,name) ->
            Row(Modifier.fillMaxWidth().clickable { status = code },verticalAlignment = Alignment.CenterVertically) {
                RadioButton(status == code,null,Modifier.padding(10.dp))
                Text(name)
            }
        }
        error?.let { Notice(it) }
        Link("Настроить вход",R.drawable.ic_link) { login = true }
        Button({
            model.action {
                if (id.toIntOrNull() == null || id.toInt() < 1 || progress.toIntOrNull() == null ||
                    (score.isNotBlank() && score.toIntOrNull() !in 0..10)) error = "Проверь ID, главу и оценку"
                else if (!model.app.trackers.credentials(tracker).third) login = true
                else {
                    model.app.trackers.set(book.key,tracker,Progress(id.toInt(),progress.toInt(),status,score.toIntOrNull()))
                    model.dao.save(book.copy(status = status))
                    close()
                }
            }
        },Modifier.fillMaxWidth()) { Text("Сохранить и синхронизировать") }
        if (bound) Link("Снять привязку") { model.action { model.app.trackers.set(book.key,tracker,null); revision++ } }
    }
    if (login) Account(tracker) { login = false }
}

@Composable
fun GlossaryDialog(mangaKey: String, mangaTitle: String, close: () -> Unit) {
    val model = vm
    val entries by remember(mangaKey) { model.dao.observeGlossary(mangaKey) }.collectAsStateWithLifecycle(emptyList())
    var source by remember { mutableStateOf("") }
    var target by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }
    Panel("Глоссарий", close) {
        if (mangaTitle.isNotBlank()) Meta(mangaTitle, 2)
        Meta("Имена персонажей и термины из этого списка закрепляются в контексте ИИ-перевода.")
        Spacer(Modifier.height(10.dp))
        OutlinedTextField(
            value = source, onValueChange = { source = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Оригинал (например, シェリダン)") }
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = target, onValueChange = { target = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("На русском (например, Шеридан)") }
        )
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(
            value = note, onValueChange = { note = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            label = { Text("Пояснение (необязательно, например: муж., детектив)") }
        )
        Spacer(Modifier.height(10.dp))
        Button(
            onClick = {
                val s = source.trim()
                val t = target.trim()
                if (s.isNotEmpty() && t.isNotEmpty()) {
                    val n = note.trim()
                    model.action { model.dao.putGlossary(GlossaryEntry(mangaKey, s, t, n)) }
                    source = ""
                    target = ""
                    note = ""
                }
            },
            enabled = source.isNotBlank() && target.isNotBlank(),
            modifier = Modifier.fillMaxWidth()
        ) { Text("Добавить термин") }
        if (entries.isNotEmpty()) {
            Section("Термины · ${entries.size}")
            entries.forEachIndexed { i, entry ->
                Segment(i, entries.size) {
                    Column(Modifier.weight(1f)) {
                        Name("${entry.source} → ${entry.target}", 2)
                        if (entry.note.isNotBlank()) Meta(entry.note, 2)
                    }
                    IconButton(
                        onClick = { model.action { model.dao.removeGlossary(mangaKey, entry.source) } },
                        modifier = Modifier.size(32.dp)
                    ) { Symbol(R.drawable.ic_delete, "Удалить термин") }
                }
            }
        }
    }
}

@Composable
fun Verify(challenge: Challenge, close: () -> Unit) {
    var open by remember(challenge) { mutableStateOf(false) }
    if (open) Browser(challenge.url) { close(); challenge.retry() }
    else AlertDialog(onDismissRequest = close,title = { Text("Проверка источника") },
        text = { Text(Uri.parse(challenge.url).host.orEmpty()) },
        confirmButton = { TextButton({ open = true }) { Text("Открыть проверку в браузере") } },
        dismissButton = { TextButton(close) { Text("Отмена") } })
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun Browser(url: String, close: () -> Unit) {
    var host by remember { mutableStateOf(Uri.parse(url).host.orEmpty()) }
    Dialog(onDismissRequest = close,properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.safeDrawingPadding().fillMaxSize()) {
            Column {
                Row(Modifier.fillMaxWidth().padding(10.dp),verticalAlignment = Alignment.CenterVertically) {
                    Text(host,Modifier.weight(1f),maxLines = 1,overflow = TextOverflow.Ellipsis)
                    Link("Вернуться",R.drawable.ic_arrow_back) { CookieManager.getInstance().flush(); close() }
                }
                AndroidView(factory = { ctx ->
                    WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = request.url.scheme != "https"
                            override fun onPageFinished(view: WebView, address: String) {
                                host = Uri.parse(address).host.orEmpty()
                                CookieManager.getInstance().flush()
                            }
                        }
                        if (Uri.parse(url).scheme == "https") loadUrl(url)
                    }
                },modifier = Modifier.fillMaxSize(),onRelease = { it.stopLoading(); it.destroy() })
            }
        }
    }
}

