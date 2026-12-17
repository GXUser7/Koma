package app.koma.reader.sources

import app.koma.reader.core.Manga
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.displayTitle
import app.koma.reader.storage.ChapterItem
import app.koma.reader.storage.DownloadTask
import app.koma.reader.storage.Feed
import app.koma.reader.storage.GlossaryEntry
import app.koma.reader.storage.KomaDao
import app.koma.reader.storage.LibraryItem
import app.koma.reader.storage.PendingSync
import app.koma.reader.storage.TrackerBinding
import app.koma.reader.storage.TranslatedPageEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/**
 * Live JVM API integration audit that runs directly on PC using the real OkHttp client and parsers
 * (no Android build or device install required).
 *
 * Run with:
 *   .\gradlew.bat :app:testDebugUnitTest --tests "*LiveApiAuditTest*" -Dkoma.live=true --console=plain
 */
class LiveApiAuditTest {

    private fun requireLive() {
        assumeTrue(
            "Skipped offline; run with -Dkoma.live=true to audit real remote APIs.",
            System.getProperty("koma.live") == "true"
        )
    }

    private fun withLiveSources(block: suspend (Sources) -> Unit) = runBlocking {
        val client = onlineClient("Koma/1.0 (live-api-audit)").build()
        try {
            block(Sources(client))
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test fun audit01_everySourceCatalogAndEnrichment() {
        requireLive()
        withLiveSources { sources ->
            val allIds = sources.descriptors.map { it.id } + listOf("anilist", "shikimori")
            println("=== LIVE SOURCE CATALOG AUDIT (${allIds.size} services) ===")
            val results = coroutineScope {
                allIds.map { id ->
                    async {
                        val started = System.currentTimeMillis()
                        val outcome = runCatching {
                            withTimeoutOrNull(9_000L) {
                                when (id) {
                                    "shikimori" -> sources.recommendations("shikimori", 0)
                                    else -> sources.browse(SearchFilter(sourceId = id), page = 0)
                                }
                            }
                        }
                        val ms = System.currentTimeMillis() - started
                        Triple(id, ms, outcome)
                    }
                }.awaitAll()
            }

            var okCount = 0
            for ((id, ms, outcome) in results) {
                val lang = sources.languageOf(id) ?: if (id == "mangadex") "multi" else "-"
                val err = outcome.exceptionOrNull()
                val items = outcome.getOrNull()
                when {
                    err != null -> println(
                        "  [FAIL] %-18s (%-5s) %5dms | %s: %s".format(
                            id, lang, ms, err.javaClass.simpleName, err.message?.take(90)
                        )
                    )
                    items == null -> println("  [TIME] %-18s (%-5s) %5dms | timeout".format(id, lang, ms))
                    items.isEmpty() -> println("  [ZERO] %-18s (%-5s) %5dms | 0 items".format(id, lang, ms))
                    else -> {
                        okCount++
                        val rated = items.count { it.rating != null }
                        val covers = items.count { it.cover.isNotBlank() }
                        val sample = items.take(3).joinToString(" | ") { m ->
                            "${m.displayTitle("en").take(26)} (${m.rating?.let { "%.1f".format(it) } ?: "-"})"
                        }
                        println(
                            "  [ OK ] %-18s (%-5s) %5dms | n=%2d cov=%2d rat=%2d | %s".format(
                                id, lang, ms, items.size, covers, rated, sample
                            )
                        )
                    }
                }
            }
            println("Summary: $okCount/${allIds.size} services returned items")
            assertTrue("Expected at least 5 live services to succeed, got $okCount", okCount >= 5)
        }
    }

    @Test fun audit02_russianSearchChainsawManNoChineseAndHasRuPlusEn() {
        requireLive()
        withLiveSources { sources ->
            val priority = listOf("mangadex", "remanga", "kt-readmanga_ru", "kt-mangabuff", "kt-desume")
            val expanded = sources.expandMultilingualQuery("человек бензопила")
            println("=== LIVE MULTILINGUAL QUERY: 'человек бензопила' ===")
            println("  expanded = $expanded")

            val raw = sources.browse(SearchFilter(query = "человек бензопила"), priority = priority)
            val enriched = sources.enrichMetadata(raw.take(12), deviceLang = "en")
            println("  results (${enriched.size} shown of ${raw.size}):")
            enriched.take(10).forEachIndexed { idx, m ->
                println(
                    "    #%d [%-16s] EN='%s' | RU='%s' | langs=%s | rating=%s | alts=%s".format(
                        idx + 1, m.sourceId, m.displayTitle("en"), m.displayTitle("ru"),
                        m.languages, m.rating?.let { "%.1f".format(it) } ?: "-",
                        m.altSources.map { it.sourceId }
                    )
                )
            }

            val top5 = enriched.take(5)
            assertTrue("Expected non-empty search results", top5.isNotEmpty())
            assertTrue(
                "Expected 'Chainsaw Man' in top 5 EN titles, got ${top5.map { it.displayTitle("en") }}",
                top5.any { it.displayTitle("en").contains("Chainsaw Man", ignoreCase = true) }
            )
            val chineseOnlyInTop5 = top5.filter { m ->
                val title = m.displayTitle("en")
                title.any { it in '\u4E00'..'\u9FFF' } && title.none { it in 'A'..'Z' || it in 'a'..'z' }
            }
            assertTrue(
                "Top 5 must NOT contain Chinese-only cards: ${chineseOnlyInTop5.map { it.sourceId to it.title }}",
                chineseOnlyInTop5.isEmpty()
            )

            // Open the canonical Chainsaw Man hit and verify alternate language discovery finds RU + EN chapters!
            val target = top5.first { it.displayTitle("en").equals("Chainsaw Man", ignoreCase = true) }
            val resolved = if (target.needsSource) sources.resolve(target, priority) else target
            val primaryDetails = runCatching { sources.source(resolved.sourceId).getDetails(resolved) }
                .getOrDefault(resolved)
            val mergedPrimary = mergeMangaPair(primaryDetails, resolved, sources::languageOf)
            val primaryChapters = runCatching { sources.source(mergedPrimary.sourceId).getChapters(mergedPrimary) }
                .getOrDefault(emptyList())
            val primaryLangCounts = primaryChapters.groupingBy { it.language.lowercase().substringBefore('-') }.eachCount()
            println("  opened '${mergedPrimary.title}' on ${mergedPrimary.sourceId}: primaryChapters=$primaryLangCounts")

            val discovered = sources.discoverAlternateSources(
                manga = mergedPrimary,
                priority = priority,
                existingSourceIds = mergedPrimary.altSources.mapTo(hashSetOf()) { it.sourceId },
                coveredLanguages = primaryLangCounts.keys
            )
            var full = mergedPrimary
            for (alt in discovered) full = mergeMangaPair(full, alt, sources::languageOf)
            val langCounts = primaryLangCounts.toMutableMap()
            for (ref in full.altSources) {
                val chs = runCatching {
                    withTimeoutOrNull(7_000L) {
                        sources.source(ref.sourceId).getChapters(
                            full.copy(id = ref.id, sourceId = ref.sourceId, url = ref.url, extra = ref.extra)
                        )
                    }.orEmpty()
                }.getOrDefault(emptyList())
                val counts = chs.groupingBy { it.language.lowercase().substringBefore('-') }.eachCount()
                println("    alt ${ref.sourceId} (${ref.id}): chapters=$counts")
                for ((l, c) in counts) langCounts[l] = maxOf(langCounts[l] ?: 0, c)
            }
            println("  FINAL Chainsaw Man chapter counts by language = $langCounts")
            assertTrue("Expected EN chapters for Chainsaw Man, got $langCounts", (langCounts["en"] ?: 0) > 0)
            assertTrue("Expected RU chapters for Chainsaw Man, got $langCounts", (langCounts["ru"] ?: 0) > 0)
        }
    }

    @Test fun audit03_spyFamilyDiscoversBothRuAndEnChapters() {
        requireLive()
        withLiveSources { sources ->
            val priority = listOf("mangadex", "remanga", "kt-readmanga_ru", "kt-mangabuff", "kt-weebcentral")
            println("=== LIVE SPY×FAMILY AUDIT ===")
            val dexHit = runCatching {
                sources.browse(SearchFilter(query = "Spy x Family", sourceId = "mangadex"), priority = priority)
                    .firstOrNull { it.title.contains("SPY", true) && it.title.contains("FAMILY", true) }
            }.getOrNull()
            val seed = dexHit ?: sources.browse(SearchFilter(query = "Spy x Family", sourceId = "anilist"), priority = priority)
                .firstOrNull { it.title.contains("SPY", true) && it.title.contains("FAMILY", true) }
                ?: error("SPY×FAMILY not found on MangaDex or AniList")
            val primary = if (seed.needsSource) sources.resolve(seed, priority) else seed
            val details = runCatching { sources.source(primary.sourceId).getDetails(primary) }.getOrDefault(primary)
            val primaryChapters = runCatching { sources.source(primary.sourceId).getChapters(details) }.getOrDefault(emptyList())
            val primaryCounts = primaryChapters.groupingBy { it.language.lowercase().substringBefore('-') }.eachCount()
            println("  Primary ${primary.sourceId} '${details.title}' (advertised=${details.languages}) -> real chapters=$primaryCounts")

            val discovered = sources.discoverAlternateSources(
                manga = details,
                priority = priority,
                existingSourceIds = emptySet(),
                coveredLanguages = primaryCounts.keys
            )
            println("  discovered alt sources = ${discovered.map { "${it.sourceId}:${it.id} (${it.title})" }}")

            val allCounts = primaryCounts.toMutableMap()
            for (alt in discovered) {
                val chs = runCatching {
                    withTimeoutOrNull(8_000L) { sources.source(alt.sourceId).getChapters(alt) }.orEmpty()
                }.getOrDefault(emptyList())
                val counts = chs.groupingBy { it.language.lowercase().substringBefore('-') }.eachCount()
                println("    alt ${alt.sourceId}: '${alt.title}' -> chapters=$counts")
                for ((l, c) in counts) allCounts[l] = maxOf(allCounts[l] ?: 0, c)
            }
            println("  FINAL SPY×FAMILY chapter counts = $allCounts")
            assertTrue("Expected RU chapters for SPY×FAMILY, got $allCounts", (allCounts["ru"] ?: 0) > 0)
            assertTrue("Expected EN chapters for SPY×FAMILY, got $allCounts", (allCounts["en"] ?: 0) > 0)
        }
    }

    @Test fun audit04_homeFeedRatingsLanguagesAndCleanFiltering() {
        requireLive()
        withLiveSources { sources ->
            val priority = listOf("mangadex", "remanga", "kt-readmanga_ru", "kt-mangabuff", "kt-weebcentral")
            val dao = InMemoryKomaDao()
            val engine = RecommendationEngine(sources, dao)
            val (_, feed) = engine.openHome(priority, emptyMap(), forceRefresh = true) {}
            println("=== LIVE HOME FEED AUDIT ===")
            println("  Hero (${feed.hero.size}):")
            feed.hero.take(6).forEachIndexed { i, m ->
                println("    #${i + 1} '${m.displayTitle("en")}' | rating=${m.rating} | langs=${m.languages} | src=${m.sourceId}")
            }
            println("  Shelves (${feed.shelves.size}): ${feed.shelves.map { "${it.title}(${it.items.size})" }}")
            println("  Recommendations (${feed.recommendations.size}):")
            feed.recommendations.take(12).forEachIndexed { i, m ->
                println(
                    "    #${i + 1} [%-14s] '%-28s' | rat=%-4s | votes=%-6s | langs=%s".format(
                        m.sourceId, m.displayTitle("en").take(28),
                        m.rating?.let { "%.1f".format(it) } ?: "-",
                        m.ratingVotes?.toString() ?: "-",
                        m.languages
                    )
                )
            }
            assertTrue("Hero must not be empty", feed.hero.isNotEmpty())
            assertTrue("Recommendations must not be empty", feed.recommendations.isNotEmpty())
            val ratedRecs = feed.recommendations.count { it.rating != null }
            println("  Rated recommendations: $ratedRecs / ${feed.recommendations.size}")
            assertTrue(
                "Expected majority of recommendations to have ratings ($ratedRecs/${feed.recommendations.size})",
                ratedRecs * 2 >= feed.recommendations.size
            )
            assertFalse(
                "No 1-vote 10.0 inflated junk should appear in top 10 recommendations",
                feed.recommendations.take(10).any(::isLowVoteInflated)
            )
        }
    }

    private class InMemoryKomaDao : KomaDao() {
        private val feeds = ConcurrentHashMap<String, Feed>()
        override fun library(): Flow<List<LibraryItem>> = flowOf(emptyList())
        override fun all(): Flow<List<LibraryItem>> = flowOf(emptyList())
        override fun observe(key: String): Flow<LibraryItem?> = flowOf(null)
        override suspend fun item(key: String): LibraryItem? = null
        override suspend fun shelf(): List<LibraryItem> = emptyList()
        override suspend fun followed(): List<LibraryItem> = emptyList()
        override suspend fun failure(key: String, message: String?) = Unit
        override suspend fun putItem(item: LibraryItem) = Unit
        override fun chapters(key: String): Flow<List<ChapterItem>> = emptyFlow()
        override suspend fun chapterList(key: String): List<ChapterItem> = emptyList()
        override suspend fun chapter(key: String): ChapterItem? = null
        override fun updates(): Flow<List<ChapterItem>> = emptyFlow()
        override fun lastCheck(): Flow<Long?> = flowOf(null)
        override suspend fun putChapters(entries: List<ChapterItem>) = Unit
        override suspend fun putChapter(entry: ChapterItem) = Unit
        override suspend fun removeChapter(key: String) = Unit
        override suspend fun removeItem(key: String) = Unit
        override suspend fun recount(key: String) = Unit
        override fun tasks(): Flow<List<DownloadTask>> = emptyFlow()
        override suspend fun taskList(): List<DownloadTask> = emptyList()
        override suspend fun task(key: String): DownloadTask? = null
        override suspend fun putTask(task: DownloadTask) = Unit
        override suspend fun advance(key: String, request: String, state: String, progress: Float, error: String?) = 0
        override suspend fun resetActiveTasks(): Int = 0
        override suspend fun resetTaskIfActive(key: String, request: String): Int = 0
        override suspend fun removeTask(key: String, request: String) = Unit
        override fun observeTranslation(chapterKey: String, page: Int): Flow<TranslatedPageEntity?> = flowOf(null)
        override suspend fun translation(chapterKey: String, page: Int): TranslatedPageEntity? = null
        override fun observeChapterTranslations(chapterKey: String): Flow<List<TranslatedPageEntity>> = emptyFlow()
        override suspend fun putTranslation(entry: TranslatedPageEntity) = Unit
        override suspend fun removeTranslations(chapterKey: String) = Unit
        override suspend fun removeTranslation(chapterKey: String, page: Int) = Unit
        override fun observeGlossary(mangaKey: String): Flow<List<GlossaryEntry>> = emptyFlow()
        override suspend fun glossary(mangaKey: String): List<GlossaryEntry> = emptyList()
        override suspend fun putGlossary(entry: GlossaryEntry) = Unit
        override suspend fun removeGlossary(mangaKey: String, source: String) = Unit
        override suspend fun feed(key: String): Feed? = feeds[key]
        override suspend fun cache(feed: Feed) { feeds[feed.key] = feed }
        override suspend fun clearFeeds() { feeds.clear() }
        override suspend fun bind(binding: TrackerBinding) = Unit
        override suspend fun bindings(key: String): List<TrackerBinding> = emptyList()
        override suspend fun allBindings(): List<TrackerBinding> = emptyList()
        override suspend fun removeBinding(key: String, tracker: String) = Unit
        override suspend fun removePending(key: String, tracker: String) = Unit
        override suspend fun queue(item: PendingSync) = Unit
        override suspend fun pending(): List<PendingSync> = emptyList()
        override suspend fun pending(key: String, tracker: String): PendingSync? = null
        override suspend fun clearPending(key: String, tracker: String, payload: String) = Unit
        override suspend fun clearPendingTracker(tracker: String) = Unit
        override suspend fun clearBindings(tracker: String) = Unit
    }
}
