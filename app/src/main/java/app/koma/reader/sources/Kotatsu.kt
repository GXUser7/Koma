package app.koma.reader.sources

import android.graphics.Bitmap as AndroidBitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import app.koma.reader.core.CANONICAL_GENRE_SYNONYMS
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.core.MangaSource
import app.koma.reader.core.OriginType
import app.koma.reader.core.Page
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.SourceDescriptor
import app.koma.reader.core.bayesianRating
import app.koma.reader.core.canonicalGenreOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.jsoup.Jsoup
import org.koitharu.kotatsu.parsers.DirectParsersAccess
import org.koitharu.kotatsu.parsers.InternalParsersApi
import org.koitharu.kotatsu.parsers.MangaLoaderContext
import org.koitharu.kotatsu.parsers.MangaParser
import org.koitharu.kotatsu.parsers.ParsersBundle
import org.koitharu.kotatsu.parsers.bitmap.Bitmap
import org.koitharu.kotatsu.parsers.bitmap.Rect
import org.koitharu.kotatsu.parsers.config.ConfigKey
import org.koitharu.kotatsu.parsers.config.MangaSourceConfig
import org.koitharu.kotatsu.parsers.core.PagedMangaParser
import org.koitharu.kotatsu.parsers.core.ParsersBundleImpl
import org.koitharu.kotatsu.parsers.model.ContentRating
import org.koitharu.kotatsu.parsers.model.ContentType
import org.koitharu.kotatsu.parsers.model.Manga as ParserManga
import org.koitharu.kotatsu.parsers.model.MangaChapter
import org.koitharu.kotatsu.parsers.model.MangaListFilter
import org.koitharu.kotatsu.parsers.model.MangaListFilterOptions
import org.koitharu.kotatsu.parsers.model.MangaSource as ParserSource
import org.koitharu.kotatsu.parsers.model.MangaState
import org.koitharu.kotatsu.parsers.model.MangaTag
import org.koitharu.kotatsu.parsers.model.SortOrder
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

// Only image-based providers that work through HTTP, without background WebView scripting.
private val providers = listOf(
    "REMANGA", "READMANGA_RU", "DESUME", "MANGABUFF",
    "WEEBCENTRAL", "MANGAPILL", "WEBTOONS_EN", "GUYACUBARI", "DANKE",
    "NICOVIDEO_SEIGA", "RAWKUMA",
    "NAVER_WEBTOON",
    "WEBTOONS_ZH", "KOMIIC", "BAOZIMH", "MANHUAGUI"
)

internal class Kotatsu(override val httpClient: OkHttpClient) : MangaLoaderContext() {
    @OptIn(DirectParsersAccess::class)
    override val parsers: ParsersBundle = ParsersBundleImpl
    override val cookieJar get() = httpClient.cookieJar
    private val headers = httpClient.interceptors.filterIsInstance<ParserHeaders>().single()
    private val domains = ConcurrentHashMap<String, String>()

    val sources: Map<String, KotatsuSource> by lazy {
        providers.mapNotNull { parsers.findSource(it) }.filterNot { it.isBroken }.map { info ->
            val parser = newParserInstance(info)
            headers.parsers[info.name] = parser
            KotatsuSource(parser, headers.remanga.takeIf { info.name == "REMANGA" })
        }.associateBy { it.descriptor.id }
    }

    fun setDomain(id: String, domain: String) {
        val source = sources.getValue(id)
        val name = source.parser.source.name
        if (domain.isBlank()) domains.remove(name) else domains[name] = domain
        source.invalidate()
    }

    override fun getConfig(source: ParserSource) = object : MangaSourceConfig {
        @Suppress("UNCHECKED_CAST")
        override fun <T> get(key: ConfigKey<T>): T = when (key) {
            is ConfigKey.Domain -> (domains[source.name] ?: key.defaultValue) as T
            is ConfigKey.InterceptCloudflare -> false as T
            is ConfigKey.ShowSuspiciousContent -> false as T
            else -> key.defaultValue
        }
    }

    override fun getDefaultUserAgent() = headers.browserUserAgent
    override fun requestBrowserAction(parser: MangaParser, url: String): Nothing = throw VerificationRequired(url)

    @Deprecated("Only explicit actions in the user's browser are allowed")
    override suspend fun evaluateJs(script: String): Nothing =
        throw IOException("Фоновый запуск сценариев отключён")

    override suspend fun evaluateJs(baseUrl: String, script: String, timeout: Long): Nothing =
        throw VerificationRequired(baseUrl)

    override fun createBitmap(width: Int, height: Int): Bitmap =
        ParserBitmap(AndroidBitmap.createBitmap(width, height, AndroidBitmap.Config.ARGB_8888))

    override fun redrawImageResponse(response: Response, redraw: (Bitmap) -> Bitmap): Response {
        val original = response.body.byteStream().use { BitmapFactory.decodeStream(it) }
            ?: throw IOException("Не удалось декодировать страницу")
        try {
            val result = (redraw(ParserBitmap(original)) as ParserBitmap).image
            try {
                val bytes = ByteArrayOutputStream()
                if (!result.compress(AndroidBitmap.CompressFormat.PNG, 100, bytes)) throw IOException("Ошибка PNG")
                return response.newBuilder()
                    .header("Content-Type", "image/png")
                    .header("Content-Length", bytes.size().toString())
                    .body(bytes.toByteArray().toResponseBody("image/png".toMediaType()))
                    .build()
            } finally {
                if (result !== original) result.recycle()
            }
        } finally {
            original.recycle()
        }
    }
}

private class ParserBitmap(val image: AndroidBitmap) : Bitmap {
    override val width get() = image.width
    override val height get() = image.height
    override fun drawBitmap(sourceBitmap: Bitmap, src: Rect, dst: Rect) {
        fun Rect.android() = android.graphics.Rect(left, top, right, bottom)
        Canvas(image).drawBitmap((sourceBitmap as ParserBitmap).image, src.android(), dst.android(), null)
    }
}

internal class KotatsuSource(val parser: MangaParser, private val metadata: ReMangaMetadata?) : MangaSource {
    override val descriptor = SourceDescriptor(
        id = if (parser.source.name == "REMANGA") "remanga" else "kt-" + parser.source.name.lowercase(),
        name = if (parser.source.name == "REMANGA") "ReManga" else parser.source.title,
        language = parser.source.locale,
        domains = parser.configKeyDomain.presetValues.toList()
    )

    private val optionsLock = Mutex()
    @Volatile private var cachedOptions: MangaListFilterOptions? = null

    private suspend fun filterOptions(): MangaListFilterOptions? {
        cachedOptions?.let { return it }
        return optionsLock.withLock {
            cachedOptions?.let { return@withLock it }
            try {
                parser.getFilterOptions().also { cachedOptions = it }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    private fun matchTags(requested: Set<String>, available: Set<MangaTag>): Set<MangaTag> {
        if (requested.isEmpty() || available.isEmpty()) return emptySet()
        val matched = linkedSetOf<MangaTag>()
        for (raw in requested) {
            val canonical = canonicalGenreOrNull(raw) ?: raw
            val synonyms = CANONICAL_GENRE_SYNONYMS[canonical] ?: setOf(raw.trim().lowercase())
            val hit = available.firstOrNull { tag ->
                val titleLow = tag.title.trim().lowercase()
                val keyLow = tag.key.trim().lowercase()
                titleLow in synonyms || keyLow in synonyms ||
                    canonicalGenreOrNull(tag.title) == canonical
            }
            if (hit != null) matched.add(hit)
        }
        return matched
    }

    private fun pickSortOrder(sort: CatalogSort, hasQuery: Boolean): SortOrder {
        val supported = parser.availableSortOrders
        // Kotatsu's RemangaParser maps SortOrder.POPULARITY -> ordering=-rating (raw average score with
        // no minimum vote count, flooding page 1 with 1-vote 10.0 junk), whereas SortOrder.RATING maps
        // to ordering=-votes (true popular/high-vote titles like Solo Leveling & Omniscient Reader).
        if (parser.source.name == "REMANGA") {
            val remangaPreferred = when (sort) {
                CatalogSort.POPULAR, CatalogSort.RATING, CatalogSort.RELEVANCE ->
                    listOf(SortOrder.RATING, SortOrder.UPDATED)
                CatalogSort.NEWEST -> listOf(SortOrder.NEWEST, SortOrder.UPDATED, SortOrder.RATING)
                CatalogSort.UPDATED -> listOf(SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.RATING)
            }
            return remangaPreferred.firstOrNull { it in supported } ?: supported.first()
        }
        val preferred = when (sort) {
            CatalogSort.POPULAR -> listOf(SortOrder.POPULARITY, SortOrder.UPDATED, SortOrder.RATING)
            CatalogSort.RATING -> listOf(SortOrder.RATING, SortOrder.POPULARITY, SortOrder.UPDATED)
            CatalogSort.NEWEST -> listOf(SortOrder.NEWEST, SortOrder.ADDED, SortOrder.UPDATED, SortOrder.POPULARITY)
            CatalogSort.UPDATED -> listOf(SortOrder.UPDATED, SortOrder.NEWEST, SortOrder.POPULARITY)
            CatalogSort.RELEVANCE -> if (hasQuery) {
                listOf(SortOrder.RELEVANCE, SortOrder.POPULARITY, SortOrder.RATING)
            } else {
                listOf(SortOrder.POPULARITY, SortOrder.RATING, SortOrder.UPDATED)
            }
        }
        return preferred.firstOrNull { it in supported } ?: supported.first()
    }

    override suspend fun getTrending() = list(
        if (parser.source.name == "REMANGA") SortOrder.RATING else SortOrder.POPULARITY
    )
    suspend fun ranking(trending: Boolean) = list(
        if (parser.source.name == "REMANGA") SortOrder.RATING
        else if (trending) SortOrder.RATING else SortOrder.POPULARITY
    )
    override suspend fun getLatest() = list(SortOrder.UPDATED)
    override suspend fun search(query: String) = list(SortOrder.RELEVANCE, query.trim())

    @OptIn(InternalParsersApi::class)
    override suspend fun browse(filter: SearchFilter, page: Int): List<Manga> = withContext(Dispatchers.IO) {
        val query = filter.query.trim().takeIf { it.isNotEmpty() }
        val caps = parser.filterCapabilities
        val hasFacetFilters = filter.genres.isNotEmpty() ||
            filter.excludedGenres.isNotEmpty() ||
            filter.origins.isNotEmpty() ||
            filter.statuses.isNotEmpty()
        val effectiveSort = if (query != null && filter.sort == CatalogSort.POPULAR) {
            CatalogSort.RELEVANCE
        } else {
            filter.sort
        }
        val selectedOrder = pickSortOrder(effectiveSort, query != null)
        val localQuery = query?.takeUnless { caps.isSearchSupported }
        val remoteQuery = query.takeIf { localQuery == null }

        // Parsers like ReManga/Desu.me separate text search from catalog facet filtering.
        val clientFilterAfterQuery = remoteQuery != null && hasFacetFilters && !caps.isSearchWithFiltersSupported
        val options = if (hasFacetFilters && !clientFilterAfterQuery) filterOptions() else null

        val includedTags = if (options != null) {
            val all = matchTags(filter.genres, options.availableTags)
            if (caps.isMultipleTagsSupported) all else all.take(1).toSet()
        } else emptySet()

        val excludedTags = if (options != null && caps.isTagsExclusionSupported) {
            matchTags(filter.excludedGenres, options.availableTags)
        } else emptySet()

        val mappedStates = if (options != null && filter.statuses.isNotEmpty()) {
            val desired = filter.statuses.map {
                when (it) {
                    PublishStatus.ONGOING -> MangaState.ONGOING
                    PublishStatus.COMPLETED -> MangaState.FINISHED
                    PublishStatus.HIATUS -> MangaState.PAUSED
                }
            }.toSet()
            if (options.availableStates.isNotEmpty()) desired.intersect(options.availableStates) else desired
        } else emptySet()

        val mappedTypes = if (options != null && filter.origins.isNotEmpty()) {
            val desired = filter.origins.map {
                when (it) {
                    OriginType.MANGA_JP -> ContentType.MANGA
                    OriginType.MANHWA_KR -> ContentType.MANHWA
                    OriginType.MANHUA_CN -> ContentType.MANHUA
                    OriginType.ONESHOT -> ContentType.ONE_SHOT
                }
            }.toSet()
            if (options.availableContentTypes.isNotEmpty()) desired.intersect(options.availableContentTypes) else emptySet()
        } else emptySet()

        val ktFilter = MangaListFilter(
            query = remoteQuery,
            tags = includedTags,
            tagsExclude = excludedTags,
            states = mappedStates,
            types = mappedTypes
        )

        // Offset-based parsers don't expose a page size. Match their actual list windows
        // before filtering out adult entries, or page 2 can repeat or skip titles.
        val pageSize = when (parser.source.name) {
            "READMANGA_RU" -> if (ktFilter.isEmpty()) 50 else 20
            "NAVER_WEBTOON" -> when {
                remoteQuery != null -> 10
                includedTags.isEmpty() && mappedStates == setOf(MangaState.FINISHED) -> 45
                else -> 25
            }
            else -> (parser as? PagedMangaParser)?.pageSize?.coerceAtLeast(1) ?: 20
        }
        val offset = page.coerceAtLeast(0) * pageSize

        var results = parser.getList(offset, selectedOrder, ktFilter)
            .filter { it.contentRating != ContentRating.ADULT }
            .filter { localQuery == null || it.title.contains(localQuery, true) || it.altTitles.any { alt -> alt.contains(localQuery, true) } }
            .map { it.toManga() }
            .distinctBy { it.key }

        // Guard against raw 1-vote 10/10 titles flooding RATING pages on Kotatsu catalogues.
        if (remoteQuery == null && effectiveSort == CatalogSort.RATING && results.isNotEmpty()) {
            results = results.sortedWith(
                compareByDescending<Manga> { it.rating != null && (it.ratingVotes == null || it.ratingVotes >= 15) }
                    .thenByDescending { it.rating?.let { r -> bayesianRating(r, it.ratingVotes) } ?: -1.0 }
            )
        }

        if (clientFilterAfterQuery) {
            results = applyClientFacets(results, filter)
        }
        results
    }

    private fun applyClientFacets(items: List<Manga>, filter: SearchFilter): List<Manga> {
        return items.filter { manga ->
            val mangaCanonical = manga.genres.mapNotNull(::canonicalGenreOrNull).toSet()
            val genreOk = filter.genres.isEmpty() || mangaCanonical.isEmpty() ||
                filter.genres.all { g -> (canonicalGenreOrNull(g) ?: g) in mangaCanonical }
            val exclOk = filter.excludedGenres.isEmpty() || mangaCanonical.isEmpty() ||
                filter.excludedGenres.none { g -> (canonicalGenreOrNull(g) ?: g) in mangaCanonical }
            val statusOk = filter.statuses.isEmpty() || manga.status.isBlank() ||
                filter.statuses.any { s ->
                    when (s) {
                        PublishStatus.ONGOING -> manga.status == "Выходит"
                        PublishStatus.COMPLETED -> manga.status == "Завершена"
                        PublishStatus.HIATUS -> manga.status == "Приостановлена"
                    }
                }
            genreOk && exclOk && statusOk
        }
    }

    suspend fun getRelated(manga: Manga): List<Manga> = withContext(Dispatchers.IO) {
        try {
            val info = ParserManga(
                id = manga.id.toLong(), title = manga.title, altTitles = manga.aliases.toSet(),
                url = manga.extra, publicUrl = manga.url, rating = manga.rating?.div(10)?.toFloat() ?: -1f,
                contentRating = null, coverUrl = manga.cover, tags = emptySet(), state = null,
                authors = setOfNotNull(manga.author.takeIf(String::isNotBlank)), source = parser.source,
                description = manga.description.ifBlank { null }
            )
            parser.getRelatedManga(info)
                .filter { it.contentRating != ContentRating.ADULT }
                .map { it.toManga() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun list(order: SortOrder, query: String? = null) = withContext(Dispatchers.IO) {
        val supported = parser.availableSortOrders
        val selected = order.takeIf { it in supported } ?: supported.first()
        val local = query?.takeUnless { parser.filterCapabilities.isSearchSupported }
        val filter = MangaListFilter(query = query.takeIf { local == null })
        parser.getList(0, selected, filter)
            .filter { it.contentRating != ContentRating.ADULT }
            .filter { local == null || it.title.contains(local, true) || it.altTitles.any { alt -> alt.contains(local, true) } }
            .map { it.toManga() }
    }

    // Kotatsu returns the detail card and all chapters in the same call.
    private data class Recent(val key: String, val data: ParserManga, val time: Long)
    private val mutex = Mutex()
    @Volatile private var recent: Recent? = null
    fun invalidate() {
        recent = null
        cachedOptions = null
    }

    private suspend fun load(manga: Manga, chaptersOnly: Boolean): ParserManga = withContext(Dispatchers.IO) {
        mutex.withLock {
            val cache = recent
            recent = null
            if (chaptersOnly && cache != null && cache.key == manga.key &&
                System.nanoTime() - cache.time < TimeUnit.SECONDS.toNanos(30)
            ) return@withLock cache.data
            val info = ParserManga(
                id = manga.id.toLong(), title = manga.title, altTitles = manga.aliases.toSet(),
                url = manga.extra, publicUrl = manga.url, rating = manga.rating?.div(10)?.toFloat() ?: -1f,
                contentRating = null, coverUrl = manga.cover, tags = emptySet(), state = null,
                authors = setOfNotNull(manga.author.takeIf(String::isNotBlank)), source = parser.source,
                description = manga.description.ifBlank { null }
            )
            val result = parser.getDetails(info)
            if (!chaptersOnly) recent = Recent(manga.key, result, System.nanoTime())
            result
        }
    }

    override suspend fun getDetails(manga: Manga): Manga {
        val detail = load(manga, chaptersOnly = false).toManga()
        return detail.copy(
            id = manga.id, anilistId = manga.anilistId, malId = manga.malId, year = detail.year ?: manga.year,
            cover = detail.cover.ifBlank { manga.cover }, description = detail.description.ifBlank { manga.description },
            author = detail.author.ifBlank { manga.author }, rating = detail.rating ?: manga.rating,
            aliases = (manga.aliases + detail.aliases).distinct()
        )
    }

    override suspend fun getChapters(manga: Manga): List<Chapter> = load(manga, chaptersOnly = true).chapters.orEmpty().map {
        // The Guya parser enumerates JSON object keys in unspecified order. Its URL retains the actual chapter number.
        val number = if (parser.source.name in setOf("GUYACUBARI", "DANKE")) it.url.substringAfterLast('/').toDoubleOrNull() else null
        Chapter(
            id = it.id.toString(), mangaId = manga.id, sourceId = descriptor.id, number = number ?: it.number.toString().toDouble(),
            language = language, title = it.title.orEmpty(), publishedAt = it.uploadDate, url = it.url,
            extra = JSONObject().put("volume", it.volume).put("branch", it.branch)
                .put("scanlator", it.scanlator).toString()
        )
    }.distinctBy { it.id }.sortedByDescending { it.number }

    override suspend fun getPages(chapter: Chapter): List<Page> = withContext(Dispatchers.IO) {
        val extras = JSONObject(chapter.extra)
        val ch = MangaChapter(
            id = chapter.id.toLong(), title = chapter.title.ifBlank { null }, number = chapter.number.toFloat(),
            volume = extras.optInt("volume"), url = chapter.url, scanlator = extras.string("scanlator"),
            uploadDate = chapter.publishedAt, branch = extras.string("branch"), source = parser.source
        )
        val referer = "https://${parser.domain}/"
        val rawPages = parser.getPages(ch)
        if (rawPages.isEmpty()) throw IOException("Глава недоступна в ${descriptor.name}")
        val headers = mapOf("Referer" to referer)
        val gate = Semaphore(4)
        coroutineScope {
            rawPages.map { raw ->
                async {
                    gate.withPermit {
                        ensureActive()
                        Page(parser.getPageUrl(raw), headers, descriptor.id)
                    }
                }
            }.awaitAll()
        }
    }

    private fun ParserManga.toManga(): Manga = Manga(
        id = id.toString(), sourceId = descriptor.id, title = title, cover = largeCoverUrl ?: coverUrl.orEmpty(),
        description = Jsoup.parseBodyFragment(description.orEmpty()).text(),
        genres = tags.map { it.title }, author = authors.joinToString(),
        status = when (state) {
            MangaState.ONGOING -> "Выходит"
            MangaState.FINISHED -> "Завершена"
            MangaState.UPCOMING -> "Анонс"
            MangaState.PAUSED -> "Приостановлена"
            MangaState.ABANDONED -> "Выпуск прекращён"
            MangaState.RESTRICTED -> "Доступ ограничен"
            null -> ""
        },
        url = publicUrl, extra = url, aliases = altTitles.toList(),
        rating = rating.takeIf { hasRating }?.times(10f)?.toDouble(),
        languages = listOf(language.lowercase().substringBefore('-'))
            .filter { it.isNotBlank() && it != "multi" }
    ).let { metadata?.enrich(it) ?: it }
}

