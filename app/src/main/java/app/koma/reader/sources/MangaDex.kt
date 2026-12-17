package app.koma.reader.sources

import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.core.MangaSource
import app.koma.reader.core.OriginType
import app.koma.reader.core.Page
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.SourceDescriptor
import app.koma.reader.core.canonicalGenreOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.OffsetDateTime
import javax.net.ssl.SSLHandshakeException

internal fun JSONObject.string(key: String): String? =
    if (isNull(key)) null else optString(key).takeIf(String::isNotBlank)

internal fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

internal fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { if (isNull(it)) null else getString(it) }

private fun JSONObject.translations() = keys().asSequence().mapNotNull { string(it) }.toList()
private fun JSONObject.localized() =
    string("ru") ?: string("en") ?: string("ja-ro") ?: string("ja") ?: translations().firstOrNull()

internal class MangaDex(private val client: OkHttpClient) : MangaSource {
    override val descriptor = SourceDescriptor("mangadex", "MangaDex", "multi", listOf("mangadex.org"))
    @Volatile var domain: String = descriptor.domains.first()
    private val languages = listOf("ru", "en", "ja", "ko", "zh", "zh-hk")
    private val tagLock = Mutex()
    @Volatile private var cachedTags: TagIndex? = null

    private data class TagIndex(
        val byCanonicalGenre: Map<String, String>,
        val oneshotId: String?
    )

    private suspend fun tagIndex(): TagIndex {
        cachedTags?.let { return it }
        return tagLock.withLock {
            cachedTags?.let { return@withLock it }
            val byGenre = mutableMapOf<String, String>()
            var oneshot: String? = null
            val data = try {
                json(api("manga/tag").build()).getJSONArray("data").objects()
            } catch (e: CancellationException) {
                throw e
            } catch (_: IOException) {
                emptyList()
            }
            for (item in data) {
                val id = item.string("id") ?: continue
                val attrs = item.optJSONObject("attributes") ?: continue
                val nameEn = attrs.optJSONObject("name")?.string("en")?.trim() ?: continue
                val canonical = canonicalGenreOrNull(nameEn)
                if (canonical != null && canonical !in byGenre) {
                    byGenre[canonical] = id
                }
                if (nameEn.equals("Oneshot", ignoreCase = true) || nameEn.equals("One-Shot", ignoreCase = true)) {
                    oneshot = id
                }
            }
            TagIndex(byGenre, oneshot).also {
                if (byGenre.isNotEmpty() || oneshot != null) cachedTags = it
            }
        }
    }

    private fun api(path: String): HttpUrl.Builder =
        HttpUrl.Builder().scheme("https").host("api.$domain").addPathSegments(path)
    private fun HttpUrl.Builder.withMetadata() = addQueryParameter("includes[]", "cover_art")
        .addQueryParameter("includes[]", "author")

    private suspend fun json(url: HttpUrl): JSONObject {
        val request = Request.Builder().url(url)
            .header("User-Agent", KOMA_AGENT)
            .header("Accept", "application/json")
            .build()
        try {
            return client.fetch(request) { response ->
                val body = response.body.string().trimStart { it.isWhitespace() || it == '\uFEFF' }
                if (body.startsWith("<") || response.body.contentType()?.subtype == "html") {
                    val sample = body.take(16_384).lowercase()
                    if (response.header("cf-mitigated") == "challenge" ||
                        "browser verification" in sample || "/challenge-platform/" in sample ||
                        "captcha" in sample
                    ) {
                        throw VerificationRequired(url.toString(), "MangaDex запрашивает проверку в браузере")
                    }
                    throw IOException("MangaDex вернул веб-страницу вместо данных. Проверь домен источника или повтори позже.")
                }
                if (!body.startsWith("{")) throw IOException("MangaDex вернул нечитаемый ответ. Повтори позже.")
                val json = JSONObject(body)
                if (json.string("result") != "ok") throw IOException("MangaDex не смог обработать запрос.")
                json
            }
        } catch (e: JSONException) {
            throw IOException("MangaDex вернул повреждённые данные. Повтори позже.", e)
        } catch (e: SSLHandshakeException) {
            throw IOException("Не удалось установить защищённое соединение с MangaDex. Проверь сеть.", e)
        }
    }

    override suspend fun search(query: String) = catalog("relevance", query)
    override suspend fun getLatest(): List<Manga> {
        val list = catalog("latestUploadedChapter")
        return if (list.isEmpty()) list else attachRatings(list)
    }

    override suspend fun getTrending() = ranked("followedCount")

    override suspend fun browse(filter: SearchFilter, page: Int): List<Manga> {
        val needsTags = filter.genres.isNotEmpty() ||
            filter.excludedGenres.isNotEmpty() ||
            OriginType.ONESHOT in filter.origins
        val tags = if (needsTags) tagIndex() else null
        val includeIds = buildList {
            if (tags != null) {
                filter.genres.mapNotNull { canonicalGenreOrNull(it) ?: it }.forEach { g ->
                    tags.byCanonicalGenre[g]?.let(::add)
                }
                if (OriginType.ONESHOT in filter.origins) {
                    tags.oneshotId?.let(::add)
                }
            }
        }.distinct()
        val excludeIds = buildList {
            if (tags != null) {
                filter.excludedGenres.mapNotNull { canonicalGenreOrNull(it) ?: it }.forEach { g ->
                    tags.byCanonicalGenre[g]?.let(::add)
                }
            }
        }.distinct()

        val isTextSearch = filter.query.isNotBlank()
        val effectiveSort = if (isTextSearch && filter.sort == CatalogSort.POPULAR) {
            CatalogSort.RELEVANCE
        } else {
            filter.sort
        }
        val orderKey = when (effectiveSort) {
            CatalogSort.POPULAR -> "followedCount"
            CatalogSort.RATING -> "rating"
            CatalogSort.NEWEST -> "createdAt"
            CatalogSort.UPDATED -> "latestUploadedChapter"
            CatalogSort.RELEVANCE -> if (isTextSearch) "relevance" else "followedCount"
        }

        val limit = 24
        val offset = (page.coerceAtLeast(0) * limit)

        fun buildUrl(requireAvailableChapters: Boolean): HttpUrl = api("manga").withMetadata().apply {
            addQueryParameter("limit", limit.toString())
            if (offset > 0) addQueryParameter("offset", offset.toString())
            addQueryParameter("order[$orderKey]", "desc")
            if (requireAvailableChapters) {
                addQueryParameter("hasAvailableChapters", "true")
                languages.forEach { addQueryParameter("availableTranslatedLanguage[]", it) }
            }
            addQueryParameter("contentRating[]", "safe")
            addQueryParameter("contentRating[]", "suggestive")
            if (isTextSearch) {
                addQueryParameter("contentRating[]", "erotica")
                addQueryParameter("title", filter.query.trim())
            }
            includeIds.forEach { addQueryParameter("includedTags[]", it) }
            if (includeIds.size > 1) addQueryParameter("includedTagsMode", "AND")
            excludeIds.forEach { addQueryParameter("excludedTags[]", it) }
            filter.origins.forEach { origin ->
                when (origin) {
                    OriginType.MANGA_JP -> addQueryParameter("originalLanguage[]", "ja")
                    OriginType.MANHWA_KR -> addQueryParameter("originalLanguage[]", "ko")
                    OriginType.MANHUA_CN -> {
                        addQueryParameter("originalLanguage[]", "zh")
                        addQueryParameter("originalLanguage[]", "zh-hk")
                    }
                    OriginType.ONESHOT -> Unit
                }
            }
            filter.statuses.forEach { status ->
                when (status) {
                    PublishStatus.ONGOING -> addQueryParameter("status[]", "ongoing")
                    PublishStatus.COMPLETED -> addQueryParameter("status[]", "completed")
                    PublishStatus.HIATUS -> addQueryParameter("status[]", "hiatus")
                }
            }
        }.build()

        var list = json(buildUrl(requireAvailableChapters = true))
            .getJSONArray("data").objects().map(::parseManga).distinctBy { it.key }
        if (list.isEmpty() && isTextSearch && page == 0) {
            list = json(buildUrl(requireAvailableChapters = false))
                .getJSONArray("data").objects().map(::parseManga).distinctBy { it.key }
        }
        if (list.isEmpty()) return list
        if (!isTextSearch) {
            return attachRatings(list)
        }
        return list
    }

    private suspend fun attachRatings(list: List<Manga>): List<Manga> {
        val url = api("statistics/manga").apply { list.forEach { addQueryParameter("manga[]", it.id) } }
        val statistics = try {
            json(url.build()).optJSONObject("statistics") ?: return list
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return list
        }
        return list.map { item ->
            val stat = statistics.optJSONObject(item.id)
            val ratingObj = stat?.optJSONObject("rating")
            val score = ratingObj?.optDouble("bayesian")?.takeIf { it.isFinite() && it > 0 }
                ?: ratingObj?.optDouble("average")?.takeIf { it.isFinite() && it > 0 }
            val dist = ratingObj?.optJSONObject("distribution")
            val distVotes = dist?.let { d ->
                var sum = 0
                d.keys().forEach { k -> sum += d.optInt(k, 0).coerceAtLeast(0) }
                sum.takeIf { it > 0 }
            }
            val follows = stat?.optInt("follows", -1)?.takeIf { it >= 0 }
            item.copy(
                rating = score ?: item.rating,
                ratingVotes = distVotes ?: follows ?: item.ratingVotes
            )
        }
    }

    suspend fun ranked(order: String): List<Manga> {
        val list = catalog(order)
        if (list.isEmpty()) return list
        return attachRatings(list)
    }

    private suspend fun catalog(order: String, query: String? = null): List<Manga> {
        val url = api("manga").withMetadata().apply {
            addQueryParameter("limit", "20")
            addQueryParameter("order[$order]", "desc")
            addQueryParameter("hasAvailableChapters", "true")
            if (!query.isNullOrBlank()) addQueryParameter("title", query.trim())
            languages.forEach { addQueryParameter("availableTranslatedLanguage[]", it) }
        }.build()
        return json(url).getJSONArray("data").objects().map(::parseManga)
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val url = api("manga").addPathSegment(manga.id).withMetadata().build()
        val details = parseManga(json(url).getJSONObject("data"))
        return details.copy(
            rating = manga.rating, anilistId = details.anilistId ?: manga.anilistId,
            malId = details.malId ?: manga.malId, cover = details.cover.ifBlank { manga.cover }
        )
    }

    override suspend fun getChapters(manga: Manga): List<Chapter> {
        val chapters = mutableListOf<Chapter>()
        var offset = 0
        while (offset < 10_000) {
            val url = api("manga").addPathSegment(manga.id).addPathSegment("feed").apply {
                addQueryParameter("limit", "500")
                addQueryParameter("offset", offset.toString())
                addQueryParameter("order[volume]", "desc")
                addQueryParameter("order[chapter]", "desc")
                addQueryParameter("includeExternalUrl", "0")
                addQueryParameter("includes[]", "scanlation_group")
                languages.forEach { addQueryParameter("translatedLanguage[]", it) }
            }.build()
            val feed = json(url)
            val items = feed.getJSONArray("data").objects()
            if (items.isEmpty()) break
            chapters += items.mapNotNull { parseChapter(it, manga.id) }
            offset += items.size
            if (offset >= feed.getInt("total")) break
            delay(250)
        }
        return chapters.distinctBy { it.id }.sortedWith(
            compareByDescending<Chapter> { it.number }
                .thenBy { languages.indexOf(it.language) }
                .thenByDescending { it.publishedAt }
        )
    }

    override suspend fun getPages(chapter: Chapter): List<Page> {
        val result = json(api("at-home/server").addPathSegment(chapter.id).build())
        val base = result.getString("baseUrl").toHttpUrl()
        val data = result.getJSONObject("chapter")
        val hash = data.getString("hash")
        return data.getJSONArray("data").strings().map { file ->
            val url = base.newBuilder().addPathSegment("data").addPathSegment(hash).addPathSegment(file).build()
            Page(url.toString(), mapOf("User-Agent" to KOMA_AGENT), descriptor.id)
        }.ifEmpty { throw IOException("MangaDex не вернул страницы главы") }
    }

    internal fun parseManga(entry: JSONObject): Manga {
        val id = entry.getString("id")
        val attributes = entry.getJSONObject("attributes")
        val relations = entry.optJSONArray("relationships").objects()
        val main = attributes.getJSONObject("title")
        val others = attributes.optJSONArray("altTitles").objects()
        val title = main.string("ru") ?: others.firstNotNullOfOrNull { it.string("ru") }
            ?: main.localized() ?: others.firstNotNullOf { it.localized() }
        val cover = relations.firstOrNull { it.string("type") == "cover_art" }
            ?.optJSONObject("attributes")?.string("fileName")
        val links = attributes.optJSONObject("links")
        val availableLangs = attributes.optJSONArray("availableTranslatedLanguages").strings()
            .map { it.lowercase().substringBefore('-') }
            .filter { it in setOf("ru", "en", "ja", "ko", "zh") }
            .distinct()
            .sortedBy { listOf("ru", "en", "ja", "ko", "zh").indexOf(it) }
        return Manga(
            id, descriptor.id, title,
            aliases = (main.translations() + others.flatMap { it.translations() }).distinct() - title,
            url = "https://$domain/title/$id",
            cover = cover?.let { "https://uploads.$domain/covers/$id/$it.512.jpg" }.orEmpty(),
            author = relations.filter { it.string("type") == "author" }
                .mapNotNull { it.optJSONObject("attributes")?.string("name") }.joinToString(),
            description = attributes.optJSONObject("description")?.localized()
                ?.substringBefore("\n---")?.trim().orEmpty(),
            genres = attributes.optJSONArray("tags").objects().mapNotNull {
                it.optJSONObject("attributes")?.optJSONObject("name")?.localized()
            },
            status = when (attributes.string("status")) {
                "ongoing" -> "Выходит"
                "completed" -> "Завершена"
                "hiatus" -> "Приостановлена"
                "cancelled" -> "Выпуск прекращён"
                else -> ""
            },
            year = attributes.optInt("year").takeIf { it > 0 },
            anilistId = links?.string("al")?.toIntOrNull(),
            malId = links?.string("mal")?.toIntOrNull(),
            languages = availableLangs
        )
    }

    internal fun parseChapter(entry: JSONObject, mangaId: String): Chapter? {
        val data = entry.getJSONObject("attributes")
        if (data.string("externalUrl") != null || data.optBoolean("isUnavailable")) return null
        val language = data.getString("translatedLanguage")
        if (language !in languages) return null
        val id = entry.getString("id")
        val groups = entry.optJSONArray("relationships").objects()
            .filter { it.string("type") == "scanlation_group" }
            .mapNotNull { it.optJSONObject("attributes")?.string("name") }.distinct()
        val caption = (listOfNotNull(data.string("title")) + groups).joinToString(" · ")
        return Chapter(
            id, mangaId, descriptor.id, data.string("chapter")?.toDoubleOrNull() ?: 0.0,
            language.substringBefore('-'), caption,
            data.string("publishAt")?.let { OffsetDateTime.parse(it).toInstant().toEpochMilli() } ?: 0L,
            "https://$domain/chapter/$id"
        )
    }
}

