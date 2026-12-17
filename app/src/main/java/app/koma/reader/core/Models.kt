package app.koma.reader.core

import kotlinx.serialization.Serializable
import java.util.Locale

@Serializable
data class MangaRef(
    val id: String,
    val sourceId: String,
    val url: String = "",
    val extra: String = "",
    val language: String = ""
)

@Serializable
data class Manga(
    val id: String, val sourceId: String, val title: String,
    val cover: String = "", val description: String = "", val genres: List<String> = emptyList(),
    val author: String = "", val status: String = "", val year: Int? = null,
    val url: String = "", val extra: String = "", val anilistId: Int? = null, val malId: Int? = null,
    val aliases: List<String> = emptyList(), val rating: Double? = null,
    val ratingVotes: Int? = null,
    val languages: List<String> = emptyList(),
    val altSources: List<MangaRef> = emptyList()
) {
    val key: String get() = "$sourceId:$id"
}

fun bayesianRating(
    rating: Double,
    votes: Int?,
    priorVotes: Int = 25,
    priorMean: Double = 7.2
): Double = when {
    votes == null -> if (rating >= 9.75) 7.8 else rating
    votes <= 0 -> priorMean - 1.0
    else -> (votes * rating + priorVotes * priorMean) / (votes + priorVotes)
}

fun Manga.displayTitle(deviceLang: String = Locale.getDefault().language): String {
    val lang = deviceLang.lowercase().substringBefore('-').substringBefore('_')
    val candidates = (listOf(title) + aliases).map(String::trim).filter(String::isNotEmpty).distinct()
    if (candidates.size <= 1) return title
    return when (lang) {
        "ru", "uk", "be" -> {
            candidates.firstOrNull { it.hasCyrillic() && '(' !in it }
                ?: candidates.firstOrNull { it.hasCyrillic() }
                ?: if (title.hasCjk() || title.hasHangul()) {
                    candidates.firstOrNull { it.hasLatin() && !it.hasCjk() && !it.hasHangul() } ?: title
                } else title
        }
        "ja" -> candidates.firstOrNull { it.hasKana() }
            ?: candidates.firstOrNull { it.hasCjk() && !it.hasHangul() }
            ?: title
        "ko" -> candidates.firstOrNull { it.hasHangul() } ?: title
        "zh" -> candidates.firstOrNull { it.hasCjk() && !it.hasKana() && !it.hasHangul() } ?: title
        else -> {
            if (title.hasLatin() && !title.hasCyrillic() && !title.hasCjk() && !title.hasHangul() && '(' !in title) title
            else candidates.firstOrNull { it.hasLatin() && !it.hasCyrillic() && !it.hasCjk() && !it.hasHangul() && '(' !in it }
                ?: candidates.firstOrNull { it.hasLatin() && !it.hasCyrillic() && !it.hasCjk() && !it.hasHangul() }
                ?: title
        }
    }
}

private val LANGUAGE_DISPLAY_ORDER = listOf("ru", "en", "ja", "ko", "zh")

fun Manga.effectiveLanguages(sourceLanguage: String?): List<String> {
    val explicit = languages.asSequence()
        .map { it.trim().lowercase().substringBefore('-').substringBefore('_') }
        .filter { it.isNotBlank() && it != "multi" }
        .distinct()
        .toList()
    val raw = if (explicit.isNotEmpty()) explicit else {
        val src = sourceLanguage?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')
            ?.takeIf { it.isNotBlank() && it != "multi" } ?: return emptyList()
        listOf(src)
    }
    return raw.sortedWith(
        compareBy<String> { code -> LANGUAGE_DISPLAY_ORDER.indexOf(code).let { if (it >= 0) it else Int.MAX_VALUE } }
            .thenBy { it }
    )
}

fun Manga.languageTag(sourceLanguage: String?, maxShown: Int = 2): String? {
    val langs = effectiveLanguages(sourceLanguage)
    if (langs.isEmpty()) return null
    val shown = langs.take(maxShown).joinToString("/") { it.uppercase(Locale.ROOT) }
    val extra = langs.size - maxShown
    return if (extra > 0) "$shown +$extra" else shown
}

private fun String.hasCyrillic(): Boolean = any { it in '\u0400'..'\u04FF' }
private fun String.hasLatin(): Boolean = any { it in 'A'..'Z' || it in 'a'..'z' }
private fun String.hasKana(): Boolean = any { it in '\u3040'..'\u30FF' }
private fun String.hasHangul(): Boolean = any { it in '\uAC00'..'\uD7AF' }
private fun String.hasCjk(): Boolean = any { it in '\u4E00'..'\u9FFF' }

@Serializable
data class Chapter(
    val id: String, val mangaId: String, val sourceId: String,
    val number: Double, val language: String, val title: String = "",
    val publishedAt: Long = 0L, val url: String = "", val extra: String = ""
) {
    val key: String get() = "$sourceId:$mangaId:$id"
}

@Serializable
data class Page(val url: String, val headers: Map<String, String> = emptyMap(), val sourceId: String = "")

data class SourceDescriptor(val id: String, val name: String, val language: String, val domains: List<String> = emptyList())

@Serializable
enum class OriginType(val label: String) {
    MANGA_JP("Манга JP"),
    MANHWA_KR("Манхва KR"),
    MANHUA_CN("Маньхуа CN"),
    ONESHOT("Ваншот")
}

@Serializable
enum class PublishStatus(val label: String) {
    ONGOING("Онгоинг"),
    COMPLETED("Завершена"),
    HIATUS("Пауза")
}

@Serializable
enum class CatalogSort(val label: String) {
    POPULAR("Популярные"),
    RATING("Рейтинг"),
    NEWEST("Новые"),
    UPDATED("Обновлённые"),
    RELEVANCE("Релевантность")
}

@Serializable
data class SearchFilter(
    val query: String = "",
    val genres: Set<String> = emptySet(),
    val excludedGenres: Set<String> = emptySet(),
    val origins: Set<OriginType> = emptySet(),
    val statuses: Set<PublishStatus> = emptySet(),
    val sort: CatalogSort = CatalogSort.POPULAR,
    val sourceId: String? = null
) {
    val activeFilterCount: Int
        get() = genres.size +
            excludedGenres.size +
            origins.size +
            statuses.size +
            (if (sort != CatalogSort.POPULAR && sort != CatalogSort.RELEVANCE) 1 else 0) +
            (if (!sourceId.isNullOrBlank()) 1 else 0)

    val hasFilters: Boolean
        get() = activeFilterCount > 0

    val isActive: Boolean
        get() = query.isNotBlank() || hasFilters
}

@Serializable
data class RecommendationShelf(
    val id: String,
    val title: String,
    val subtitle: String = "",
    val items: List<Manga>,
    val seeAllFilter: SearchFilter? = null
)

val CANONICAL_GENRES: List<String> = listOf(
    "Экшен",
    "Приключения",
    "Комедия",
    "Драма",
    "Фэнтези",
    "Романтика",
    "Психология",
    "Детектив",
    "Триллер",
    "Хоррор",
    "Фантастика",
    "Повседневность",
    "Мистика",
    "Спорт",
    "Этти",
    "Меха"
)

val CANONICAL_GENRE_TO_EN: Map<String, String> = mapOf(
    "Экшен" to "Action",
    "Приключения" to "Adventure",
    "Комедия" to "Comedy",
    "Драма" to "Drama",
    "Фэнтези" to "Fantasy",
    "Романтика" to "Romance",
    "Психология" to "Psychological",
    "Детектив" to "Mystery",
    "Триллер" to "Thriller",
    "Хоррор" to "Horror",
    "Фантастика" to "Sci-Fi",
    "Повседневность" to "Slice of Life",
    "Мистика" to "Supernatural",
    "Спорт" to "Sports",
    "Этти" to "Ecchi",
    "Меха" to "Mecha"
)

val CANONICAL_GENRE_SYNONYMS: Map<String, Set<String>> = mapOf(
    "Экшен" to setOf("action", "экшен", "экшн", "боевик"),
    "Приключения" to setOf("adventure", "приключения"),
    "Комедия" to setOf("comedy", "комедия"),
    "Драма" to setOf("drama", "драма"),
    "Фэнтези" to setOf("fantasy", "фэнтези", "фантазия"),
    "Романтика" to setOf("romance", "романтика"),
    "Психология" to setOf("psychological", "психология", "психологическое"),
    "Детектив" to setOf("mystery", "детектив", "мистерия", "тайна"),
    "Триллер" to setOf("thriller", "триллер", "саспенс"),
    "Хоррор" to setOf("horror", "хоррор", "ужасы"),
    "Фантастика" to setOf("sci-fi", "scifi", "science fiction", "фантастика", "научная фантастика"),
    "Повседневность" to setOf("slice of life", "повседневность"),
    "Мистика" to setOf("supernatural", "мистика", "сверхъестественное"),
    "Спорт" to setOf("sports", "спорт"),
    "Этти" to setOf("ecchi", "этти"),
    "Меха" to setOf("mecha", "меха")
)

private val genreSynonymLookup: Map<String, String> = buildMap {
    for ((canonical, synonyms) in CANONICAL_GENRE_SYNONYMS) {
        put(canonical.lowercase(), canonical)
        for (syn in synonyms) put(syn.lowercase(), canonical)
    }
}

fun canonicalGenreOrNull(raw: String): String? {
    val clean = raw.trim().lowercase()
    if (clean.isEmpty()) return null
    return genreSynonymLookup[clean]
}

interface MangaSource {
    val descriptor: SourceDescriptor
    val language: String get() = descriptor.language
    suspend fun getTrending(): List<Manga>
    suspend fun getLatest(): List<Manga>
    suspend fun search(query: String): List<Manga>
    suspend fun browse(filter: SearchFilter, page: Int = 0): List<Manga> = search(filter.query)
    suspend fun getDetails(manga: Manga): Manga
    suspend fun getChapters(manga: Manga): List<Chapter>
    suspend fun getPages(chapter: Chapter): List<Page>
}

