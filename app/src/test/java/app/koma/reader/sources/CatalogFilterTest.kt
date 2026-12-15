package app.koma.reader.sources

import app.koma.reader.core.CANONICAL_GENRES
import app.koma.reader.core.CANONICAL_GENRE_SYNONYMS
import app.koma.reader.core.CANONICAL_GENRE_TO_EN
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.OriginType
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.canonicalGenreOrNull
import app.koma.reader.storage.ChapterItem
import app.koma.reader.storage.DownloadTask
import app.koma.reader.storage.Feed
import app.koma.reader.storage.GlossaryEntry
import app.koma.reader.storage.KomaDao
import app.koma.reader.storage.LibraryItem
import app.koma.reader.storage.PendingSync
import app.koma.reader.storage.TrackerBinding
import app.koma.reader.storage.TranslatedPageEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class CatalogFilterTest {

    private fun recorded(handler: (Request) -> String): Sources {
        val client = onlineClient("KomaTest").addInterceptor { chain ->
            val request = chain.request()
            val body = handler(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return Sources(client)
    }

    private fun requestBodyText(req: Request): String {
        val buf = Buffer()
        req.body?.writeTo(buf)
        return buf.readUtf8()
    }

    @Test fun searchFilterCountsAndFlagsAccurately() {
        val empty = SearchFilter()
        assertEquals(0, empty.activeFilterCount)
        assertFalse(empty.hasFilters)
        assertFalse(empty.isActive)

        val queryOnly = SearchFilter(query = "chainsaw")
        assertEquals(0, queryOnly.activeFilterCount)
        assertFalse(queryOnly.hasFilters)
        assertTrue(queryOnly.isActive)

        val queryRelevance = SearchFilter(query = "chainsaw", sort = CatalogSort.RELEVANCE)
        assertEquals(0, queryRelevance.activeFilterCount)
        assertTrue(queryRelevance.isActive)

        val rich = SearchFilter(
            query = "",
            genres = setOf("Экшен", "Фэнтези"),
            excludedGenres = setOf("Хоррор"),
            origins = setOf(OriginType.MANGA_JP, OriginType.MANHWA_KR),
            statuses = setOf(PublishStatus.ONGOING),
            sort = CatalogSort.RATING,
            sourceId = "mangadex"
        )
        assertEquals(8, rich.activeFilterCount)
        assertTrue(rich.hasFilters)
        assertTrue(rich.isActive)
    }

    @Test fun canonicalGenreSynonymsNormalizeRuAndEn() {
        assertEquals(16, CANONICAL_GENRES.size)
        for (genre in CANONICAL_GENRES) {
            assertTrue("Missing EN mapping for $genre", genre in CANONICAL_GENRE_TO_EN)
            assertTrue("Missing synonyms for $genre", genre in CANONICAL_GENRE_SYNONYMS)
            assertEquals(genre, canonicalGenreOrNull(genre))
            assertEquals(genre, canonicalGenreOrNull(CANONICAL_GENRE_TO_EN.getValue(genre)))
        }
        assertEquals("Экшен", canonicalGenreOrNull("Боевик"))
        assertEquals("Экшен", canonicalGenreOrNull("  экшн "))
        assertEquals("Фантастика", canonicalGenreOrNull("Science Fiction"))
        assertEquals("Фантастика", canonicalGenreOrNull("научная фантастика"))
        assertEquals("Хоррор", canonicalGenreOrNull("Ужасы"))
        assertEquals("Повседневность", canonicalGenreOrNull("Slice of Life"))
        assertNull(canonicalGenreOrNull(""))
        assertNull(canonicalGenreOrNull("   "))
        assertNull(canonicalGenreOrNull("NonExistentRandomTag"))
    }

    @Test fun mangaDexBrowseBuildsFullFacetQueryAndCachesTags() = runBlocking {
        var tagCalls = 0
        val mangaUrls = mutableListOf<HttpUrl>()
        val tagPayload = """
            {"result":"ok","data":[
              {"id":"tag-action","attributes":{"group":"genre","name":{"en":"Action"}}},
              {"id":"tag-horror","attributes":{"group":"genre","name":{"en":"Horror"}}},
              {"id":"tag-oneshot","attributes":{"group":"format","name":{"en":"Oneshot"}}}
            ]}
        """.trimIndent()
        val mangaPayload = """
            {"result":"ok","data":[
              {"id":"md-1","attributes":{
                "title":{"en":"Chainsaw Man"},
                "altTitles":[],
                "status":"ongoing",
                "year":2018,
                "tags":[{"attributes":{"name":{"en":"Action"}}}],
                "links":{"al":"105778"}
              },"relationships":[
                {"type":"cover_art","attributes":{"fileName":"cover.jpg"}}
              ]}
            ]}
        """.trimIndent()
        val statsPayload = """{"result":"ok","statistics":{"md-1":{"rating":{"bayesian":8.75}}}}"""

        val sources = recorded { req ->
            when {
                req.url.encodedPath.endsWith("/manga/tag") -> {
                    tagCalls++
                    tagPayload
                }
                req.url.encodedPath.contains("/statistics/manga") -> statsPayload
                else -> {
                    mangaUrls += req.url
                    mangaPayload
                }
            }
        }

        val filter = SearchFilter(
            query = "",
            genres = setOf("Экшен"),
            excludedGenres = setOf("Хоррор"),
            origins = setOf(OriginType.MANGA_JP, OriginType.MANHWA_KR, OriginType.ONESHOT),
            statuses = setOf(PublishStatus.ONGOING),
            sort = CatalogSort.RATING,
            sourceId = "mangadex"
        )

        val page0 = sources.browse(filter, page = 0)
        val page1 = sources.browse(filter, page = 1)

        assertEquals(1, tagCalls)
        assertEquals(2, mangaUrls.size)
        val firstUrl = mangaUrls[0]
        assertNull(firstUrl.queryParameter("title"))
        assertEquals("desc", firstUrl.queryParameter("order[rating]"))
        assertEquals(listOf("tag-action", "tag-oneshot"), firstUrl.queryParameterValues("includedTags[]"))
        assertEquals("AND", firstUrl.queryParameter("includedTagsMode"))
        assertEquals(listOf("tag-horror"), firstUrl.queryParameterValues("excludedTags[]"))
        assertEquals(listOf("ja", "ko"), firstUrl.queryParameterValues("originalLanguage[]"))
        assertEquals(listOf("ongoing"), firstUrl.queryParameterValues("status[]"))
        assertEquals(listOf("safe", "suggestive"), firstUrl.queryParameterValues("contentRating[]"))
        assertEquals("24", mangaUrls[1].queryParameter("offset"))

        assertEquals(1, page0.size)
        assertEquals("Chainsaw Man", page0.single().title)
        assertEquals(8.75, page0.single().rating ?: 0.0, 0.001)
        assertEquals(1, page1.size)
    }

    @Test fun aniListBrowseSendsExactVariablesAndFiltersMultiOrigin() = runBlocking {
        val bodies = mutableListOf<JSONObject>()
        val sources = recorded { req ->
            assertEquals("graphql.anilist.co", req.url.host)
            val body = JSONObject(requestBodyText(req))
            bodies += body
            """
                {"data":{"Page":{"media":[
                  {"id":101,"idMal":201,"status":"RELEASING","countryOfOrigin":"KR",
                   "title":{"english":"Solo Leveling","romaji":"Ore dake Level Up","native":"나 혼자만 레벨업"},
                   "synonyms":[],"coverImage":{"extraLarge":"https://img/kr.jpg"},"startDate":{"year":2018},
                   "genres":["Action","Fantasy"],"averageScore":86,"description":"Hunters","siteUrl":"https://anilist.co/manga/101"},
                  {"id":102,"idMal":202,"status":"FINISHED","countryOfOrigin":"CN",
                   "title":{"english":"CN Title","romaji":"CN Title","native":"CN"},
                   "synonyms":[],"coverImage":{"extraLarge":"https://img/cn.jpg"},"startDate":{"year":2020},
                   "genres":["Action"],"averageScore":81,"description":"","siteUrl":"https://anilist.co/manga/102"}
                ]}}}
            """.trimIndent()
        }

        val singleOrigin = SearchFilter(
            genres = setOf("Экшен"),
            excludedGenres = setOf("Хоррор"),
            origins = setOf(OriginType.MANHWA_KR),
            statuses = setOf(PublishStatus.ONGOING),
            sort = CatalogSort.RATING,
            sourceId = "anilist"
        )
        val res1 = sources.browse(singleOrigin, page = 0)
        val vars1 = bodies[0].getJSONObject("variables")
        assertEquals("KR", vars1.getString("country"))
        assertEquals("Action", vars1.getJSONArray("genreIn").getString(0))
        assertEquals("Horror", vars1.getJSONArray("genreNotIn").getString(0))
        assertEquals("RELEASING", vars1.getJSONArray("statusIn").getString(0))
        assertEquals("SCORE_DESC", vars1.getJSONArray("sort").getString(0))
        assertEquals("Выходит", res1.first().status)
        assertEquals("https://img/kr.jpg", res1.first().cover)

        // Multi-origin omits $country and filters client-side so GraphQL stays valid.
        val multiOrigin = SearchFilter(
            origins = setOf(OriginType.MANGA_JP, OriginType.MANHWA_KR),
            sourceId = "anilist"
        )
        val res2 = sources.browse(multiOrigin, page = 0)
        assertFalse(bodies[1].getJSONObject("variables").has("country"))
        assertEquals(listOf("Solo Leveling"), res2.map { it.title })
    }

    @Test fun tasteProfileWeightsGenresExcludesDroppedAndFiltersOwned() {
        val dao = FakeKomaDao()
        val engine = RecommendationEngine(recorded { throw IOException("No network expected") }, dao)
        val library = listOf(
            LibraryItem(
                manga = Manga("1", "mangadex", "Chainsaw Man", genres = listOf("Action", "Horror"), anilistId = 105778, aliases = listOf("Человек-бензопила")),
                inLibrary = true, status = "CURRENT", lastRead = 5000L
            ),
            LibraryItem(
                manga = Manga("2", "remanga", "Vagabond", genres = listOf("Экшен", "Драма"), anilistId = 30656),
                inLibrary = true, status = "COMPLETED", lastRead = 3000L
            ),
            LibraryItem(
                manga = Manga("3", "mangadex", "Dropped Romance", genres = listOf("Romance"), anilistId = 99999),
                inLibrary = true, status = "DROPPED", lastRead = 9000L
            ),
            LibraryItem(
                manga = Manga("4", "mangadex", "Planning Comedy", genres = listOf("Comedy")),
                inLibrary = true, status = "PLANNING", lastRead = 0L
            )
        )

        val profile = engine.buildTasteProfile(library)
        assertEquals("Экшен", profile.topGenres.first())
        assertFalse("Dropped manga must not boost genres", "Романтика" in profile.topGenres)
        assertEquals("Chainsaw Man", profile.seedManga?.title)

        val candidates = listOf(
            Manga("1", "mangadex", "Chainsaw Man", anilistId = 105778),
            Manga("alt-1", "anilist", "Человек-бензопила"),
            Manga("99", "anilist", "Dropped Romance", anilistId = 99999),
            Manga("200", "anilist", "Vinland Saga", anilistId = 30642),
            Manga("200-dup", "mangadex", "Vinland Saga", anilistId = 30642)
        )
        val filtered = engine.filterOwned(candidates, profile)
        assertEquals(listOf("Vinland Saga"), filtered.map { it.title })
    }

    @Test fun shikimoriPagesUsePublicRankingAndResolveToReadableSource() = runBlocking {
        val sources = recorded { req ->
            when (req.url.host) {
                "shikimori.io" -> {
                    assertEquals("/api/mangas", req.url.encodedPath)
                    assertEquals("2", req.url.queryParameter("page"))
                    assertEquals("ranked", req.url.queryParameter("order"))
                    assertNull(req.header("Authorization"))
                    """[{"id":2,"name":"Berserk","russian":"Берсерк","kind":"manga","aired_on":"1989-08-25",
                        "image":{"original":"/system/mangas/original/2.jpg"},"score":"9.46","url":"/mangas/2-berserk"}]"""
                }
                "api.mangadex.org" -> """{"data":[{"id":"dex-2","attributes":{
                    "title":{"en":"Berserk"},"year":1989,"links":{"mal":"2","al":"30002"}}}]}"""
                else -> throw IOException("Unexpected host")
            }
        }
        val item = sources.recommendations("shikimori", 1).single()
        assertEquals("Берсерк", item.title)
        assertEquals("https://shikimori.io/system/mangas/original/2.jpg", item.cover)
        assertEquals(1989, item.year)
        assertEquals(9.46, item.rating!!, 0.001)
        val match = sources.resolve(item, listOf("mangadex"))
        assertEquals("mangadex:dex-2", match.key)
        assertEquals(2, match.malId)
        assertEquals(30002, match.anilistId)
    }

    @Test fun homeGoesBeyondPriorityAndReusesCachedPagesWhenOffline() = runBlocking {
        val dao = FakeKomaDao()
        val calls = ConcurrentHashMap.newKeySet<String>()
        val sources = recorded { req ->
            calls.add(req.url.host)
            if (req.url.host != "shikimori.io") throw IOException("Offline")
            (1..22).joinToString(",", "[", "]") { id ->
                """{"id":$id,"name":"Real $id","kind":"manga","image":{"original":"/cover/$id.jpg"}}"""
            }
        }
        val first = RecommendationEngine(sources, dao).openHome(listOf("mangadex"), emptyMap(), false) {}.second
        assertTrue(calls.size > 10)
        assertTrue("graphql.anilist.co" in calls)
        assertTrue("api.mangadex.org" in calls)
        assertEquals(8, first.hero.size)
        assertEquals(14, first.recommendations.size)
        val offline = RecommendationEngine(recorded { throw IOException("Offline") }, dao)
        val cached = offline.openHome(listOf("mangadex"), emptyMap(), true) {}.second
        assertEquals(first.hero, cached.hero)
        assertEquals(first.recommendations, cached.recommendations)
    }

    @Test fun loadHomeFallsBackWhenAniListFailsAndCachesShelves() = runBlocking {
        val dao = FakeKomaDao(
            items = listOf(
                LibraryItem(
                    manga = Manga("seed-1", "mangadex", "Frieren", genres = listOf("Fantasy", "Adventure"), anilistId = 118586),
                    inLibrary = true, status = "CURRENT", lastRead = 10_000L
                )
            )
        )
        val mdTagPayload = """
            {"result":"ok","data":[
              {"id":"t-fantasy","attributes":{"group":"genre","name":{"en":"Fantasy"}}},
              {"id":"t-adv","attributes":{"group":"genre","name":{"en":"Adventure"}}}
            ]}
        """.trimIndent()
        val mdListPayload = """
            {"result":"ok","data":[
              {"id":"md-hero","attributes":{"title":{"en":"Dungeon Meshi"},"altTitles":[],"status":"completed","year":2014,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"dm.jpg"}}]},
              {"id":"md-rec","attributes":{"title":{"en":"Witch Hat Atelier"},"altTitles":[],"status":"ongoing","year":2016,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"wha.jpg"}}]}
            ]}
        """.trimIndent()
        val mdGemsPayload = """
            {"result":"ok","data":[
              {"id":"md-hero","attributes":{"title":{"en":"Dungeon Meshi"},"altTitles":[],"status":"completed","year":2014,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"dm.jpg"}}]},
              {"id":"md-gem","attributes":{"title":{"en":"Land of the Lustrous"},"altTitles":[],"status":"completed","year":2012,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"hnk.jpg"}}]}
            ]}
        """.trimIndent()
        val mdStats = """{"result":"ok","statistics":{"md-hero":{"rating":{"bayesian":8.9}},"md-rec":{"rating":{"bayesian":8.6}},"md-gem":{"rating":{"bayesian":9.1}}}}"""

        var networkHits = 0
        val sources = recorded { req ->
            networkHits++
            when {
                req.url.host == "graphql.anilist.co" -> throw IOException("AniList blocked")
                req.url.encodedPath.endsWith("/manga/tag") -> mdTagPayload
                req.url.encodedPath.contains("/statistics/manga") -> mdStats
                req.url.queryParameter("offset") == "24" -> mdGemsPayload
                else -> mdListPayload
            }
        }

        val engine = RecommendationEngine(sources, dao)
        val feed = engine.loadHome(priority = listOf("mangadex"), forceRefresh = false)

        assertTrue(feed.hero.isNotEmpty())
        val shelfIds = feed.shelves.map { it.id }
        assertTrue("for-you" in shelfIds)
        assertTrue("gems" in shelfIds)
        assertTrue("latest" in shelfIds)
        assertFalse("Empty similar shelf must be omitted", "similar" in shelfIds)
        val gems = feed.shelves.first { it.id == "gems" }
        assertEquals(listOf("Land of the Lustrous"), gems.items.map { it.title })
        val forYou = feed.shelves.first { it.id == "for-you" }
        assertEquals("Для тебя по полке", forYou.title)
        assertNotNull(forYou.seeAllFilter)

        // Second call within TTL must hit Room cache with zero network requests for cached slots.
        val hitsAfterFirst = networkHits
        val cachedFeed = engine.loadHome(priority = listOf("mangadex"), forceRefresh = false)
        assertEquals(feed.hero.size, cachedFeed.hero.size)
        // Only the empty "similar" slot (uncached because AniList failed) retries; hero/for-you/gems/latest stay cached!
        assertTrue("Expected cache reuse, hits delta=${networkHits - hitsAfterFirst}", networkHits - hitsAfterFirst <= 1)
    }

    @Test fun browseAllSourcesSurvivesSingleSourceFailure() = runBlocking {
        val mdPayload = """
            {"result":"ok","data":[
              {"id":"ok-1","attributes":{"title":{"en":"Sakamoto Days"},"altTitles":[],"status":"ongoing","year":2020,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"sd.jpg"}}]}
            ]}
        """.trimIndent()
        val sources = recorded { req ->
            when (req.url.host) {
                "api.mangadex.org" -> mdPayload
                else -> throw IOException("Source offline: ${req.url.host}")
            }
        }

        val res = sources.browse(SearchFilter(query = "Sakamoto"), priority = listOf("remanga", "mangadex"))
        assertEquals(listOf("Sakamoto Days"), res.map { it.title })
    }

    @Test fun textSearchAllSourcesFansOutBeyondTopThreeAndStreamsOnPartial() = runBlocking {
        val contactedHosts = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val partialSnapshots = java.util.Collections.synchronizedList(mutableListOf<List<Manga>>())
        val aniListHit = """
            {"data":{"Page":{"media":[
              {"id":155555,"idMal":155555,"status":"RELEASING","countryOfOrigin":"JP",
               "title":{"english":"Henkyou no Yakushi, Miyako de S Rank Boukensha to naru","romaji":"Henkyou no Yakushi","native":"辺境の薬師"},
               "synonyms":[],"coverImage":{"extraLarge":"https://img/hy.jpg"},"startDate":{"year":2022},
               "genres":["Fantasy"],"averageScore":76,"description":"","siteUrl":"https://anilist.co/manga/155555"}
            ]}}}
        """.trimIndent()

        val sources = recorded { req ->
            contactedHosts += req.url.host
            when (req.url.host) {
                "graphql.anilist.co" -> aniListHit
                else -> throw IOException("No match on ${req.url.host}")
            }
        }

        val results = sources.browse(
            filter = SearchFilter(query = "Henkyou no Yakushi"),
            priority = listOf("remanga", "mangadex", "kt-readmanga_ru"),
            page = 0,
            onPartial = { partialSnapshots += it }
        )

        assertTrue("Expected AniList to be queried on 'Все' text search", "graphql.anilist.co" in contactedHosts)
        assertTrue(
            "Expected fan-out beyond top-3 priority (got ${contactedHosts.size} hosts: $contactedHosts)",
            contactedHosts.size > 4
        )
        assertTrue("Expected progressive onPartial emission", partialSnapshots.isNotEmpty())
        assertEquals(
            listOf("Henkyou no Yakushi, Miyako de S Rank Boukensha to naru"),
            results.map { it.title }
        )
    }

    @Test fun textSearchWithPopularSortResolvesToRelevanceAndSkipsDexRatings() = runBlocking {
        var dexStatsCalls = 0
        var dexSearchUrl: HttpUrl? = null
        var aniListBody: JSONObject? = null
        var remangaCalled = false
        val remangaFixture = checkNotNull(javaClass.getResourceAsStream("/sources/remanga-search.json"))
            .bufferedReader().use { it.readText() }
        val mdHit = """
            {"result":"ok","data":[
              {"id":"csm-1","attributes":{"title":{"en":"Chainsaw Man"},"altTitles":[],"status":"ongoing","year":2018,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"csm.jpg"}}]}
            ]}
        """.trimIndent()
        val alHit = """
            {"data":{"Page":{"media":[
              {"id":105778,"idMal":116778,"status":"RELEASING","countryOfOrigin":"JP",
               "title":{"english":"Chainsaw Man","romaji":"Chainsaw Man","native":"チェンソーマン"},
               "synonyms":[],"coverImage":{"extraLarge":"https://img/csm.jpg"},"startDate":{"year":2018},
               "genres":["Action"],"averageScore":87,"description":"","siteUrl":"https://anilist.co/manga/105778"}
            ]}}}
        """.trimIndent()

        val sources = recorded { req ->
            when {
                req.url.host == "api.mangadex.org" && req.url.encodedPath.contains("/statistics/manga") -> {
                    dexStatsCalls++
                    """{"result":"ok","statistics":{}}"""
                }
                req.url.host == "api.mangadex.org" -> {
                    dexSearchUrl = req.url
                    mdHit
                }
                req.url.host == "graphql.anilist.co" -> {
                    aniListBody = JSONObject(requestBodyText(req))
                    alHit
                }
                req.url.host == "api.remanga.org" -> {
                    remangaCalled = true
                    remangaFixture
                }
                else -> throw IOException("Unexpected host ${req.url.host}")
            }
        }

        // MangaDex: POPULAR + non-blank query -> order[relevance]=desc, includes erotica, skips /statistics/manga
        val dexRes = sources.browse(SearchFilter(query = "Chainsaw Man", sort = CatalogSort.POPULAR, sourceId = "mangadex"))
        assertEquals(listOf("Chainsaw Man"), dexRes.map { it.title })
        assertEquals("desc", dexSearchUrl?.queryParameter("order[relevance]"))
        assertNull(dexSearchUrl?.queryParameter("order[followedCount]"))
        assertTrue("erotica" in dexSearchUrl?.queryParameterValues("contentRating[]").orEmpty())
        assertEquals("Text search must skip blocking /statistics/manga call", 0, dexStatsCalls)

        // AniList: POPULAR + non-blank query -> SEARCH_MATCH first
        val alRes = sources.browse(SearchFilter(query = "Chainsaw Man", sort = CatalogSort.POPULAR, sourceId = "anilist"))
        assertEquals(listOf("Chainsaw Man"), alRes.map { it.title })
        assertEquals("SEARCH_MATCH", aniListBody?.getJSONObject("variables")?.getJSONArray("sort")?.getString(0))

        // Kotatsu (ReManga): POPULAR + non-blank query executes cleanly
        val rmRes = sources.browse(SearchFilter(query = "Look Back", sort = CatalogSort.POPULAR, sourceId = "remanga"))
        assertTrue(remangaCalled)
        assertEquals(listOf("Оглянись назад"), rmRes.map { it.title })
    }

    @Test fun mangaDexTextSearchRetriesWithoutHasAvailableChaptersWhenFirstEmpty() = runBlocking {
        val urls = mutableListOf<HttpUrl>()
        val emptyPayload = """{"result":"ok","data":[]}"""
        val hitPayload = """
            {"result":"ok","data":[
              {"id":"hy-1","attributes":{"title":{"en":"Henkyou no Yakushi"},"altTitles":[],"status":"ongoing","year":2022,"tags":[]},
               "relationships":[]}
            ]}
        """.trimIndent()
        val sources = recorded { req ->
            urls += req.url
            if (req.url.queryParameter("hasAvailableChapters") == "true") emptyPayload else hitPayload
        }

        val res = sources.browse(SearchFilter(query = "Henkyou no Yakushi", sourceId = "mangadex"))
        assertEquals(2, urls.size)
        assertEquals("true", urls[0].queryParameter("hasAvailableChapters"))
        assertNull(urls[1].queryParameter("hasAvailableChapters"))
        assertEquals(listOf("Henkyou no Yakushi"), res.map { it.title })
    }

    @Test fun loadHomeColdStartUsesEditorialShelfWhenLibraryEmpty() = runBlocking {
        val dao = FakeKomaDao(items = emptyList())
        val mdPayload = """
            {"result":"ok","data":[
              {"id":"md-classic","attributes":{"title":{"en":"Berserk"},"altTitles":[],"status":"ongoing","year":1989,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"b.jpg"}}]}
            ]}
        """.trimIndent()
        val mdStats = """{"result":"ok","statistics":{"md-classic":{"rating":{"bayesian":9.4}}}}"""
        val sources = recorded { req ->
            when {
                req.url.host == "graphql.anilist.co" -> throw IOException("AniList offline")
                req.url.encodedPath.contains("/statistics/manga") -> mdStats
                else -> mdPayload
            }
        }
        val feed = RecommendationEngine(sources, dao).loadHome(priority = listOf("mangadex"))
        val editorial = feed.shelves.first { it.id == "for-you" }
        assertEquals("Выбор редакции · 8.5+", editorial.title)
        assertEquals(listOf("Berserk"), editorial.items.map { it.title })
        assertTrue(feed.shelves.none { it.id == "similar" })
    }

    @Test fun kotatsuRemangaBrowseWithQueryAndFacetsAppliesClientFilterCleanly() = runBlocking {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/sources/remanga-search.json"))
            .bufferedReader().use { it.readText() }
        val sources = recorded { req ->
            assertEquals("api.remanga.org", req.url.host)
            fixture
        }
        val matched = sources.browse(
            SearchFilter(query = "Look Back", genres = setOf("Драма"), sourceId = "remanga")
        )
        assertEquals(1, matched.size)
        assertEquals("Оглянись назад", matched.single().title)
    }

    @Test fun kotatsuBrowseConvertsZeroBasedPageToItemOffsetForPagination() = runBlocking {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/sources/remanga-search.json"))
            .bufferedReader().use { it.readText() }
        val requestedPages = mutableListOf<String?>()
        val sources = recorded { req ->
            requestedPages += req.url.queryParameter("page")
            fixture
        }
        val filter = SearchFilter(query = "", sort = CatalogSort.POPULAR, sourceId = "remanga")
        sources.browse(filter, page = 0)
        sources.browse(filter, page = 1)
        sources.browse(filter, page = 2)
        assertEquals(listOf("1", "2", "3"), requestedPages)
    }

    @Test fun singleSourceBrowseDeduplicatesDuplicateMangaKeysForCompose() = runBlocking {
        val dupPayload = """
            {"result":"ok","data":[
              {"id":"dup-1","attributes":{"title":{"en":"Title A"},"altTitles":[],"status":"ongoing","year":2020,"tags":[]},"relationships":[]},
              {"id":"dup-1","attributes":{"title":{"en":"Title A"},"altTitles":[],"status":"ongoing","year":2020,"tags":[]},"relationships":[]}
            ]}
        """.trimIndent()
        val sources = recorded { dupPayload }
        val res = sources.browse(SearchFilter(query = "Title", sourceId = "mangadex"))
        assertEquals(1, res.size)
        assertEquals("mangadex:dup-1", res.single().key)
    }

    private class FakeKomaDao(
        private val items: List<LibraryItem> = emptyList()
    ) : KomaDao() {
        private val feeds = ConcurrentHashMap<String, Feed>()

        override fun library(): Flow<List<LibraryItem>> = flowOf(items.filter { it.inLibrary })
        override fun all(): Flow<List<LibraryItem>> = flowOf(items)
        override fun observe(key: String): Flow<LibraryItem?> = flowOf(items.firstOrNull { it.key == key })
        override suspend fun item(key: String): LibraryItem? = items.firstOrNull { it.key == key }
        override suspend fun shelf(): List<LibraryItem> = items.filter { it.inLibrary }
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
