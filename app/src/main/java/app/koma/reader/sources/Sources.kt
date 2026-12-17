package app.koma.reader.sources

import android.content.Context
import android.util.Log
import app.koma.reader.core.CANONICAL_GENRE_TO_EN
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.MangaRef
import app.koma.reader.core.MangaSource
import app.koma.reader.core.OriginType
import app.koma.reader.core.Page
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.SourceDescriptor
import app.koma.reader.core.bayesianRating
import app.koma.reader.core.canonicalGenreOrNull
import app.koma.reader.core.effectiveLanguages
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
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

class Sources internal constructor(private val client: OkHttpClient) {
    constructor(context: Context, client: OkHttpClient = createHttpClient(context)) : this(client)

    private val dex = MangaDex(client)
    private val kotatsu = Kotatsu(client)
    private val hosts = ConcurrentHashMap<String, Semaphore>()

    private data class AniListMetaHit(
        val anilistId: Int?,
        val malId: Int?,
        val rating: Double?,
        val ratingVotes: Int?,
        val names: List<String>,
        val genres: List<String> = emptyList(),
        val isAdult: Boolean = false
    )

    private data class ShikiMetaHit(
        val russian: String?,
        val name: String?,
        val rating: Double?,
        val genres: List<String> = emptyList(),
        val isAdult: Boolean = false
    )

    private val aniListMetaCache = ConcurrentHashMap<String, AniListMetaHit>()
    private val shikiMetaCache = ConcurrentHashMap<Int, ShikiMetaHit>()
    private val shikiSearchCache = ConcurrentHashMap<String, ShikiMetaHit>()
    private val queryAliasCache = ConcurrentHashMap<String, MultilingualQuery>()

    val descriptors: List<SourceDescriptor> by lazy {
        listOf(dex.descriptor) + kotatsu.sources.values.map { it.descriptor }
    }

    fun languageOf(id: String): String? = when (id) {
        "anilist", "shikimori", "local" -> null
        else -> descriptors.firstOrNull { it.id == id }?.language
            ?.takeIf { it.isNotBlank() && !it.equals("multi", ignoreCase = true) }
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
    internal suspend fun recommendations(id: String, page: Int, preferredGenre: String? = null): List<Manga> {
        return when (id) {
            "shikimori" -> shikimori(page)
            "anilist" -> aniListBrowse(SearchFilter(genres = setOfNotNull(preferredGenre)), page)
            else -> {
                if (!preferredGenre.isNullOrBlank()) {
                    val targeted = runCatching {
                        source(id).browse(SearchFilter(genres = setOf(preferredGenre), sort = CatalogSort.POPULAR), page)
                    }.onFailure { if (it is CancellationException) throw it }.getOrNull().orEmpty()
                    if (targeted.size >= 6) return targeted
                }
                source(id).browse(SearchFilter(), page)
            }
        }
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
            val isText = effective.query.isNotBlank()
            val needsCrossScript = isText && shouldExpandForSingleSource(singleSource, effective.query)
            val mq = if (needsCrossScript) expandMultilingualQuery(effective.query) else null
            val targetFilter = if (mq != null) {
                val q = queryForSource(singleSource, mq)
                if (q != effective.query) effective.copy(query = q) else effective
            } else effective
            var raw = if (singleSource == "anilist") {
                aniListBrowse(targetFilter, page)
            } else {
                source(singleSource).browse(targetFilter, page)
            }
            if (raw.isEmpty() && targetFilter.query != effective.query) {
                raw = if (singleSource == "anilist") {
                    aniListBrowse(effective, page)
                } else {
                    source(singleSource).browse(effective, page)
                }
            }
            val dedup = raw.distinctBy { it.key }
            val ranked = if (isText) {
                rankSearchResults(dedup, mq ?: MultilingualQuery(effective.query))
            } else {
                rankCatalogResults(dedup, effective.sort, false)
            }
            return ranked.also { if (it.isNotEmpty()) onPartial?.invoke(it) }
        }

        val isTextSearch = effective.query.isNotBlank()
        val multiQuery = if (isTextSearch) expandMultilingualQuery(effective.query) else null
        val prioritized = priority.distinct().filter { it.isNotBlank() && it != "local" }
        val primaryTargets = if (isTextSearch) {
            val queryLangs = detectQueryScriptLanguages(effective.query)
            val scriptExtras = if (queryLangs.isEmpty()) emptyList() else {
                descriptors
                    .filter { d ->
                        d.id !in prioritized &&
                            d.id != "local" &&
                            d.language.lowercase(Locale.ROOT) in queryLangs &&
                            prioritized.none { pid -> languageOf(pid) == d.language.lowercase(Locale.ROOT) }
                    }
                    .map { it.id }
                    .take(3)
            }
            (prioritized + scriptExtras)
                .distinct()
                .filter { it.isNotBlank() && it != "local" }
                .ifEmpty { listOf("mangadex", "remanga") }
        } else {
            prioritized.ifEmpty { listOf("mangadex", "remanga") }
        }
        val includeAniList = isTextSearch || effective.hasFilters
        val timeoutMs = if (isTextSearch) 4_500L else 6_500L

        // Launch order puts top user priority + AniList in the very first concurrency wave.
        val aniListRank = minOf(prioritized.size, primaryTargets.size)
        val rankedEntries = buildList<Pair<Int, String>> {
            primaryTargets.forEachIndexed { idx, id ->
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
                val interleaved = buildList {
                    for (i in 0 until maxLen) {
                        for (bucket in buckets) {
                            bucket.getOrNull(i)?.let(::add)
                        }
                    }
                }
                val prepared = if (isTextSearch && multiQuery != null) {
                    attachQueryVariantsToMatches(interleaved, multiQuery)
                } else {
                    interleaved
                }
                val merged = mergeMultilingual(prepared, ::languageOf)
                return if (isTextSearch) {
                    rankSearchResults(merged, multiQuery ?: MultilingualQuery(effective.query))
                } else {
                    rankCatalogResults(merged, effective.sort, false)
                }
            }

            suspend fun runWave(entries: List<Pair<Int, String>>) = coroutineScope {
                val jobs = entries.map { (rank, id) ->
                    async {
                        gate.withPermit {
                            val preferredQuery = multiQuery?.let { queryForSource(id, it) } ?: effective.query
                            val sourceFilter = if (preferredQuery != effective.query) {
                                effective.copy(query = preferredQuery)
                            } else effective
                            val hit = try {
                                withTimeoutOrNull(timeoutMs) {
                                    val firstTry = if (id == "anilist") {
                                        aniListBrowse(sourceFilter, page)
                                    } else {
                                        source(id).browse(sourceFilter, page)
                                    }
                                    if (firstTry.isNotEmpty() || preferredQuery == effective.query || page > 0) {
                                        firstTry
                                    } else {
                                        // Fallback to the raw user query if translated query yielded no hit on this site.
                                        if (id == "anilist") aniListBrowse(effective, page)
                                        else source(id).browse(effective, page)
                                    }
                                } ?: run {
                                    warnSearch("browse($id, q='${sourceFilter.query}') timed out after ${timeoutMs}ms")
                                    emptyList()
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: VerificationRequired) {
                                warnSearch("browse($id, q='${sourceFilter.query}') failed: VerificationRequired: ${e.message}")
                                mergeLock.withLock { if (verification == null) verification = e }
                                emptyList()
                            } catch (e: Exception) {
                                warnSearch("browse($id, q='${sourceFilter.query}') failed: ${e.javaClass.simpleName}: ${e.message}")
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
            }

            runWave(rankedEntries)

            // Only fan out beyond enabled priority sources when primary readable sources yielded no hit
            // (never flood text search with unenabled Chinese/CJK parsers when priority sources succeeded).
            val primaryResult = mergeLock.withLock { mergeCompletedLocked() }
            if (isTextSearch && page == 0 && primaryResult.none { !it.needsSource }) {
                val allowedFallbackLangs = buildSet {
                    add("ru")
                    add("en")
                    add("multi")
                    addAll(detectQueryScriptLanguages(effective.query))
                    prioritized.mapNotNull(::languageOf).forEach { add(it.lowercase(Locale.ROOT)) }
                }
                val alreadyTried = primaryTargets.toSet()
                val fallbackIds = descriptors
                    .filter { d ->
                        d.id !in alreadyTried &&
                            d.id != "local" &&
                            d.language.lowercase(Locale.ROOT) in allowedFallbackLangs
                    }
                    .map { it.id }
                if (fallbackIds.isNotEmpty()) {
                    val baseRank = (rankedEntries.maxOfOrNull { it.first } ?: 0) + 1
                    runWave(fallbackIds.mapIndexed { idx, id -> (baseRank + idx) to id })
                }
            }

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
        if (effectiveSort == CatalogSort.RATING && filter.query.isBlank()) {
            val minPop = if (maxPopularity != null) 800 else 1500
            decls += "\$minPop: Int"
            args += "popularity_greater: \$minPop"
            variables.put("minPop", minPop)
        }

        val query = """
            query(${decls.joinToString(", ")}) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                media(${args.joinToString(", ")}) {
                  id idMal status countryOfOrigin title { english romaji native } synonyms
                  coverImage { extraLarge large } startDate { year }
                  genres averageScore popularity description(asHtml: false) siteUrl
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
                      genres averageScore popularity description(asHtml: false) siteUrl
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
        val originLang = when (item.string("countryOfOrigin")) {
            "JP" -> "ja"
            "KR" -> "ko"
            "CN" -> "zh"
            else -> null
        }
        return Manga(
            id.toString(), "anilist", names.first(), aliases = names.drop(1),
            cover = image.string("extraLarge") ?: image.string("large").orEmpty(),
            year = item.optJSONObject("startDate")?.optInt("year")?.takeIf { it > 0 },
            status = status,
            anilistId = id, malId = item.optInt("idMal").takeIf { it > 0 },
            genres = item.optJSONArray("genres").strings(),
            rating = item.optInt("averageScore").takeIf { it > 0 }?.div(10.0),
            ratingVotes = item.optInt("popularity").takeIf { it > 0 },
            url = item.optString("siteUrl"),
            description = Jsoup.parseBodyFragment(item.string("description").orEmpty()).text(),
            languages = listOfNotNull(originLang)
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
        val combined = mergeMultilingual(
            buildList {
                for (i in 0 until maxOf(primary.size, secondary.size)) {
                    primary.getOrNull(i)?.let(::add)
                    secondary.getOrNull(i)?.let(::add)
                }
            },
            ::languageOf
        )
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
                  id idMal countryOfOrigin title { english romaji native } synonyms
                  coverImage { extraLarge large } startDate { year }
                  genres averageScore popularity description(asHtml: false) siteUrl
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
        val prioritized = priority.distinct().filter { it.isNotBlank() && it != "local" }

        fun enrich(match: Manga): Manga {
            val mergedAliases = (listOf(match.title) + match.aliases + listOf(manga.title) + manga.aliases)
                .map(String::trim)
                .filter(String::isNotEmpty)
                .distinctBy(::normalized)
                .filterNot { normalized(it) == normalized(match.title) }
            val mergedLangs = (match.effectiveLanguages(languageOf(match.sourceId)) +
                manga.effectiveLanguages(languageOf(manga.sourceId))).distinct()
            val mergedAlts = (match.altSources + manga.altSources)
                .filterNot { "${it.sourceId}:${it.id}" == match.key }
                .distinctBy { "${it.sourceId}:${it.id}" }
            return match.copy(
                anilistId = manga.anilistId ?: match.anilistId,
                malId = manga.malId ?: match.malId,
                aliases = mergedAliases,
                cover = match.cover.ifBlank { manga.cover },
                year = match.year ?: manga.year,
                rating = match.rating ?: manga.rating,
                ratingVotes = match.ratingVotes ?: manga.ratingVotes,
                languages = mergedLangs,
                altSources = mergedAlts
            )
        }

        for (id in prioritized) {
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
                return enrich(match)
            }
        }

        // Fall back across remaining catalogues when a Home/tracker card is absent from priority sources.
        val fallbackIds = descriptors.map { it.id }.filter { it !in prioritized && it != "local" }
        val fallbackQueries = queries.take(2)
        if (fallbackIds.isNotEmpty() && fallbackQueries.isNotEmpty()) {
            val found = resolveInFallbackSources(manga, names, fallbackIds, fallbackQueries)
            if (found != null) return enrich(found)
        }

        throw verification ?: IOException("Не нашли «${manga.title}» в доступных источниках", lastError)
    }

    private suspend fun resolveInFallbackSources(
        manga: Manga,
        names: Set<String>,
        ids: List<String>,
        queries: List<String>
    ): Manga? = coroutineScope {
        val gate = Semaphore(6)
        val winner = kotlinx.coroutines.CompletableDeferred<Manga?>()
        val workers = ids.map { id ->
            async {
                gate.withPermit {
                    val provider = source(id)
                    for (query in queries) {
                        if (winner.isCompleted) return@withPermit
                        val results = try {
                            withTimeoutOrNull(4_000L) { provider.search(query) }.orEmpty()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            break
                        }
                        val match = matchTitle(manga, names, results)
                        if (match != null) {
                            winner.complete(match)
                            return@withPermit
                        }
                    }
                }
            }
        }
        val finisher = async {
            for (worker in workers) {
                try {
                    worker.await()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            winner.complete(null)
        }
        val match = winner.await()
        workers.forEach { it.cancel() }
        finisher.cancel()
        match
    }

    /**
     * Best-effort, cached metadata enrichment for catalogue cards:
     * 1. Batch-queries AniList (1 GraphQL POST for up to 10 titles) to fill missing ratings / malId / aliases
     *    for foreign parsers that don't include scores in list responses.
     * 2. When [deviceLang] is Cyrillic (`ru`/`uk`/`be`), batch-queries Shikimori (`GET /api/mangas?ids=...`)
     *    to attach Russian titles (into `aliases` so [Manga.displayTitle] shows Russian) and fallback scores.
     */
    suspend fun enrichMetadata(
        items: List<Manga>,
        deviceLang: String = Locale.getDefault().language
    ): List<Manga> {
        if (items.isEmpty()) return items
        val lang = deviceLang.lowercase(Locale.ROOT).substringBefore('-').substringBefore('_')
        val wantRu = lang in setOf("ru", "uk", "be")
        val wantLatin = lang !in setOf("ru", "uk", "be", "ja", "ko", "zh")
        var working = items

        // Pass 1: AniList batch via Page(perPage: 3) — NEVER returns HTTP 404 on missing titles!
        val alCandidates = working.mapIndexedNotNull { index, m ->
            val needsRating = m.rating == null
            val needsGenres = m.genres.isEmpty()
            val needsRuBridge = wantRu && m.malId == null && !m.hasCyrillicName()
            val needsLatinTitle = wantLatin && !m.hasLatinName()
            if (!needsRating && !needsGenres && !needsRuBridge && !needsLatinTitle) return@mapIndexedNotNull null
            val query = preferredLookupTitle(m)
            // AniList doesn't index Cyrillic-only titles well; handle Cyrillic-only in Pass 3 below.
            if (query.any { it in '\u0400'..'\u04FF' }) return@mapIndexedNotNull null
            val normKey = normalized(cleanTitleForMatch(query))
            if (normKey.length < 2) null else Triple(index, cleanTitleForMatch(query), normKey)
        }
        if (alCandidates.isNotEmpty()) {
            val uncached = alCandidates.filter { !aniListMetaCache.containsKey(it.third) }
                .distinctBy { it.third }
                .take(24)
            if (uncached.isNotEmpty()) {
                runCatching {
                    withTimeoutOrNull(3_500L) {
                        coroutineScope {
                            uncached.chunked(8).map { chunk ->
                                async { fetchAniListMetadataBatch(chunk.map { it.second to it.third }) }
                            }.forEach { it.await() }
                        }
                    }
                }.onFailure { if (it is CancellationException) throw it }
            }
            working = working.map { m ->
                val normKey = normalized(cleanTitleForMatch(preferredLookupTitle(m)))
                val hit = aniListMetaCache[normKey] ?: return@map m
                if (hit.anilistId == null && hit.malId == null && hit.rating == null && hit.names.isEmpty() && hit.genres.isEmpty()) {
                    return@map m
                }
                if (!matchesNames(m, hit.names)) return@map m
                val mergedAliases = mergeAliases(m.title, m.aliases + hit.names)
                val extraGenres = buildList {
                    addAll(hit.genres)
                    if (hit.isAdult) add("Adult")
                }
                val mergedGenres = (m.genres + extraGenres).distinct()
                m.copy(
                    anilistId = m.anilistId ?: hit.anilistId,
                    malId = m.malId ?: hit.malId,
                    rating = m.rating ?: hit.rating,
                    ratingVotes = m.ratingVotes ?: hit.ratingVotes,
                    aliases = mergedAliases,
                    genres = mergedGenres
                )
            }
        }

        // Pass 2: Shikimori batch by malId for Russian/Latin titles and fallback scores.
        if (wantRu || wantLatin) {
            val shikiIds = working.mapNotNull { m ->
                val malId = m.malId ?: return@mapNotNull null
                val needsName = (wantRu && !m.hasCyrillicName()) || (wantLatin && !m.hasLatinName())
                if (needsName || m.rating == null) malId else null
            }.distinct()
            val missingIds = shikiIds.filter { !shikiMetaCache.containsKey(it) }.take(40)
            if (missingIds.isNotEmpty()) {
                runCatching {
                    withTimeoutOrNull(2_500L) { fetchShikimoriMetadataBatch(missingIds) }
                }.onFailure { if (it is CancellationException) throw it }
            }
            working = working.map { m ->
                val malId = m.malId ?: return@map m
                val hit = shikiMetaCache[malId] ?: return@map m
                val extraNames = listOfNotNull(hit.russian, hit.name).filter(String::isNotBlank)
                val mergedAliases = if (extraNames.isEmpty()) m.aliases else mergeAliases(m.title, m.aliases + extraNames)
                m.copy(
                    aliases = mergedAliases,
                    rating = m.rating ?: hit.rating
                )
            }
        }

        // Pass 3: For Cyrillic-only Russian-source cards (missing Latin title or missing rating),
        // query Shikimori search and fall back to ReManga public search (fast, covers KR manhwa).
        val cyrillicNeed = working.mapNotNull { m ->
            val needsLatin = wantLatin && !m.hasLatinName()
            val needsScore = m.rating == null
            if ((!needsLatin && !needsScore) || !m.hasCyrillicName()) return@mapNotNull null
            val key = normalized(cleanTitleForMatch(m.title))
            if (key.length < 2) null else m.title to key
        }.distinctBy { it.second }
        val uncachedSearch = cyrillicNeed.filter { !shikiSearchCache.containsKey(it.second) }.take(12)
        if (uncachedSearch.isNotEmpty()) {
            runCatching {
                withTimeoutOrNull(3_200L) { fetchCyrillicMetadataBatch(uncachedSearch) }
            }.onFailure { if (it is CancellationException) throw it }
        }
        working = working.map { m ->
            if (!m.hasCyrillicName()) return@map m
            val hit = shikiSearchCache[normalized(cleanTitleForMatch(m.title))] ?: return@map m
            val extraNames = listOfNotNull(hit.name, hit.russian).filter(String::isNotBlank)
            val extraGenres = buildList {
                addAll(hit.genres)
                if (hit.isAdult) add("Adult")
            }
            if (extraNames.isEmpty() && hit.rating == null && extraGenres.isEmpty()) return@map m
            m.copy(
                aliases = if (extraNames.isEmpty()) m.aliases else mergeAliases(m.title, m.aliases + extraNames),
                rating = m.rating ?: hit.rating,
                genres = (m.genres + extraGenres).distinct()
            )
        }
        return working
    }

    private suspend fun fetchAniListMetadataBatch(queries: List<Pair<String, String>>) {
        if (queries.isEmpty()) return
        val decls = queries.indices.joinToString(", ") { "\$q$it: String" }
        val fields = queries.indices.joinToString("\n") { i ->
            """p$i: Page(page: 1, perPage: 3) {
                media(type: MANGA, search: ${'$'}q$i, sort: SEARCH_MATCH) {
                    id idMal averageScore meanScore popularity genres isAdult
                    title { english romaji native } synonyms
                }
            }"""
        }
        val variables = JSONObject()
        queries.forEachIndexed { i, (q, _) -> variables.put("q$i", q) }
        val payload = JSONObject()
            .put("query", "query($decls) {\n$fields\n}")
            .put("variables", variables)
            .toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://graphql.anilist.co/").post(payload).build()
        client.fetch(request) { response ->
            val data = JSONObject(response.body.string()).optJSONObject("data") ?: return@fetch
            if (aniListMetaCache.size > 1500) aniListMetaCache.clear()
            queries.forEachIndexed { i, (_, normKey) ->
                val list = data.optJSONObject("p$i")?.optJSONArray("media").objects()
                val candidates = list.map { item ->
                    val t = item.optJSONObject("title")
                    val names = (listOfNotNull(
                        t?.string("english"),
                        t?.string("romaji"),
                        t?.string("native")
                    ) + item.optJSONArray("synonyms").strings()).distinct()
                    val scoreInt = item.optInt("averageScore").takeIf { it > 0 }
                        ?: item.optInt("meanScore").takeIf { it > 0 }
                    AniListMetaHit(
                        anilistId = item.optInt("id").takeIf { it > 0 },
                        malId = item.optInt("idMal").takeIf { it > 0 },
                        rating = scoreInt?.div(10.0),
                        ratingVotes = item.optInt("popularity").takeIf { it > 0 },
                        names = names,
                        genres = item.optJSONArray("genres").strings(),
                        isAdult = item.optBoolean("isAdult", false)
                    )
                }
                val best = candidates.firstOrNull { hit ->
                    hit.names.any { normalized(cleanTitleForMatch(it)) == normKey }
                } ?: candidates.firstOrNull { hit ->
                    normKey.length >= 6 && hit.names.any { n ->
                        val cn = normalized(cleanTitleForMatch(n))
                        cn.length >= 6 && (cn.startsWith(normKey) || normKey.startsWith(cn))
                    }
                }
                aniListMetaCache[normKey] = best ?: EMPTY_AL_META
            }
        }
    }

    private suspend fun fetchShikimoriMetadataBatch(malIds: List<Int>) {
        if (malIds.isEmpty()) return
        val url = "https://shikimori.io/api/mangas".toHttpUrl().newBuilder()
            .addQueryParameter("ids", malIds.joinToString(","))
            .addQueryParameter("limit", maxOf(malIds.size, 50).toString())
            .build()
        client.fetch(Request.Builder().url(url).header("Accept", "application/json").build()) { response ->
            val rows = JSONArray(response.body.string()).objects()
            if (shikiMetaCache.size > 1500) shikiMetaCache.clear()
            val foundIds = hashSetOf<Int>()
            for (row in rows) {
                val id = row.optInt("id").takeIf { it > 0 } ?: continue
                foundIds += id
                shikiMetaCache[id] = ShikiMetaHit(
                    russian = row.string("russian"),
                    name = row.string("name"),
                    rating = row.optDouble("score").takeIf { it in 0.01..10.0 }
                )
            }
            malIds.filter { it !in foundIds }.forEach { shikiMetaCache[it] = EMPTY_SHIKI_META }
        }
    }

    private suspend fun fetchCyrillicMetadataBatch(queries: List<Pair<String, String>>) = coroutineScope {
        val gate = Semaphore(4)
        queries.map { (title, normKey) ->
            async {
                gate.withPermit {
                    var hit = lookupShikimoriByTitle(title, normKey)
                    if (hit == null) {
                        hit = lookupReMangaByTitle(title, normKey)
                    }
                    if (shikiSearchCache.size > 1500) shikiSearchCache.clear()
                    shikiSearchCache[normKey] = hit ?: EMPTY_SHIKI_META
                }
            }
        }.forEach { it.await() }
    }

    private suspend fun lookupShikimoriByTitle(title: String, normKey: String): ShikiMetaHit? {
        val url = "https://shikimori.io/api/mangas".toHttpUrl().newBuilder()
            .addQueryParameter("search", title)
            .addQueryParameter("limit", "3")
            .build()
        return runCatching {
            withTimeoutOrNull(1_600L) {
                client.fetch(Request.Builder().url(url).header("Accept", "application/json").build()) { response ->
                    val rows = JSONArray(response.body.string()).objects()
                    val matched = rows.firstOrNull { row ->
                        listOfNotNull(row.string("russian"), row.string("name"))
                            .any { isCyrillicTitleMatch(title, normKey, it) }
                    } ?: return@fetch null
                    ShikiMetaHit(
                        russian = matched.string("russian"),
                        name = matched.string("name"),
                        rating = matched.optDouble("score").takeIf { it in 0.01..10.0 }
                    )
                }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    private suspend fun lookupReMangaByTitle(title: String, normKey: String): ShikiMetaHit? {
        val url = "https://api.remanga.org/api/v2/search/".toHttpUrl().newBuilder()
            .addQueryParameter("query", title)
            .addQueryParameter("count", "3")
            .build()
        return runCatching {
            withTimeoutOrNull(1_600L) {
                client.fetch(Request.Builder().url(url).header("Accept", "application/json").build()) { response ->
                    val rows = JSONObject(response.body.string()).optJSONArray("results").objects()
                    val matched = rows.firstOrNull { row ->
                        listOfNotNull(row.string("main_name"), row.string("secondary_name"))
                            .any { isCyrillicTitleMatch(title, normKey, it) }
                    } ?: return@fetch null
                    val score = matched.string("avg_rating")?.replace(',', '.')?.toDoubleOrNull()
                        ?: matched.optDouble("avg_rating").takeIf { it.isFinite() }
                    val votes = matched.optInt("total_votes", -1)
                    val safeScore = score?.takeIf { it in 0.01..10.0 && (votes < 0 || votes >= 15 || it < 9.5) }
                    val genres = matched.optJSONArray("genres").objects().mapNotNull { it.string("name") }
                    val isAdult = matched.optBoolean("is_erotic", false) || matched.optBoolean("is_yaoi", false)
                    ShikiMetaHit(
                        russian = matched.string("main_name"),
                        name = matched.string("secondary_name"),
                        rating = safeScore,
                        genres = genres,
                        isAdult = isAdult
                    )
                }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    /**
     * Discover the same manga on other enabled sources whose language isn't covered yet,
     * so Details can offer a unified language switcher across sources.
     */
    internal suspend fun discoverAlternateSources(
        manga: Manga,
        priority: List<String>,
        existingSourceIds: Set<String>,
        coveredLanguages: Set<String> = emptySet()
    ): List<Manga> = coroutineScope {
        val available = descriptors.associateBy { it.id }
        val excluded = existingSourceIds + manga.sourceId + "local"
        val enabledCandidates = priority.distinct()
            .filter { id -> id.isNotBlank() && id !in excluded && id in available }
            .sortedBy { id ->
                val lang = available[id]?.language?.lowercase(Locale.ROOT)
                when {
                    lang == "ru" && "ru" !in coveredLanguages -> 0
                    lang != null && lang != "multi" && lang !in coveredLanguages -> 1
                    else -> 2
                }
            }
            .take(6)

        // If Russian or English chapters aren't present yet (e.g. ReManga DMCA or MangaDex MangaPlus
        // external-only English chapters), fall back to built-in RU/EN catalogues automatically.
        val fallbackRuCandidates = if ("ru" !in coveredLanguages) {
            descriptors
                .filter { d ->
                    d.language.equals("ru", ignoreCase = true) &&
                        d.id !in excluded &&
                        d.id !in enabledCandidates
                }
                .map { it.id }
                .take(4)
        } else {
            emptyList()
        }
        val fallbackEnCandidates = if ("en" !in coveredLanguages) {
            descriptors
                .filter { d ->
                    d.language.equals("en", ignoreCase = true) &&
                        d.id !in excluded &&
                        d.id !in enabledCandidates
                }
                .map { it.id }
                .take(3)
        } else {
            emptyList()
        }

        if (enabledCandidates.isEmpty() && fallbackRuCandidates.isEmpty() && fallbackEnCandidates.isEmpty()) {
            return@coroutineScope emptyList()
        }

        // Ensure cross-script aliases exist before searching (both RU title on EN cards AND EN/Latin title on RU cards!).
        val needsRuAlias = (enabledCandidates + fallbackRuCandidates).any {
            available[it]?.language.equals("ru", ignoreCase = true)
        } && !manga.hasCyrillicName()
        val needsLatinAlias = (enabledCandidates + fallbackEnCandidates).any {
            available[it]?.language.equals("en", ignoreCase = true)
        } && !manga.hasLatinName()
        val extraAliases = if (needsRuAlias || needsLatinAlias) {
            val lookup = cleanTitleForMatch(preferredLookupTitle(manga))
            if (lookup.length >= 2) expandMultilingualQuery(lookup).allVariants else emptyList()
        } else {
            emptyList()
        }

        val allNames = (listOf(manga.title) + manga.aliases + extraAliases)
            .flatMap(::titleVariants)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinctBy { normalized(cleanTitleForMatch(it)) }
        val cleanQueries = allNames
            .map(::cleanTitleForMatch)
            .filter { it.length >= 2 }
            .distinctBy(::normalized)
        val normNames = allNames
            .map { normalized(cleanTitleForMatch(it)) }
            .filter { it.length >= 2 }
            .toSet()
        if (normNames.isEmpty()) return@coroutineScope emptyList()

        suspend fun searchBatch(ids: List<String>): List<Manga> = coroutineScope {
            val gate = Semaphore(4)
            ids.map { id ->
                async {
                    gate.withPermit {
                        val srcLang = available[id]?.language?.lowercase(Locale.ROOT)
                        val orderedQueries = when (srcLang) {
                            "ru" -> cleanQueries.sortedBy { q ->
                                when {
                                    q.any { c -> c in '\u0400'..'\u04FF' } -> 0
                                    q.all { c -> c.code < 128 } && q.any { c -> c in 'A'..'Z' || c in 'a'..'z' } -> 1
                                    else -> 2
                                }
                            }
                            "en" -> cleanQueries.sortedBy { q ->
                                when {
                                    q.all { c -> c.code < 128 } && q.any { c -> c in 'A'..'Z' || c in 'a'..'z' } -> 0
                                    q.any { c -> c in 'A'..'Z' || c in 'a'..'z' } && q.none { c -> c in '\u0400'..'\u04FF' } -> 1
                                    else -> 2
                                }
                            }
                            else -> cleanQueries.sortedBy { it.any { c -> c in '\u0400'..'\u04FF' } }
                        }.take(3)
                        val provider = source(id)
                        for (q in orderedQueries) {
                            val results = try {
                                withTimeoutOrNull(4_500L) { provider.search(q) }.orEmpty()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                break
                            }
                            val hit = matchTitle(manga, normNames, results)
                            if (hit != null) return@withPermit hit
                        }
                        null
                    }
                }
            }.mapNotNull { job ->
                try {
                    job.await()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }

        val primaryHits = if (enabledCandidates.isNotEmpty()) searchBatch(enabledCandidates) else emptyList()
        val hasRuHit = "ru" in coveredLanguages || primaryHits.any {
            available[it.sourceId]?.language.equals("ru", ignoreCase = true)
        }
        val hasEnHit = "en" in coveredLanguages || primaryHits.any {
            available[it.sourceId]?.language.equals("en", ignoreCase = true)
        }
        val extraFallbackIds = buildList {
            if (!hasRuHit) addAll(fallbackRuCandidates)
            if (!hasEnHit) addAll(fallbackEnCandidates)
        }
        val fallbackHits = if (extraFallbackIds.isNotEmpty()) searchBatch(extraFallbackIds) else emptyList()
        (primaryHits + fallbackHits).distinctBy { it.key }
    }

    private fun shouldExpandForSingleSource(sourceId: String, query: String): Boolean {
        val srcLang = languageOf(sourceId)
        val hasCyr = query.any { it in '\u0400'..'\u04FF' }
        val hasCjk = query.any { it in '\u3040'..'\u30FF' || it in '\uAC00'..'\uD7AF' || it in '\u4E00'..'\u9FFF' }
        return when {
            sourceId == "anilist" || sourceId == "mangadex" -> hasCyr
            srcLang == "ru" -> hasCjk
            srcLang == "en" -> hasCyr || hasCjk
            srcLang in setOf("ja", "ko", "zh") -> hasCyr || !hasCjk
            else -> false
        }
    }

    private fun queryForSource(sourceId: String, mq: MultilingualQuery): String {
        val lang = languageOf(sourceId)
        return when (lang) {
            "ru" -> mq.russian?.takeIf(String::isNotBlank) ?: mq.raw
            "ja" -> mq.japanese?.takeIf(String::isNotBlank) ?: mq.latin ?: mq.raw
            "ko" -> mq.korean?.takeIf(String::isNotBlank) ?: mq.latin ?: mq.raw
            "zh" -> mq.chinese?.takeIf(String::isNotBlank) ?: mq.latin ?: mq.raw
            "en" -> mq.latin?.takeIf(String::isNotBlank) ?: mq.raw
            else -> {
                val rawHasCyr = mq.raw.any { it in '\u0400'..'\u04FF' }
                if (rawHasCyr && !mq.latin.isNullOrBlank()) mq.latin else mq.raw
            }
        }
    }

    /**
     * Resolve cross-language aliases for a user search query (RU / EN / JA / KO / ZH) so searching
     * in any language finds the exact manga across all enabled sources and merges them into one card.
     */
    internal suspend fun expandMultilingualQuery(rawQuery: String): MultilingualQuery {
        val raw = rawQuery.trim()
        val normKey = normalized(cleanTitleForMatch(raw))
        if (normKey.length < 2) return MultilingualQuery(raw)
        queryAliasCache[normKey]?.let { return it }

        val hasCyr = raw.any { it in '\u0400'..'\u04FF' }
        val hasKana = raw.any { it in '\u3040'..'\u30FF' }
        val hasHangul = raw.any { it in '\uAC00'..'\uD7AF' }
        val hasCjk = raw.any { it in '\u4E00'..'\u9FFF' }

        var latin: String? = if (!hasCyr && !hasKana && !hasHangul && !hasCjk && raw.any { it in 'A'..'Z' || it in 'a'..'z' }) raw else null
        var russian: String? = if (hasCyr) raw else null
        var japanese: String? = if (hasKana) raw else null
        var korean: String? = if (hasHangul) raw else null
        var chinese: String? = if (hasCjk && !hasKana && !hasHangul) raw else null

        fun absorbNames(names: List<String>, originCountry: String? = null, allowChineseFromCjk: Boolean = false) {
            for (n in names.map(String::trim).filter(String::isNotEmpty)) {
                val nCyr = n.any { it in '\u0400'..'\u04FF' }
                val nKana = n.any { it in '\u3040'..'\u30FF' }
                val nHangul = n.any { it in '\uAC00'..'\uD7AF' }
                val nCjk = n.any { it in '\u4E00'..'\u9FFF' }
                val nLat = n.any { it in 'A'..'Z' || it in 'a'..'z' }
                if (russian == null && nCyr) russian = n
                if (latin == null && nLat && !nCyr && !nKana && !nHangul && !nCjk) latin = n
                if (japanese == null && (nKana || (originCountry == "JP" && nCjk && !nHangul))) japanese = n
                if (korean == null && nHangul) korean = n
                if (chinese == null && nCjk && !nKana && !nHangul && (originCountry == "CN" || allowChineseFromCjk)) {
                    chinese = n
                }
            }
        }

        runCatching {
            withTimeoutOrNull(2_200L) {
                coroutineScope {
                    if (hasCyr) {
                        // Prefer authoritative encyclopedias (Shikimori) before scanlation sites (ReManga,
                        // which may DMCA-remove mainstream titles and return only fan doujinshi).
                        val shikiJob = async { lookupShikimoriByTitle(raw, normKey) }
                        val rmJob = async { lookupReMangaNames(raw, normKey) }
                        val shikiHit = shikiJob.await()
                        val rmNames = rmJob.await()
                        if (shikiHit != null) {
                            absorbNames(listOfNotNull(shikiHit.name, shikiHit.russian))
                        }
                        if (rmNames.isNotEmpty()) {
                            absorbNames(rmNames)
                        }
                        // Fallback to MangaDex altTitles & Wikipedia cross-language links when Shikimori & ReManga
                        // didn't resolve Latin (e.g. Shikimori unreachable + ReManga DMCA-removed Chainsaw Man).
                        if (latin == null) {
                            val dexJob = async { lookupMangaDexQueryAliases(raw, normKey) }
                            val wikiJob = async { lookupWikipediaCrossTitle(raw, normKey, fromLang = "ru", toLang = "en") }
                            dexJob.await()?.let { (names, country) -> absorbNames(names, country) }
                            wikiJob.await()?.let { (localTitle, foreignTitle) ->
                                // Prefer Wikipedia's canonical hyphenated Russian title (e.g. "Человек-бензопила")
                                if (localTitle.any { it in '\u0400'..'\u04FF' }) russian = localTitle
                                absorbNames(listOf(foreignTitle, localTitle))
                            }
                        }
                        val lat = latin
                        if (lat != null && (japanese == null && korean == null && chinese == null)) {
                            lookupAniListQueryAliases(lat, normalized(cleanTitleForMatch(lat)))?.let { (names, country, _) ->
                                absorbNames(names, country)
                            }
                        }
                    } else {
                        val alHit = lookupAniListQueryAliases(raw, normKey)
                        if (alHit != null) {
                            val (names, country, malId) = alHit
                            absorbNames(names, country)
                            if (russian == null && malId != null) {
                                val cached = shikiMetaCache[malId]
                                if (cached != null) {
                                    absorbNames(listOfNotNull(cached.russian, cached.name))
                                } else {
                                    runCatching {
                                        withTimeoutOrNull(850L) { fetchShikimoriMetadataBatch(listOf(malId)) }
                                    }.onFailure { if (it is CancellationException) throw it }
                                    shikiMetaCache[malId]?.let { absorbNames(listOfNotNull(it.russian, it.name)) }
                                }
                            }
                        }
                        if (russian == null) {
                            val lat = latin ?: raw
                            if (lat.any { it in 'A'..'Z' || it in 'a'..'z' }) {
                                val rmNames = lookupReMangaNames(lat, normalized(cleanTitleForMatch(lat)))
                                absorbNames(rmNames)
                            }
                        }
                        if (russian == null) {
                            val lat = latin ?: raw
                            val latNorm = normalized(cleanTitleForMatch(lat))
                            val dexJob = async { lookupMangaDexQueryAliases(lat, latNorm) }
                            val wikiJob = async { lookupWikipediaCrossTitle(lat, latNorm, fromLang = "en", toLang = "ru") }
                            dexJob.await()?.let { (names, country) -> absorbNames(names, country) }
                            wikiJob.await()?.let { (_, ruTitle) -> absorbNames(listOf(ruTitle)) }
                        }
                    }
                }
            }
        }.onFailure { if (it is CancellationException) throw it }

        val resolved = MultilingualQuery(
            raw = raw,
            latin = latin,
            russian = russian,
            japanese = japanese,
            korean = korean,
            chinese = chinese
        )
        if (queryAliasCache.size > 500) queryAliasCache.clear()
        queryAliasCache[normKey] = resolved
        return resolved
    }

    private suspend fun lookupReMangaNames(query: String, normKey: String): List<String> {
        val url = "https://api.remanga.org/api/v2/search/".toHttpUrl().newBuilder()
            .addQueryParameter("query", query)
            .addQueryParameter("count", "5")
            .build()
        return runCatching {
            withTimeoutOrNull(1_200L) {
                client.fetch(Request.Builder().url(url).header("Accept", "application/json").build()) { response ->
                    val rows = JSONObject(response.body.string()).optJSONArray("results").objects()
                    // Match strictly on primary titles (main_name / secondary_name) so a spin-off or doujinshi
                    // that merely lists the parent franchise in another_name cannot hijack the canonical Latin title.
                    val matched = rows.firstOrNull { row ->
                        listOfNotNull(row.string("main_name"), row.string("secondary_name"))
                            .any { isCyrillicTitleMatch(query, normKey, it) }
                    } ?: return@fetch emptyList()
                    (listOfNotNull(matched.string("secondary_name"), matched.string("main_name")) +
                        matched.string("another_name")?.split(" / ").orEmpty())
                        .map(String::trim)
                        .filter(String::isNotEmpty)
                        .distinct()
                }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull().orEmpty()
    }

    private suspend fun lookupMangaDexQueryAliases(query: String, normKey: String): Pair<List<String>, String?>? {
        val url = "https://api.${dex.domain}/manga".toHttpUrl().newBuilder()
            .addQueryParameter("limit", "5")
            .addQueryParameter("title", query)
            .addQueryParameter("order[relevance]", "desc")
            .addQueryParameter("contentRating[]", "safe")
            .addQueryParameter("contentRating[]", "suggestive")
            .addQueryParameter("contentRating[]", "erotica")
            .build()
        return runCatching {
            withTimeoutOrNull(1_300L) {
                client.fetch(
                    Request.Builder().url(url)
                        .header("User-Agent", KOMA_AGENT)
                        .header("Accept", "application/json")
                        .build()
                ) { response ->
                    val rows = JSONObject(response.body.string()).optJSONArray("data").objects()
                    val parsed = rows.mapNotNull { entry ->
                        val attrs = entry.optJSONObject("attributes") ?: return@mapNotNull null
                        val main = attrs.optJSONObject("title")
                        val alts = attrs.optJSONArray("altTitles").objects()
                        val mainEn = main?.string("en") ?: main?.string("ja-ro")
                        val altEn = alts.firstNotNullOfOrNull { it.string("en") ?: it.string("ja-ro") }
                        val altRu = main?.string("ru") ?: alts.firstNotNullOfOrNull { it.string("ru") }
                        val altJa = main?.string("ja") ?: alts.firstNotNullOfOrNull { it.string("ja") }
                        val altKo = main?.string("ko") ?: alts.firstNotNullOfOrNull { it.string("ko") }
                        val all = (listOfNotNull(mainEn, altEn, altRu, altJa, altKo) +
                            alts.flatMap { obj -> obj.keys().asSequence().mapNotNull { k -> obj.string(k) }.toList() })
                            .map(String::trim)
                            .filter(String::isNotEmpty)
                            .distinct()
                        val origin = when (attrs.string("originalLanguage")?.lowercase(Locale.ROOT)) {
                            "ja" -> "JP"
                            "ko" -> "KR"
                            "zh", "zh-hk" -> "CN"
                            else -> null
                        }
                        Triple(all, origin, mainEn ?: altEn ?: "")
                    }
                    val exact = parsed.firstOrNull { (names, _, mainTitle) ->
                        !EDITION_SUFFIX_RE.containsMatchIn(mainTitle) &&
                            names.any { normalized(cleanTitleForMatch(it)) == normKey }
                    }
                    val match = exact ?: parsed.firstOrNull { (names, _, _) ->
                        names.any { isCyrillicTitleMatch(query, normKey, it) }
                    } ?: return@fetch null
                    match.first to match.second
                }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    private suspend fun lookupWikipediaCrossTitle(
        query: String,
        normKey: String,
        fromLang: String,
        toLang: String
    ): Pair<String, String>? {
        val url = "https://$fromLang.wikipedia.org/w/api.php".toHttpUrl().newBuilder()
            .addQueryParameter("action", "query")
            .addQueryParameter("generator", "search")
            .addQueryParameter("gsrsearch", query)
            .addQueryParameter("gsrlimit", "3")
            .addQueryParameter("prop", "langlinks")
            .addQueryParameter("lllang", toLang)
            .addQueryParameter("format", "json")
            .build()
        return runCatching {
            withTimeoutOrNull(1_300L) {
                client.fetch(
                    Request.Builder().url(url)
                        .header("User-Agent", KOMA_AGENT)
                        .header("Accept", "application/json")
                        .build()
                ) { response ->
                    val pages = JSONObject(response.body.string())
                        .optJSONObject("query")
                        ?.optJSONObject("pages") ?: return@fetch null
                    val candidates = mutableListOf<Triple<Int, String, String>>()
                    val keys = pages.keys()
                    while (keys.hasNext()) {
                        val page = pages.optJSONObject(keys.next()) ?: continue
                        val localTitle = page.string("title")?.let(::cleanTitleForMatch) ?: continue
                        val foreignTitle = page.optJSONArray("langlinks")?.objects()
                            ?.firstOrNull()?.string("*")?.let(::cleanTitleForMatch) ?: continue
                        val idx = page.optInt("index", 99)
                        candidates += Triple(idx, localTitle, foreignTitle)
                    }
                    candidates.sortBy { it.first }
                    val hit = candidates.firstOrNull { (_, localTitle, foreignTitle) ->
                        isCyrillicTitleMatch(query, normKey, localTitle) ||
                            isCyrillicTitleMatch(query, normKey, foreignTitle)
                    } ?: return@fetch null
                    hit.second to hit.third
                }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }

    private suspend fun lookupAniListQueryAliases(
        query: String,
        normKey: String
    ): Triple<List<String>, String?, Int?>? {
        val gql = """
            query(${'$'}q: String) {
              Page(page: 1, perPage: 3) {
                media(type: MANGA, search: ${'$'}q, sort: SEARCH_MATCH) {
                  id idMal countryOfOrigin
                  title { english romaji native } synonyms
                }
              }
            }
        """.trimIndent()
        val payload = JSONObject()
            .put("query", gql)
            .put("variables", JSONObject().put("q", query))
            .toString()
            .toRequestBody("application/json".toMediaType())
        val request = Request.Builder().url("https://graphql.anilist.co/").post(payload).build()
        return runCatching {
            withTimeoutOrNull(1_300L) {
                client.fetch(request) { response ->
                    val rows = JSONObject(response.body.string())
                        .optJSONObject("data")
                        ?.optJSONObject("Page")
                        ?.optJSONArray("media")
                        .objects()
                    val parsed = rows.map { item ->
                        val t = item.optJSONObject("title")
                        val names = (listOfNotNull(
                            t?.string("english"),
                            t?.string("romaji"),
                            t?.string("native")
                        ) + item.optJSONArray("synonyms").strings()).distinct()
                        Triple(names, item.string("countryOfOrigin"), item.optInt("idMal").takeIf { it > 0 })
                    }
                    parsed.firstOrNull { (names, _, _) ->
                        names.any { isCyrillicTitleMatch(query, normKey, it) }
                    } ?: parsed.firstOrNull()
                }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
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
    companion object {
        private val EMPTY_AL_META = AniListMetaHit(null, null, null, null, emptyList())
        private val EMPTY_SHIKI_META = ShikiMetaHit(null, null, null)
    }
}

internal val Manga.needsSource: Boolean get() = sourceId == "anilist" || sourceId == "shikimori"

private fun normalized(text: String): String =
    Normalizer.normalize(text, Normalizer.Form.NFKC)
        .replace('\u00D7', 'x')
        .lowercase()
        .filter(Char::isLetterOrDigit)

private fun Manga.hasCyrillicName(): Boolean =
    (listOf(title) + aliases).any { name -> name.any { it in '\u0400'..'\u04FF' } }

private fun Manga.hasLatinName(): Boolean =
    (listOf(title) + aliases).any { name ->
        name.any { it in 'A'..'Z' || it in 'a'..'z' } &&
            name.none { it in '\u0400'..'\u04FF' || it in '\u3040'..'\u30FF' || it in '\uAC00'..'\uD7AF' || it in '\u4E00'..'\u9FFF' }
    }

private fun preferredLookupTitle(manga: Manga): String {
    val all = (listOf(manga.title) + manga.aliases).map(String::trim).filter(String::isNotEmpty)
    return all.firstOrNull { name -> name.any { it in 'A'..'Z' || it in 'a'..'z' } && name.none { it in '\u0400'..'\u04FF' } }
        ?: all.firstOrNull { name -> name.none { it in '\u0400'..'\u04FF' } }
        ?: manga.title
}

private val BRACKET_SUFFIX_RE = Regex("""\s*[\(\[【][^)\]】]*[\)\]】]\s*""")
private val EDITION_SUFFIX_RE = Regex(
    """(?i)\s*(?:[-–—:]\s*)?(?:digital\s+colored(?:\s+comics)?|official\s+colored|full\s+colou?r(?:ed)?|colou?r(?:ed)?\s+(?:edition|version|comics?)|цветн(?:ая|ое)\s*(?:версия|издание)?)\s*$"""
)
private val WORD_SPLIT_RE = Regex("""[^\p{L}\p{N}]+""")

private fun detectQueryScriptLanguages(query: String): Set<String> = buildSet {
    if (query.any { it in '\u0400'..'\u04FF' }) add("ru")
    if (query.any { it in '\u3040'..'\u30FF' }) add("ja")
    if (query.any { it in '\uAC00'..'\uD7AF' }) add("ko")
    if (query.any { it in '\u4E00'..'\u9FFF' } && none { it == "ja" || it == "ko" }) add("zh")
}

private fun titleVariants(text: String): List<String> {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return emptyList()
    if (" / " !in trimmed) return listOf(trimmed)
    return (listOf(trimmed) + trimmed.split(" / ").map(String::trim).filter(String::isNotEmpty)).distinct()
}

private val MULTIPLY_SIGN_RE = Regex("""\s*\u00D7\s*""")

private fun cleanTitleForMatch(text: String): String {
    val withAsciiX = MULTIPLY_SIGN_RE.replace(text, " x ")
    val noBrackets = BRACKET_SUFFIX_RE.replace(withAsciiX, " ").trim()
    val noEdition = EDITION_SUFFIX_RE.replace(noBrackets, "").trim()
    return noEdition.ifBlank { noBrackets.ifBlank { text.trim() } }
}

private fun significantStems(text: String): List<String> =
    WORD_SPLIT_RE.split(cleanTitleForMatch(text).lowercase(Locale.ROOT))
        .filter { it.length >= 3 }
        .map { if (it.length >= 5) it.substring(0, 4) else it }
        .distinct()

private fun isCyrillicTitleMatch(query: String, normKey: String, candidate: String): Boolean {
    val candNorm = normalized(cleanTitleForMatch(candidate))
    if (candNorm.length < 2) return false
    if (candNorm == normKey) return true
    val minLen = minOf(normKey.length, candNorm.length)
    val maxLen = maxOf(normKey.length, candNorm.length)
    if (minLen >= 6 && minLen * 4 >= maxLen * 3 && (candNorm.startsWith(normKey) || normKey.startsWith(candNorm))) {
        return true
    }
    val qStems = significantStems(query)
    val cStems = significantStems(candidate)
    if (qStems.isEmpty() || cStems.isEmpty()) return false
    val overlap = qStems.count { it in cStems }
    val denom = maxOf(qStems.size, cStems.size)
    return if (denom == 1) overlap == 1 else overlap >= 2 && overlap * 4 >= denom * 3
}

private fun matchesNames(manga: Manga, candidateNames: List<String>): Boolean {
    if (candidateNames.isEmpty()) return false
    val mine = (listOf(manga.title) + manga.aliases)
        .map { normalized(cleanTitleForMatch(it)) }
        .filter { it.length >= 2 }
        .toSet()
    val theirs = candidateNames.map { normalized(cleanTitleForMatch(it)) }.filter { it.length >= 2 }
    if (theirs.any { it in mine }) return true
    return theirs.any { cn ->
        cn.length >= 6 && mine.any { mn -> mn.length >= 6 && (cn.startsWith(mn) || mn.startsWith(cn)) }
    }
}

private fun mergeAliases(primaryTitle: String, extras: List<String>): List<String> {
    val primaryNorm = normalized(primaryTitle)
    return extras.asSequence()
        .map(String::trim)
        .filter { it.isNotEmpty() && normalized(it) != primaryNorm }
        .distinctBy(::normalized)
        .toList()
}

internal fun mergeMangaPair(primary: Manga, secondary: Manga, sourceLanguage: (String) -> String?): Manga {
    // Prefer a real readable source over virtual AniList/Shikimori cards when merging.
    val (base, other) = if (primary.needsSource && !secondary.needsSource) {
        secondary to primary
    } else {
        primary to secondary
    }
    val aliases = mergeAliases(
        base.title,
        base.aliases + listOf(other.title) + other.aliases
    )
    val combinedLangs = (base.effectiveLanguages(sourceLanguage(base.sourceId)) +
        other.effectiveLanguages(sourceLanguage(other.sourceId))).distinct()
    val langs = base.copy(languages = combinedLangs).effectiveLanguages(null)
    val altList = buildList {
        addAll(base.altSources)
        addAll(other.altSources)
        if (!other.needsSource && other.key != base.key) {
            val otherLang = other.effectiveLanguages(sourceLanguage(other.sourceId)).firstOrNull().orEmpty()
            add(MangaRef(id = other.id, sourceId = other.sourceId, url = other.url, extra = other.extra, language = otherLang))
        }
    }.filterNot { "${it.sourceId}:${it.id}" == base.key }
        .distinctBy { "${it.sourceId}:${it.id}" }

    val (bestRating, bestVotes) = when {
        base.rating == null -> other.rating to other.ratingVotes
        other.rating == null -> base.rating to base.ratingVotes
        (other.ratingVotes ?: 0) > (base.ratingVotes ?: 0) * 2 && (other.ratingVotes ?: 0) >= 20 ->
            other.rating to other.ratingVotes
        else -> base.rating to (base.ratingVotes ?: other.ratingVotes)
    }

    return base.copy(
        cover = base.cover.ifBlank { other.cover },
        description = base.description.ifBlank { other.description },
        genres = (base.genres + other.genres).distinct(),
        author = base.author.ifBlank { other.author },
        status = base.status.ifBlank { other.status },
        year = base.year ?: other.year,
        anilistId = base.anilistId ?: other.anilistId,
        malId = base.malId ?: other.malId,
        aliases = aliases,
        rating = bestRating,
        ratingVotes = bestVotes,
        languages = langs,
        altSources = altList
    )
}

/**
 * Merge identical manga coming from different language sources into a single card,
 * preserving order, combining available [Manga.languages], and recording alternate readable
 * sources in [Manga.altSources] for in-Details language switching.
 */
internal fun mergeMultilingual(
    items: List<Manga>,
    sourceLanguage: (String) -> String?
): List<Manga> {
    if (items.size <= 1) {
        return items.map { m ->
            val langs = m.effectiveLanguages(sourceLanguage(m.sourceId))
            if (langs == m.languages) m else m.copy(languages = langs)
        }
    }
    val result = mutableListOf<Manga>()
    val byKey = hashMapOf<String, Int>()
    val byAnilist = hashMapOf<Int, Int>()
    val byMal = hashMapOf<Int, Int>()
    val byTitle = hashMapOf<String, Int>()

    fun indexItem(idx: Int, m: Manga) {
        byKey[m.key] = idx
        m.anilistId?.let { byAnilist[it] = idx }
        m.malId?.let { byMal[it] = idx }
        (listOf(m.title) + m.aliases).flatMap(::titleVariants).forEach { name ->
            val n = normalized(cleanTitleForMatch(name))
            if (n.length >= 2) byTitle.putIfAbsent(n, idx)
        }
    }

    for (raw in items) {
        val m = raw.effectiveLanguages(sourceLanguage(raw.sourceId)).let { langs ->
            if (langs == raw.languages) raw else raw.copy(languages = langs)
        }
        val names = (listOf(m.title) + m.aliases)
            .flatMap(::titleVariants)
            .map { normalized(cleanTitleForMatch(it)) }
            .filter { it.length >= 2 }
        val existingIdx = byKey[m.key]
            ?: m.anilistId?.let { byAnilist[it] }
            ?: m.malId?.let { byMal[it] }
            ?: names.firstNotNullOfOrNull { n ->
                val candidateIdx = byTitle[n] ?: return@firstNotNullOfOrNull null
                val existing = result[candidateIdx]
                val yearOk = existing.year == null || m.year == null || abs(existing.year - m.year) <= 1
                val idConflict = (existing.anilistId != null && m.anilistId != null && existing.anilistId != m.anilistId) ||
                    (existing.malId != null && m.malId != null && existing.malId != m.malId)
                if (yearOk && !idConflict) candidateIdx else null
            }
        if (existingIdx == null) {
            val idx = result.size
            result.add(m)
            indexItem(idx, m)
        } else {
            val merged = mergeMangaPair(result[existingIdx], m, sourceLanguage)
            result[existingIdx] = merged
            indexItem(existingIdx, merged)
        }
    }
    return result
}

internal fun isLowVoteInflated(manga: Manga): Boolean {
    val r = manga.rating ?: return false
    val v = manga.ratingVotes
    return (v != null && v < 10 && r >= 9.4) || (v != null && v <= 2 && r >= 8.5)
}

internal fun rankCatalogResults(
    items: List<Manga>,
    sort: CatalogSort,
    isTextSearch: Boolean
): List<Manga> {
    if (isTextSearch || items.size <= 1) return items
    return when (sort) {
        CatalogSort.RATING -> items.sortedByDescending { m ->
            val r = m.rating ?: return@sortedByDescending Double.NEGATIVE_INFINITY
            val base = bayesianRating(r, m.ratingVotes, priorVotes = 30, priorMean = 7.0)
            val lowVotePenalty = when {
                m.ratingVotes != null && m.ratingVotes < 5 -> 1.2
                m.ratingVotes != null && m.ratingVotes < 15 -> 0.4
                else -> 0.0
            }
            base - lowVotePenalty
        }
        CatalogSort.POPULAR -> {
            val (clean, junk) = items.partition { !isLowVoteInflated(it) }
            if (junk.isEmpty()) items else clean + junk
        }
        else -> items
    }
}

internal data class MultilingualQuery(
    val raw: String,
    val latin: String? = null,
    val russian: String? = null,
    val japanese: String? = null,
    val korean: String? = null,
    val chinese: String? = null
) {
    val allVariants: List<String>
        get() = listOfNotNull(raw, latin, russian, japanese, korean, chinese)
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinctBy { normalized(cleanTitleForMatch(it)) }
}

internal fun attachQueryVariantsToMatches(items: List<Manga>, mq: MultilingualQuery): List<Manga> {
    val variants = mq.allVariants
    if (variants.size <= 1) return items
    val variantNorms = variants.map { normalized(cleanTitleForMatch(it)) }.filter { it.length >= 2 }.toSet()
    if (variantNorms.isEmpty()) return items
    return items.map { m ->
        val mine = (listOf(m.title) + m.aliases).map { normalized(cleanTitleForMatch(it)) }
        if (mine.any { it in variantNorms }) {
            m.copy(aliases = mergeAliases(m.title, m.aliases + variants))
        } else {
            m
        }
    }
}

internal fun rankSearchResults(items: List<Manga>, mq: MultilingualQuery): List<Manga> {
    if (items.size <= 1) return items
    val variants = mq.allVariants
    val normVariants = variants.map { normalized(cleanTitleForMatch(it)) }.filter { it.length >= 2 }
    if (normVariants.isEmpty()) return items
    val variantStems = variants.flatMap(::significantStems).distinct()

    fun matchTier(m: Manga): Int {
        val names = (listOf(m.title) + m.aliases).map { normalized(cleanTitleForMatch(it)) }.filter { it.length >= 2 }
        if (names.any { n -> normVariants.any { v -> n == v } }) return 4
        if (names.any { n -> normVariants.any { v -> n.startsWith(v) || (v.length >= 5 && v.startsWith(n)) } }) return 3
        if (names.any { n -> normVariants.any { v -> v.length >= 3 && n.contains(v) } }) return 2
        if (variantStems.isNotEmpty()) {
            val mStems = (listOf(m.title) + m.aliases).flatMap(::significantStems).toSet()
            if (variantStems.any { it in mStems }) return 1
        }
        return 0
    }

    return items.withIndex().sortedWith(
        compareByDescending<IndexedValue<Manga>> { matchTier(it.value) }
            .thenByDescending { it.value.languages.size.coerceAtMost(3) }
            .thenByDescending { it.value.ratingVotes ?: 0 }
            .thenBy { it.index }
    ).map { it.value }
}

internal fun matchTitle(origin: Manga, names: Set<String>, results: List<Manga>): Manga? {
    results.firstOrNull { origin.anilistId != null && origin.anilistId == it.anilistId }?.let { return it }
    results.firstOrNull { origin.malId != null && origin.malId == it.malId }?.let { return it }
    val cleanNames = names.flatMap { listOf(it, normalized(cleanTitleForMatch(it))) }
        .filter { it.length >= 2 }
        .toSet()
    val candidates = results.filter { item ->
        (item.anilistId == null || origin.anilistId == null) &&
            (item.malId == null || origin.malId == null) &&
            (item.year == null || origin.year == null || abs(origin.year - item.year) <= 1) &&
            (listOf(item.title) + item.aliases).flatMap(::titleVariants).any { variant ->
                val rawNorm = normalized(variant)
                val cleanNorm = normalized(cleanTitleForMatch(variant))
                rawNorm in cleanNames || cleanNorm in cleanNames
            }
    }
    if (candidates.isEmpty()) return null
    if (candidates.size == 1) return candidates.single()
    val nonEdition = candidates.filterNot {
        EDITION_SUFFIX_RE.containsMatchIn(it.title) || BRACKET_SUFFIX_RE.containsMatchIn(it.title)
    }
    nonEdition.singleOrNull()?.let { return it }
    candidates.singleOrNull { it.year != null && it.year == origin.year }?.let { return it }
    candidates.singleOrNull { normalized(it.title) in cleanNames }?.let { return it }
    return null
}

