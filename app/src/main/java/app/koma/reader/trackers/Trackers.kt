@file:Suppress("DEPRECATION")

package app.koma.reader.trackers

import android.content.Context
import android.net.Uri
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import androidx.work.*
import app.koma.reader.BuildConfig
import app.koma.reader.KomaApp
import app.koma.reader.storage.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

enum class Provider(val title: String, val base: String, val clientId: String, val secret: String) {
    ANILIST("AniList", "https://anilist.co/api/v2", BuildConfig.ANILIST_CLIENT_ID, BuildConfig.ANILIST_CLIENT_SECRET),
    SHIKIMORI("Shikimori", "https://shikimori.io", BuildConfig.SHIKIMORI_CLIENT_ID, BuildConfig.SHIKIMORI_CLIENT_SECRET);
    val redirect get() = "koma://oauth/${name.lowercase()}"
}

class Trackers(private val context: Context, private val dao: KomaDao, private val client: OkHttpClient) {
    private val authLock = Mutex()
    private val progressLock = Mutex()
    private val vault by lazy {
        val master = MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
        EncryptedSharedPreferences.create(context, "oauth", master,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM)
    }
    private fun Provider.get(key: String, default: String = "") = vault.getString("$name.$key", default).orEmpty()
    private fun Provider.id() = get("id", clientId)
    private fun Provider.secretValue() = get("secret", secret)
    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    private fun random() = encode(ByteArray(32).also { SecureRandom().nextBytes(it) })

    suspend fun credentials(p: Provider) = withContext(Dispatchers.IO) {
        Triple(p.id(), p.secretValue(), p.get("access").isNotEmpty())
    }

    suspend fun authorize(p: Provider, id: String, secret: String): Uri = withContext(Dispatchers.IO) {
        require(id.isNotBlank()) { "Укажи client_id для ${p.title}" }
        require(p != Provider.ANILIST || secret.isNotBlank()) { "Для кода AniList нужен client_secret" }
        val state = random()
        val verifier = random()
        val url = Uri.parse("${p.base}/oauth/authorize").buildUpon()
            .appendQueryParameter("client_id", id)
            .appendQueryParameter("redirect_uri", p.redirect)
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("state", state)
        if (p == Provider.SHIKIMORI) {
            url.appendQueryParameter("scope", "user_rates")
                .appendQueryParameter("code_challenge", encode(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())))
                .appendQueryParameter("code_challenge_method", "S256")
        }
        check(vault.edit().putString("$p.pendingId", id).putString("$p.pendingSecret", secret)
            .putString("$p.state", state).putString("$p.verifier", verifier)
            .putLong("$p.started", System.currentTimeMillis()).commit())
        url.build()
    }

    suspend fun callback(uri: Uri) = withContext(Dispatchers.IO) {
        authLock.withLock {
            val p = Provider.entries.firstOrNull { uri.buildUpon().clearQuery().fragment(null).build().toString() == it.redirect }
                ?: error("Неизвестный адрес возврата")
            val state = p.get("state")
            require(state.isNotEmpty() && state == uri.getQueryParameter("state") &&
                System.currentTimeMillis() - vault.getLong("$p.started", 0) in 0L..900_000L) { "Начни вход заново" }
            check(vault.edit().remove("$p.state").commit())
            val code = uri.getQueryParameter("code") ?: error("Вход отменён")
            token(p, code)
            schedule()
            p.title
        }
    }

    private fun token(p: Provider, code: String? = null) {
        val id = if (code == null) p.id() else p.get("pendingId")
        val secret = if (code == null) p.secretValue() else p.get("pendingSecret")
        val form = FormBody.Builder().add("client_id", id)
        if (secret.isNotBlank()) form.add("client_secret", secret)
        if (code == null) {
            val refresh = p.get("refresh").ifBlank { error("Повтори вход в ${p.title}") }
            form.add("grant_type", "refresh_token").add("refresh_token", refresh)
        } else {
            form.add("grant_type", "authorization_code").add("code", code).add("redirect_uri", p.redirect)
            if (p == Provider.SHIKIMORI) form.add("code_verifier", p.get("verifier"))
        }
        val data = request("${p.base}/oauth/token", body = form.build()).jsonObject
        val access = data.getValue("access_token").jsonPrimitive.content
        val seconds = data["expires_in"]?.jsonPrimitive?.longOrNull ?: 3600L
        val edit = vault.edit().putString("$p.id", id).putString("$p.secret", secret)
            .putString("$p.access", access).putString("$p.refresh", data["refresh_token"]?.jsonPrimitive?.contentOrNull.orEmpty())
            .putLong("$p.until", System.currentTimeMillis() + seconds * 1000)
        if (code != null) edit.remove("$p.verifier").remove("$p.pendingId").remove("$p.pendingSecret")
        check(edit.commit())
    }

    private class HttpError(val code: Int) : IOException("HTTP $code")
    private fun request(url: String, access: String? = null, body: RequestBody? = null, patch: Boolean = false): JsonElement {
        val req = Request.Builder().url(url).header("User-Agent", "Koma").header("Accept", "application/json")
        if (access != null) req.header("Authorization", "Bearer $access")
        if (body != null) req.method(if (patch) "PATCH" else "POST", body)
        return client.newCall(req.build()).execute().use {
            if (!it.isSuccessful) throw HttpError(it.code)
            Json.parseToJsonElement(it.body.string())
        }
    }

    private fun JsonObject.body() = toString().toRequestBody("application/json".toMediaType())
    private fun graph(access: String, query: String, vars: JsonObject = JsonObject(emptyMap())): JsonObject {
        val response = request("https://graphql.anilist.co", access, buildJsonObject {
            put("query", query)
            put("variables", vars)
        }.body()).jsonObject
        check("errors" !in response) { "AniList отклонил запрос" }
        return response.getValue("data").jsonObject
    }

    private suspend fun <T> authenticated(p: Provider, action: (String) -> T) = withContext(Dispatchers.IO) {
        authLock.withLock {
            check(p.get("access").isNotBlank()) { "Войди в ${p.title}" }
            if (vault.getLong("$p.until", 0) < System.currentTimeMillis() + 30000) token(p)
            try {
                action(p.get("access"))
            } catch (e: HttpError) {
                if (e.code != 401 || p != Provider.SHIKIMORI) throw e
                token(p)
                action(p.get("access"))
            }
        }
    }

    private fun who(p: Provider, access: String) = request("${p.base}/api/users/whoami", access).jsonObject
    suspend fun verify(p: Provider) = authenticated(p) { access ->
        if (p == Provider.ANILIST) graph(access, "query { Viewer { name } }").getValue("Viewer").jsonObject.getValue("name").jsonPrimitive.content
        else who(p, access).getValue("nickname").jsonPrimitive.content
    }

    private suspend fun push(tracker: String, progress: Progress) {
        val p = Provider.valueOf(tracker)
        authenticated(p) { access ->
            if (p == Provider.ANILIST) {
                val score = if (progress.score != null) ", scoreRaw: \$scoreRaw" else ""
                val arg = if (progress.score != null) ", \$scoreRaw: Int" else ""
                graph(access, "mutation(\$mediaId:Int!, \$progress:Int!, \$status:MediaListStatus!$arg) {" +
                    " SaveMediaListEntry(mediaId:\$mediaId, progress:\$progress, status:\$status$score) { id } }", progress.anilist())
            } else {
                val user = who(p, access).getValue("id").jsonPrimitive.int
                val url = "${p.base}/api/v2/user_rates"
                val existing = request("$url?user_id=$user&target_type=Manga&target_id=${progress.id}", access).jsonArray
                    .firstOrNull { it.jsonObject["target_id"]?.jsonPrimitive?.intOrNull == progress.id }
                    ?.jsonObject?.getValue("id")?.jsonPrimitive?.int
                request(if (existing == null) url else "$url/$existing", access, progress.shikimori(user).body(), existing != null)
            }
        }
    }

    suspend fun disconnect(p: Provider) = withContext(Dispatchers.IO) {
        authLock.withLock {
            progressLock.withLock {
                val editor = vault.edit()
                vault.all.keys.filter { it.startsWith("$p.") }.forEach { editor.remove(it) }
                check(editor.commit())
                dao.clearTracker(p.name)
            }
        }
    }

    private fun schedule() {
        val work = OneTimeWorkRequestBuilder<SyncWorker>().setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        ).build()
        WorkManager.getInstance(context).enqueueUniqueWork("sync-reading", ExistingWorkPolicy.APPEND_OR_REPLACE, work)
    }

    private suspend fun save(key: String, tracker: String, progress: Progress) {
        val payload = Json.encodeToString(progress)

        dao.bindAndQueue(TrackerBinding(key, tracker, payload))
    }

    suspend fun set(key: String, provider: Provider, progress: Progress?) = progressLock.withLock {
        if (progress == null) {
            dao.unbind(key, provider.name)

        } else {
            save(key, provider.name, progress)
            schedule()
        }
    }

    suspend fun read(key: String, chapter: Int) = progressLock.withLock {
        var changed = false
        for (binding in dao.bindings(key)) {
            val old = Json.decodeFromString<Progress>(binding.payload)
            val new = old.advance(chapter)
            if (old != new) {
                save(key, binding.tracker, new)
                changed = true
            }
        }
        if (changed) schedule()
    }

    suspend fun flush() = flushQueue(dao.pending(), ::push, dao::clearPending)
}

class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val errors = (applicationContext as KomaApp).trackers.flush()
        return if (errors.isEmpty()) Result.success() else Result.retry()
    }
}

