package app.koma.reader.sources

import android.content.Context
import android.util.Log
import app.koma.reader.core.CANONICAL_GENRE_TO_EN
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.MangaSource
import app.koma.reader.core.OriginType
import app.koma.reader.core.Page
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.SourceDescriptor
import app.koma.reader.core.canonicalGenreOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.model.MangaSource as ParserSource
import java.io.File
import java.io.IOException
import java.text.Normalizer
import java.util.concurrent.ConcurrentHashMap

class Sources internal constructor(private val client: OkHttpClient) {
    constructor(context: Context, client: OkHttpClient = createHttpClient(context)) : this(client)

    private val dex = MangaDex(client)
    private val kotatsu = Kotatsu(client)
    private val hosts = ConcurrentHashMap<String, Semaphore>()

    val descriptors: List<SourceDescriptor> by lazy {
        listOf(dex.descriptor) + kotatsu.sources.values.map { it.descriptor }
    }

    fun source(id: String): MangaSource = when (id) {
        dex.descriptor.id -> dex
        else -> kotatsu.sources[id] ?: throw IOException("Неизвестный источник $id")
    }

    fun setDomain(id: String, domain: String) {
        val raw = domain.trim().removePrefix("https://").removeSuffix("/")
        val host = if (raw.isEmpty()) "" else {
            require(raw.none { it in ":/@?#\\%" || it.isWhitespace() } && '.' in raw) { "Укажи домен без пути и порта" }
            "https://$raw/".toHttpUrl().host
        }
        if (id == dex.descriptor.id) {
            dex.domain = host.removePrefix("api.").ifBlank { dex.descriptor.domains.first() }
        } else {
            kotatsu.setDomain(id, if (id == "remanga") host.removePrefix("api.") else host)
        }
    }

    suspend fun trending() = selection(true)
    suspend fun popular() = selection(false)

    // Public catalogues only. Tracker credentials and reading history stay out of these requests.
    internal suspend fun recommendations(id: String, page: Int): List<Manga> = when (id) {
        "shikimori" -> shikimori(page)
        "anilist" -> aniListBrowse(SearchFilter(), page)
        else -> source(id).browse(SearchFilter(), page)
    }

    private suspend fun shikimori(page: Int): List<Manga> {
        val base = "https://shikimori.io".toHttpUrl()
        val url = base.newBuilder().addPathSegments("api/mangas")
            .addQueryParameter("order", "ranked")
            .addQueryParameter("safe", "true")
            .addQueryParameter("page", (page + 1).toString())
            .addQueryParameter("limit", "24").build()
        return client.fetch(Request.Builder().url(url).header("Accept", "application/json").build()) { response ->
            JSONArray(response.body.string()).objects().mapNotNull { row ->
                val id = row.optInt("id").takeIf { it > 0 } ?: return@mapNotNull null
                if (row.string("kind") in setOf("novel", "light_novel")) return@mapNotNull null
                val names = listOfNotNull(row.string("russian"), row.string("name")).distinct()
                val cover = row.optJSONObject("image")?.string("original") ?: return@mapNotNull null
                Manga(
                    id = id.toString(), sourceId = "shikimori", malId = id,
                    title = names.firstOrNull() ?: return@mapNotNull null, aliases = names.drop(1),
                    year = row.string("aired_on")?.take(4)?.toIntOrNull(),
                    rating = row.optDouble("score").takeIf { it in 0.01..10.0 },
                    cover = base.resolve(cover)?.toString() ?: return@mapNotNull null,
                    url = row.string("url")?.let { base.resolve(it) }?.toString().orEmpty()
                )
            }
        }
    }

    suspend fun browse(filter: SearchFilter, page: Int = 0): List<Manga> =
        browse(filter, listOf("mangadex", "remanga"), page, null)

    suspend fun browse(
        filter: SearchFilter,
        priority: List<String>,
        page: Int = 0,
        onPartial: ((List<Manga>) -> Unit)? = null
    ): List<Manga> {
        val effective = filter.withEffectiveSort()
        val singleSource = effective.sourceId?.trim()?.takeIf { it.isNotEmpty() }
        if (singleSource != null) {
            val raw = if (singleSource == "anilist") {
                aniListBrowse(effective, page)
            } else {
                source(singleSource).browse(effective, page)
            }
            return raw.distinctBy { it.key }.also { if (it.isNotEmpty()) onPartial?.invoke(it) }
        }

        val isTextSearch = effective.query.isNotBlank()
        val prioritized = priority.distinct().filter { it.isNotBlank() && it != "local" }
        val targets = if (isTextSearch) {
            (prioritized + descriptors.map { it.id })
                .distinct()
                .filter { it.isNotBlank() && it != "local" }
                .ifEmpty { listOf("mangadex", "remanga") }
        } else {
            prioritized.take(3).ifEmpty { listOf("mangadex", "remanga") }
        }
        val includeAniList = isTextSearch || effective.hasFilters
        val timeoutMs = if (isTextSearch) 4_500L else 6_500L

        // Launch order puts top user priority + AniList in the very first concurrency wave.
        val aniListRank = minOf(prioritized.size, targets.size)
        val rankedEntries = buildList<Pair<Int, String>> {
            targets.forEachIndexed { idx, id ->
                val rank = if (includeAniList && idx >= aniListRank) idx + 1 else idx
                add(rank to id)
            }
            if (includeAniList) {
                add(aniListRank to "anilist")
            }
        }.sortedBy { it.first }

        return coroutineScope {
            val gate = Semaphore(10)
            val mergeLock = Mutex()
            val completed = sortedMapOf<Int, List<Manga>>()
            var verification: VerificationRequired? = null
            var lastError: Exception? = null

            fun mergeCompletedLocked(): List<Manga> {
                val buckets = completed.values.filter { it.isNotEmpty() }
                if (buckets.isEmpty()) return emptyList()
                val maxLen = buckets.maxOf { it.size }
                return buildList {
                    for (i in 0 until maxLen) {
                        for (bucket in buckets) {
                            bucket.getOrNull(i)?.let(::add)
                        }
                    }
                }.distinctBy { it.anilistId?.let { id -> "al-$id" } ?: normalized(it.title) }
                    .distinctBy { it.key }
            }

            val jobs = rankedEntries.map { (rank, id) ->
                async {
                    gate.withPermit {
                        val hit = try {
                            withTimeoutOrNull(timeoutMs) {
                                if (id == "anilist") {
                                    aniListBrowse(effective, page)
                                } else {
                                    source(id).browse(effective, page)
                                }
                            } ?: run {
                                warnSearch("browse($id, q='${effective.query}') timed out after ${timeoutMs}ms")
                                emptyList()
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: VerificationRequired) {
                            warnSearch("browse($id, q='${effective.query}') failed: VerificationRequired: ${e.message}")
                            mergeLock.withLock { if (verification == null) verification = e }
                            emptyList()
                        } catch (e: Exception) {
                            warnSearch("browse($id, q='${effective.query}') failed: ${e.javaClass.simpleName}: ${e.message}")
                            mergeLock.withLock { if (lastError == null) lastError = e }
                            emptyList()
                        }
                        if (hit.isNotEmpty()) {
                            val merged = mergeLock.withLock {
                                completed[rank] = hit
                                mergeCompletedLocked()
                            }
                            onPartial?.invoke(merged)
                        }
                    }
                }
            }
            jobs.forEach { it.await() }

            val finalMerged = mergeLock.withLock { mergeCompletedLocked() }
            if (finalMerged.isEmpty()) {
                verification?.let { throw it }
                lastError?.let { throw it }
            }
            finalMerged
        }
    }

    private fun SearchFilter.withEffectiveSort(): SearchFilter =
        if (query.isNotBlank() && sort == CatalogSort.POPULAR) copy(sort = CatalogSort.RELEVANCE) else this

    private fun warnSearch(msg: String) {
        runCatching { Log.w("KomaSearch", msg) }
    }

    internal suspend fun aniListBrowse(
        filter: SearchFilter,
        page: Int = 0,
        perPage: Int = 20,
        minScore: Int? = null,
        maxPopularity: Int? = null
    ): List<Manga> {
        val countryOrigins = filter.origins.mapNotNull {
            when (it) {
                OriginType.MANGA_JP -> "JP"
                OriginType.MANHWA_KR -> "KR"
                OriginType.MANHUA_CN -> "CN"
                OriginType.ONESHOT -> null
            }
        }.distinct()
        val onlyOneshot = filter.origins == setOf(OriginType.ONESHOT)
        val formats = if (onlyOneshot) listOf("ONE_SHOT") else listOf("MANGA", "ONE_SHOT")

        val genresIn = filter.genres.mapNotNull { CANONICAL_GENRE_TO_EN[canonicalGenreOrNull(it) ?: it] }.distinct()
        val genresNotIn = filter.excludedGenres.mapNotNull { CANONICAL_GENRE_TO_EN[canonicalGenreOrNull(it) ?: it] }.distinct()
        val statusesIn = filter.statuses.map {
            when (it) {
                PublishStatus.ONGOING -> "RELEASING"
                PublishStatus.COMPLETED -> "FINISHED"
                PublishStatus.HIATUS -> "HIATUS"
            }
        }.distinct()
        val effectiveSort = if (filter.query.isNotBlank() && filter.sort == CatalogSort.POPULAR) {
            CatalogSort.RELEVANCE
        } else {
            filter.sort
        }
        val sort = when (effectiveSort) {
            CatalogSort.POPULAR -> listOf("POPULARITY_DESC")
            CatalogSort.RATING -> listOf("SCORE_DESC", "POPULARITY_DESC")
            CatalogSort.NEWEST -> listOf("START_DATE_DESC", "POPULARITY_DESC")
            CatalogSort.UPDATED -> listOf("UPDATED_AT_DESC", "POPULARITY_DESC")
            CatalogSort.RELEVANCE -> if (filter.query.isNotBlank()) {
                listOf("SEARCH_MATCH", "POPULARITY_DESC")
            } else {
                listOf("POPULARITY_DESC")
            }
        }

        val variables = JSONObject()
            .put("page", page.coerceAtLeast(0) + 1)
            .put("perPage", if (countryOrigins.size > 1) maxOf(perPage, 30) else perPage)
            .put("formats", JSONArray(formats))
            .put("sort", JSONArray(sort))
        val args = mutableListOf(
            "type: MANGA",
            "format_in: \$formats",
            "isAdult: false",
            "sort: \$sort"
        )
        val decls = mutableListOf(
            "\$page: Int!",
            "\$perPage: Int!",
            "\$formats: [MediaFormat]",
            "\$sort: [MediaSort]"
        )

        if (filter.query.isNotBlank()) {
            decls += "\$search: String"
            args += "search: \$search"
            variables.put("search", filter.query.trim())
        }
        if (genresIn.isNotEmpty()) {
            decls += "\$genreIn: [String]"
            args += "genre_in: \$genreIn"
            variables.put("genreIn", JSONArray(genresIn))
        }
        if (genresNotIn.isNotEmpty()) {
            decls += "\$genreNotIn: [String]"
            args += "genre_not_in: \$genreNotIn"
            variables.put("genreNotIn", JSONArray(genresNotIn))
        }
        if (countryOrigins.size == 1) {
            decls += "\$country: CountryCode"
            args += "countryOfOrigin: \$country"
            variables.put("country", countryOrigins.single())
        }
        if (statusesIn.isNotEmpty()) {
            decls += "\$statusIn: [MediaStatus]"
            args += "status_in: \$statusIn"
            variables.put("statusIn", JSONArray(statusesIn))
        }
        if (minScore != null) {
            decls += "\$minScore: Int"
            args += "averageScore_greater: \$minScore"
            variables.put("minScore", minScore)
        }
        if (maxPopularity != null) {
            decls += "\$maxPop: Int"
            args += "popularity_lesser: \$maxPop"
            variables.put("maxPop", maxPopularity)
        }

        val query = """
            query(${decls.joinToString(", ")}) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                media(${args.joinToString(", ")}) {
                  id idMal status countryOfOrigin title { english romaji native } synonyms
                  coverImage { extraLarge large } startDate { year }
                  genres averageScore description(asHtml: false) siteUrl
                }
              }
            }
        """.trimIndent()
        val payload = JSONObject().put("query", query).put("variables", variables)
            .toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://graphql.anilist.co/").post(payload).build()
        return client.fetch(request) { response ->
            val json = JSONObject(response.body.string())
            val errors = json.optJSONArray("errors").objects()
            if (errors.isNotEmpty()) throw IOException(errors.first().string("message") ?: "Ошибка AniList")
            val media = json.getJSONObject("data").getJSONObject("Page").getJSONArray("media").objects()
            media.filter { item ->
                countryOrigins.size <= 1 || item.string("countryOfOrigin") in countryOrigins
            }.map(::parseAniListMedia)
        }
    }

    internal suspend fun aniListRecommendations(anilistId: Int, perPage: Int = 14): List<Manga> {
        val query = """
            query(${'$'}id: Int!, ${'$'}perPage: Int!) {
              Media(id: ${'$'}id, type: MANGA) {
                recommendations(page: 1, perPage: ${'$'}perPage, sort: [RATING_DESC]) {
                  nodes {
                    rating
                    mediaRecommendation {
                      id idMal type isAdult status countryOfOrigin
                      title { english romaji native } synonyms
                      coverImage { extraLarge large } startDate { year }
                      genres averageScore description(asHtml: false) siteUrl
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val payload = JSONObject()
            .put("query", query)
            .put("variables", JSONObject().put("id", anilistId).put("perPage", perPage))
            .toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://graphql.anilist.co/").post(payload).build()
        return client.fetch(request) { response ->
            val json = JSONObject(response.body.string())
            val errors = json.optJSONArray("errors").objects()
            if (errors.isNotEmpty()) throw IOException(errors.first().string("message") ?: "Ошибка AniList")
            val nodes = json.optJSONObject("data")
                ?.optJSONObject("Media")
                ?.optJSONObject("recommendations")
                ?.optJSONArray("nodes")
                .objects()
            nodes.mapNotNull { node ->
                val rec = node.optJSONObject("mediaRecommendation") ?: return@mapNotNull null
                if (rec.optBoolean("isAdult", false)) return@mapNotNull null
                if (rec.string("type") != null && rec.string("type") != "MANGA") return@mapNotNull null
                parseAniListMedia(rec)
            }
        }
    }

    internal suspend fun relatedManga(manga: Manga): List<Manga> {
        val alId = manga.anilistId
        if (alId != null) {
            val alRecs = try {
                withTimeoutOrNull(6_500) { aniListRecommendations(alId) }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (alRecs.isNotEmpty()) return alRecs
        }
        val kt = kotatsu.sources[manga.sourceId]
        if (kt != null) {
            val related = try {
                withTimeoutOrNull(6_500) { kt.getRelated(manga) }.orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            if (related.isNotEmpty()) return related
        }
        return emptyList()
    }

    internal suspend fun fallbackRanking(trending: Boolean): List<Manga> =
        kotatsu.sources["remanga"]?.ranking(trending).orEmpty()

    private fun parseAniListMedia(item: JSONObject): Manga {
        val id = item.getInt("id")
        val title = item.getJSONObject("title")
        val names = (listOfNotNull(title.string("english"), title.string("romaji"), title.string("native")) +
            item.optJSONArray("synonyms").strings()).distinct()
        val image = item.getJSONObject("coverImage")
        val status = when (item.string("status")) {
            "RELEASING" -> "Выходит"
            "FINISHED" -> "Завершена"
            "HIATUS" -> "Приостановлена"
            "CANCELLED" -> "Выпуск прекращён"
            "NOT_YET_RELEASED" -> "Анонс"
            else -> ""
        }
        return Manga(
            id.toString(), "anilist", names.first(), aliases = names.drop(1),
            cover = image.string("extraLarge") ?: image.string("large").orEmpty(),
            year = item.optJSONObject("startDate")?.optInt("year")?.takeIf { it > 0 },
            status = status,
            anilistId = id, malId = item.optInt("idMal").takeIf { it > 0 },
            genres = item.optJSONArray("genres").strings(),
            rating = item.optInt("averageScore").takeIf { it > 0 }?.div(10.0),
            url = item.optString("siteUrl"),
            description = Jsoup.parseBodyFragment(item.string("description").orEmpty()).text()
        )
    }

    private suspend fun selection(trending: Boolean): List<Manga> = coroutineScope {
        suspend fun available(fetch: suspend () -> List<Manga>) = try {
            withTimeoutOrNull(6500) { fetch() }.orEmpty()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
        val a = async { available { aniList(trending) } }
        val d = async { available { dex.ranked(if (trending) "rating" else "followedCount") } }
        val primary = a.await()
        val secondary = d.await()
        val combined = buildList {
            for (i in 0 until maxOf(primary.size, secondary.size)) {
                primary.getOrNull(i)?.let(::add)
                secondary.getOrNull(i)?.let(::add)
            }
        }.distinctBy { it.anilistId?.let { id -> "al-$id" } ?: normalized(it.title) }
        combined.ifEmpty {
            // Both remote rankings are unreachable. Keep origin and IDs of the real fallback.
            kotatsu.sources.getValue("remanga").ranking(trending)
        }
    }

    private suspend fun aniList(trending: Boolean): List<Manga> {
        val sort = if (trending) "TRENDING_DESC" else "POPULARITY_DESC"
        val query = """
            query {
              Page(page: 1, perPage: 20) {
                media(type: MANGA, format_in: [MANGA, ONE_SHOT], isAdult: false, sort: [$sort]) {
                  id idMal title { english romaji native } synonyms
                  coverImage { extraLarge large } startDate { year }
                  genres averageScore description(asHtml: false) siteUrl
                }
              }
            }
        """.trimIndent()
        val body = JSONObject().put("query", query).toString().toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://graphql.anilist.co/").post(body).build()
        return client.fetch(request) { response ->
            val json = JSONObject(response.body.string())
            val errors = json.optJSONArray("errors").objects()
            if (errors.isNotEmpty()) throw IOException(errors.first().string("message") ?: "Ошибка AniList")
            json.getJSONObject("data").getJSONObject("Page").getJSONArray("media").objects().map(::parseAniListMedia)
        }
    }

    suspend fun resolve(manga: Manga, priority: List<String>): Manga {
        if (!manga.needsSource) return manga
        var verification: VerificationRequired? = null
        var lastError: Exception? = null
        val queries = (listOf(manga.title) + manga.aliases).distinctBy(::normalized)
        val names = queries.map(::normalized).filter(String::isNotEmpty).toSet()
        for (id in priority.distinct()) {
            val provider = source(id)
            for (query in queries.take(3)) {
                val results = try {
                    provider.search(query)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e is VerificationRequired) verification = e
                    lastError = e
                    break
                }
                val match = matchTitle(manga, names, results) ?: continue
                return match.copy(
                    anilistId = manga.anilistId ?: match.anilistId, malId = manga.malId ?: match.malId,
                    cover = match.cover.ifBlank { manga.cover },
                    year = match.year ?: manga.year, rating = match.rating ?: manga.rating
                )
            }
        }
        throw verification ?: IOException("Не нашли «${manga.title}» в выбранных источниках", lastError)
    }

    suspend fun download(page: Page, destination: File) {
        val url = page.url.toHttpUrl()
        require(url.isHttps) { "Источник вернул небезопасный адрес страницы" }
        val request = Request.Builder().url(url)
        page.headers.forEach { (name, value) -> request.header(name, value) }
        kotatsu.sources[page.sourceId]?.let { request.tag(ParserSource::class.java, it.parser.source) }
        // Keep the permit until the entire response body has finished streaming.
        hosts.computeIfAbsent(url.host) { Semaphore(5) }.withPermit {
            val context = currentCoroutineContext()
            client.fetch(request.build()) { response ->
                if (response.body.contentType()?.subtype == "html") throw VerificationRequired(page.url)
                val input = response.body.byteStream()
                destination.outputStream().buffered().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        context.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                    }
                }
            }
        }
    }
}

internal val Manga.needsSource: Boolean get() = sourceId == "anilist" || sourceId == "shikimori"

private fun normalized(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase().filter(Char::isLetterOrDigit)

internal fun matchTitle(origin: Manga, names: Set<String>, results: List<Manga>): Manga? {
    results.firstOrNull { origin.anilistId != null && origin.anilistId == it.anilistId }?.let { return it }
    results.firstOrNull { origin.malId != null && origin.malId == it.malId }?.let { return it }
    val candidates = results.filter { item ->
        (item.anilistId == null || origin.anilistId == null) &&
            (item.malId == null || origin.malId == null) &&
            (item.year == null || origin.year == null || origin.year == item.year) &&
            (listOf(item.title) + item.aliases).any { normalized(it) in names }
    }
    return candidates.singleOrNull() ?: candidates.singleOrNull { it.year != null && it.year == origin.year }
}

