package app.koma.reader

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import app.koma.reader.ml.MangaTranslator
import app.koma.reader.ml.normalizeProfile
import app.koma.reader.sources.*
import app.koma.reader.storage.*
import app.koma.reader.trackers.Trackers
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.koin.core.context.startKoin
import org.koin.dsl.module
import org.koin.android.ext.android.inject

@Serializable
data class Preferences(
    val profile: String = "litert_hymt3",
    val interval: Int = 12,
    val wifi: Boolean = true,
    val charging: Boolean = true,
    val priority: List<String> = listOf("remanga", "mangadex"),
    val mirrors: Map<String, String> = emptyMap(),
    val mode: Int = 0,
    val cols: Int = 3
)

private val Context.store by preferencesDataStore("koma")
private val options = stringPreferencesKey("settings")
private val json = Json { ignoreUnknownKeys = true }

class KomaApp : Application(), StorageHost, SingletonImageLoader.Factory {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val prefs = MutableStateFlow(Preferences())
    val settings = prefs.asStateFlow()
    private lateinit var client: okhttp3.OkHttpClient
    val sources: Sources by inject()
    val trackers: Trackers by inject()
    val translator: MangaTranslator by inject()
    override val storage: Storage by inject()

    override fun onCreate() {
        super.onCreate()
        // WebView can synchronously post to the main looper. Initialize before any
        // background worker can acquire a Koin singleton lock around CookieManager.
        client = createHttpClient(this)
        val app = this
        startKoin {
            modules(module {
                single { Sources(app, client) }
                single { MangaTranslator(app, client) }
                single { Storage(app).apply {
                    source = { if (it == "local") local else sources.source(it) }
                    download = { page, file -> sources.download(page, file) }
                    translator = get()
                    profile = { normalizeProfile(settings.value.profile) }
                    charging = { settings.value.charging }
                } }
                single { Trackers(app, storage.dao, client) }
            })
        }
        // Workers created by WorkManager after a cold start must use the persisted profile.
        val saved = try { runBlocking(Dispatchers.IO) { store.data.first()[options] } }
            catch (_: java.io.IOException) { null }
        val loaded = saved?.let { runCatching { json.decodeFromString<Preferences>(it) }.getOrNull() } ?: Preferences()
        prefs.value = loaded.copy(profile = normalizeProfile(loaded.profile))
        prefs.value.mirrors.forEach { (id, host) -> runCatching { sources.setDomain(id, host) } }
        scope.launch { settings.map { it.charging }.distinctUntilChanged().drop(1).collect { storage.chargingChanged() } }
        scope.launch {
            settings.map { it.interval to it.wifi }.distinctUntilChanged().collect { (hours, wifi) ->
                storage.schedule(hours, wifi)
            }
        }
        // Protect active background chapter workers from ON_STOP / TRIM_MEMORY_UI_HIDDEN unload,
        // while still reclaiming warm LLM RAM immediately when idle in background (Android 14–16 safe).
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                translator.onAppForeground()
            }
            override fun onStop(owner: LifecycleOwner) {
                translator.onAppBackground(urgent = false)
            }
        })
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when {
            // Note: TRIM_MEMORY_RUNNING_CRITICAL (15) < TRIM_MEMORY_UI_HIDDEN (20), so compare exact equality
            // for running-critical and >= TRIM_MEMORY_MODERATE (60) for background OOM pressure.
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> translator.onAppBackground(urgent = true)
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> translator.onAppBackground(urgent = false)
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        translator.onAppBackground(urgent = true)
    }

    suspend fun change(block: (Preferences) -> Preferences) {
        store.edit { data ->
            val old = prefs.value
            val next = block(old).let { it.copy(profile = normalizeProfile(it.profile)) }
            require(next.priority.isNotEmpty())
            (old.mirrors.keys - next.mirrors.keys).forEach { sources.setDomain(it, "") }
            next.mirrors.forEach { (id, host) ->
                if (host != old.mirrors[id]) sources.setDomain(id, host)
            }
            data[options] = json.encodeToString(next)
            prefs.value = next
        }
    }

    override fun newImageLoader(context: Context) = ImageLoader.Builder(context)
        .components { add(OkHttpNetworkFetcherFactory(callFactory = { client })) }.build()
}
