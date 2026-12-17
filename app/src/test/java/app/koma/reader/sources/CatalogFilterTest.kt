package app.koma.reader.sources

import app.koma.reader.core.CANONICAL_GENRES
import app.koma.reader.core.CANONICAL_GENRE_SYNONYMS
import app.koma.reader.core.CANONICAL_GENRE_TO_EN
import app.koma.reader.core.CatalogSort
import app.koma.reader.core.Manga
import app.koma.reader.core.OriginType
import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import app.koma.reader.core.bayesianRating
import app.koma.reader.core.canonicalGenreOrNull
import app.koma.reader.core.displayTitle
import app.koma.reader.core.languageTag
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
                "api.mangadex.org" -> """{"result":"ok","data":[{"id":"dex-2","attributes":{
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

    @Test fun resolveFallsBackBeyondPriorityWhenTitleMissingThere() = runBlocking {
        val sources = recorded { req ->
            when (req.url.host) {
                "api.mangadex.org" -> """{"result":"ok","data":[{"id":"dex-7","attributes":{
                    "title":{"en":"Vagabond"},"year":1998,"links":{"mal":"656","al":"30656"}}}]}"""
                else -> throw IOException("Not found on ${req.url.host}")
            }
        }
        val origin = Manga("30656", "anilist", "Vagabond", year = 1998, anilistId = 30656, malId = 656)
        val match = sources.resolve(origin, listOf("remanga"))
        assertEquals("mangadex:dex-7", match.key)
        assertEquals(30656, match.anilistId)
        assertEquals(656, match.malId)
    }

    @Test fun homeRecommendationsUseOnlyEnabledSourcesAndReuseCachedPagesWhenOffline() = runBlocking {
        val dao = FakeKomaDao()
        val calls = ConcurrentHashMap.newKeySet<String>()
        val remangaFixture = checkNotNull(javaClass.getResourceAsStream("/sources/remanga-search.json"))
            .bufferedReader().use { it.readText() }
        fun dexList(prefix: String, count: Int) = (1..count).joinToString(",", """{"result":"ok","data":[""", "]}") { id ->
            """{"id":"$prefix-$id","attributes":{"title":{"en":"$prefix Title $id"},"altTitles":[],"status":"ongoing","year":2020,"tags":[]},
               "relationships":[{"type":"cover_art","attributes":{"fileName":"c$id.jpg"}}]}"""
        }
        val sources = recorded { req ->
            calls.add(req.url.host)
            when {
                req.url.host == "api.mangadex.org" && req.url.encodedPath.contains("/statistics/manga") ->
                    """{"result":"ok","statistics":{}}"""
                req.url.host == "api.mangadex.org" && req.url.queryParameter("order[rating]") != null ->
                    dexList("rating", 10)
                req.url.host == "api.mangadex.org" && req.url.queryParameter("order[latestUploadedChapter]") != null ->
                    dexList("latest", 10)
                req.url.host == "api.mangadex.org" ->
                    dexList("pop", 20)
                req.url.host == "api.remanga.org" ->
                    remangaFixture
                else -> throw IOException("Offline")
            }
        }
        val first = RecommendationEngine(sources, dao).openHome(listOf("mangadex", "remanga"), emptyMap(), false) {}.second
        assertTrue("api.mangadex.org" in calls)
        assertTrue("api.remanga.org" in calls)
        assertFalse("Disabled Shikimori must not be polled for recommendations", "shikimori.io" in calls)
        assertFalse(
            "Disabled non-priority parsers must not be polled",
            calls.any { "baozimh" in it || "manhuagui" in it || "rawkuma" in it || "readmanga" in it }
        )
        assertTrue(first.hero.isNotEmpty())
        assertTrue(first.recommendations.isNotEmpty())
        assertTrue(first.recommendations.all { it.sourceId in setOf("mangadex", "remanga") })

        val offline = RecommendationEngine(recorded { throw IOException("Offline") }, dao)
        val cached = offline.openHome(listOf("mangadex", "remanga"), emptyMap(), true) {}.second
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

    @Test fun bayesianRatingAndRankCatalogResultsDemoteSingleVoteTenOutOfTen() {
        val junk = Manga("junk", "remanga", "One Vote Gem", rating = 10.0, ratingVotes = 1)
        val hit = Manga("hit", "remanga", "Established Hit", rating = 8.9, ratingVotes = 2500)
        val unrated = Manga("none", "remanga", "No Rating", rating = null)

        assertTrue(bayesianRating(8.9, 2500) > bayesianRating(10.0, 1))
        val byRating = rankCatalogResults(listOf(unrated, junk, hit), CatalogSort.RATING, isTextSearch = false)
        assertEquals(listOf("hit", "junk", "none"), byRating.map { it.id })

        val byPopular = rankCatalogResults(listOf(junk, hit), CatalogSort.POPULAR, isTextSearch = false)
        assertEquals(listOf("hit", "junk"), byPopular.map { it.id })
    }

    @Test fun remangaPopularAndRatingUseVotesOrderingNeverUnfilteredMinusRating() = runBlocking {
        val fixture = checkNotNull(javaClass.getResourceAsStream("/sources/remanga-search.json"))
            .bufferedReader().use { it.readText() }
        val orderings = mutableListOf<String?>()
        val sources = recorded { req ->
            orderings += req.url.queryParameter("ordering")
            fixture
        }
        sources.browse(SearchFilter(sort = CatalogSort.POPULAR, sourceId = "remanga"), page = 0)
        sources.browse(SearchFilter(sort = CatalogSort.RATING, sourceId = "remanga"), page = 0)
        assertEquals(listOf("-votes", "-votes"), orderings)
    }

    @Test fun displayTitlePrefersDeviceLanguageAndFallsBackCleanly() {
        val manga = Manga(
            id = "sl",
            sourceId = "mangadex",
            title = "Solo Leveling",
            aliases = listOf("Поднятие уровня в одиночку (Новелла)", "Поднятие уровня в одиночку", "俺だけレベルアップな件", "나 혼자만 레벨업")
        )
        assertEquals("Поднятие уровня в одиночку", manga.displayTitle("ru"))
        assertEquals("Solo Leveling", manga.displayTitle("en"))
        assertEquals("俺だけレベルアップな件", manga.displayTitle("ja"))
        assertEquals("나 혼자만 레벨업", manga.displayTitle("ko"))
    }

    @Test fun mergeMultilingualCombinesLanguagesAndAltSourcesIntoSingleCard() {
        val ruCard = Manga(
            id = "solo-ru",
            sourceId = "remanga",
            title = "Поднятие уровня в одиночку",
            aliases = listOf("Solo Leveling"),
            rating = 9.4,
            ratingVotes = 12000,
            languages = listOf("ru")
        )
        val multiCard = Manga(
            id = "solo-md",
            sourceId = "mangadex",
            title = "Solo Leveling",
            rating = 9.1,
            ratingVotes = 45000,
            languages = listOf("en", "ja")
        )
        val merged = mergeMultilingual(listOf(ruCard, multiCard)) { id ->
            when (id) {
                "remanga" -> "ru"
                "mangadex" -> "multi"
                else -> null
            }
        }
        assertEquals(1, merged.size)
        val single = merged.single()
        assertEquals("remanga:solo-ru", single.key)
        assertEquals(listOf("ru", "en", "ja"), single.languages)
        assertEquals("RU/EN +1", single.languageTag("ru", maxShown = 2))
        assertEquals("RU/EN/JA", single.languageTag("ru", maxShown = 3))
        assertEquals(1, single.altSources.size)
        assertEquals("mangadex", single.altSources.single().sourceId)
        assertEquals("solo-md", single.altSources.single().id)
    }

    @Test fun enrichMetadataAddsForeignRatingsAndRussianTitlesFromBatchApis() = runBlocking {
        val sources = recorded { req ->
            when (req.url.host) {
                "graphql.anilist.co" -> """
                    {"data":{"p0":{"media":[{
                      "id":86082,"idMal":85781,"averageScore":88,"meanScore":87,"popularity":95000,
                      "title":{"english":"Delicious in Dungeon","romaji":"Dungeon Meshi","native":"ダンジョン飯"},
                      "synonyms":[]
                    }]}}}
                """.trimIndent()
                "shikimori.io" -> """
                    [{"id":85781,"name":"Dungeon Meshi","russian":"Подземелье вкусностей","score":"8.75"}]
                """.trimIndent()
                else -> throw IOException("Unexpected host ${req.url.host}")
            }
        }
        val foreignCard = Manga(
            id = "dm-1",
            sourceId = "kt-en",
            title = "Dungeon Meshi",
            languages = listOf("en")
        )
        val enriched = sources.enrichMetadata(listOf(foreignCard), deviceLang = "ru").single()
        assertEquals(8.8, enriched.rating ?: 0.0, 0.001)
        assertEquals(85781, enriched.malId)
        assertEquals("Подземелье вкусностей", enriched.displayTitle("ru"))

        // Offline failure never throws and returns original list cleanly.
        val offlineSources = recorded { throw IOException("Offline") }
        val intact = offlineSources.enrichMetadata(listOf(foreignCard), deviceLang = "ru")
        assertEquals(listOf(foreignCard), intact)

        // When device language is EN, a Cyrillic-only Russian card gets its English/Romaji title via Shikimori search.
        val ruToEnSources = recorded { req ->
            when (req.url.host) {
                "shikimori.io" -> """
                    [{"id":123,"name":"Battle Through the Heavens","russian":"Расколотая битвой синева небес","score":"8.2"}]
                """.trimIndent()
                else -> throw IOException("Unexpected host ${req.url.host}")
            }
        }
        val ruOnly = Manga(
            id = "btth",
            sourceId = "readmanga",
            title = "Расколотая битвой синева небес",
            rating = 8.4,
            languages = listOf("ru")
        )
        val localizedEn = ruToEnSources.enrichMetadata(listOf(ruOnly), deviceLang = "en").single()
        assertEquals("Battle Through the Heavens", localizedEn.displayTitle("en"))
        assertEquals("Расколотая битвой синева небес", localizedEn.displayTitle("ru"))

        // Russian manhwa on MangaBuff with minor inflection diff falls back to ReManga search for score & EN title.
        val mangaBuffFallbackSources = recorded { req ->
            when (req.url.host) {
                "shikimori.io" -> "[]"
                "api.remanga.org" -> """
                    {"results":[{"main_name":"Выживая в игре за варвара","secondary_name":"Survive as a barbarian in-game","avg_rating":"9.6","total_votes":2988237}]}
                """.trimIndent()
                else -> throw IOException("Unexpected host ${req.url.host}")
            }
        }
        val mbCard = Manga(
            id = "barbarian",
            sourceId = "mangabuff",
            title = "Выживание в игре за варвара",
            languages = listOf("ru")
        )
        val enrichedMb = mangaBuffFallbackSources.enrichMetadata(listOf(mbCard), deviceLang = "en").single()
        assertEquals(9.6, enrichedMb.rating ?: 0.0, 0.001)
        assertEquals("Survive as a barbarian in-game", enrichedMb.displayTitle("en"))
    }

    @Test fun multilingualQueryExpandsRuAndJapaneseQueriesAndRanksExactMatchFirst() = runBlocking {
        val dexQueries = mutableListOf<String?>()
        val sources = recorded { req ->
            when (req.url.host) {
                "api.remanga.org" -> """
                    {"results":[{"id":77,"main_name":"Человек-бензопила","secondary_name":"Chainsaw Man",
                      "another_name":"チェンソーマン","dir":"chainsaw-man","issue_year":2018,"avg_rating":"9.2",
                      "total_votes":500000,"cover":{"mid":"/c.webp"}}]}
                """.trimIndent()
                "shikimori.io" -> """
                    [{"id":116778,"name":"Chainsaw Man","russian":"Человек-бензопила","score":"8.75"}]
                """.trimIndent()
                "graphql.anilist.co" -> """
                    {"data":{"Page":{"media":[{
                      "id":105778,"idMal":116778,"countryOfOrigin":"JP","averageScore":87,"popularity":300000,
                      "title":{"english":"Chainsaw Man","romaji":"Chainsaw Man","native":"チェンソーマン"},
                      "synonyms":["Человек-бензопила"],
                      "coverImage":{"extraLarge":"https://img/csm.jpg"},"startDate":{"year":2018},
                      "genres":["Action"],"description":"","siteUrl":"https://anilist.co/manga/105778"
                    }]}}}
                """.trimIndent()
                "api.mangadex.org" -> {
                    dexQueries += req.url.queryParameter("title")
                    """
                        {"result":"ok","data":[
                          {"id":"md-csm","attributes":{"title":{"en":"Chainsaw Man"},"altTitles":[],"status":"ongoing","year":2018,"tags":[],
                           "availableTranslatedLanguages":["en","ja"]},
                           "relationships":[{"type":"cover_art","attributes":{"fileName":"csm.jpg"}}]}
                        ]}
                    """.trimIndent()
                }
                else -> throw IOException("Unexpected host ${req.url.host}")
            }
        }

        // Russian query resolves Latin + Japanese aliases and queries MangaDex with English title.
        val ruExpanded = sources.expandMultilingualQuery("Человек-бензопила")
        assertEquals("Chainsaw Man", ruExpanded.latin)
        assertEquals("Человек-бензопила", ruExpanded.russian)
        assertEquals("チェンソーマン", ruExpanded.japanese)

        val mdResult = sources.browse(SearchFilter(query = "Человек-бензопила", sourceId = "mangadex"))
        assertEquals("Chainsaw Man", dexQueries.first())
        assertEquals("Chainsaw Man", mdResult.single().title)

        // Japanese query resolves Latin + Russian aliases so all languages merge into #1 result.
        val jaExpanded = sources.expandMultilingualQuery("チェンソーマン")
        assertEquals("Chainsaw Man", jaExpanded.latin)
        assertEquals("Человек-бензопила", jaExpanded.russian)

        val noisy = Manga("noise", "mangadex", "Chainsaw Parody Side Story", languages = listOf("en"))
        val ruExact = Manga("ru-1", "remanga", "Человек-бензопила", languages = listOf("ru"))
        val enExact = Manga("en-1", "mangadex", "Chainsaw Man", languages = listOf("en", "ja"))
        val prepared = attachQueryVariantsToMatches(listOf(noisy, ruExact, enExact), jaExpanded)
        val merged = mergeMultilingual(prepared) { if (it == "remanga") "ru" else "multi" }
        val ranked = rankSearchResults(merged, jaExpanded)
        assertEquals(2, ranked.size)
        assertEquals("Chainsaw Man", ranked.first().displayTitle("en"))
        assertEquals("Человек-бензопила", ranked.first().displayTitle("ru"))
        assertEquals(listOf("ru", "en", "ja"), ranked.first().languages)
    }

    @Test fun russianSearchNeverHijackedByRemangaDoujinshiOrUnenabledChineseParsers() = runBlocking {
        val contactedHosts = java.util.Collections.synchronizedSet(mutableSetOf<String>())
        val sources = recorded { req ->
            contactedHosts += req.url.host
            when (req.url.host) {
                // Reproduces real-world DMCA on ReManga: only a fan doujinshi mentions Chainsaw Man in another_name.
                "api.remanga.org" -> """
                    {"results":[{"id":999,"main_name":"Человекбензопила История Химено Аки и Табака",
                      "secondary_name":"The Story of Himeno, Aki and Tobacco",
                      "another_name":"Chainsaw Man / Человек-бензопила / チェンソーマン / 电锯人 / 鏈鋸人",
                      "dir":"himeno-aki","issue_year":2021,"avg_rating":"8.0","total_votes":218,"cover":{"mid":"/h.webp"}}]}
                """.trimIndent()
                "shikimori.io" -> throw IOException("Shikimori unreachable")
                "api.mangadex.org" -> """
                    {"result":"ok","data":[
                      {"id":"md-csm","attributes":{
                        "title":{"en":"Chainsaw Man"},
                        "altTitles":[{"ru":"Человек-бензопила"},{"ja":"チェンソーマン"},{"zh":"电锯人"}],
                        "originalLanguage":"ja","status":"ongoing","year":2018,"tags":[],
                        "availableTranslatedLanguages":["en","ja"]},
                       "relationships":[{"type":"cover_art","attributes":{"fileName":"csm.jpg"}}]}
                    ]}
                """.trimIndent()
                "graphql.anilist.co" -> """{"data":{"Page":{"media":[]}}}"""
                else -> throw IOException("Unexpected source polled: ${req.url.host}")
            }
        }

        val expanded = sources.expandMultilingualQuery("человек бензопила")
        assertEquals("Chainsaw Man", expanded.latin)
        assertNotEquals("The Story of Himeno, Aki and Tobacco", expanded.latin)
        assertNull("JP manga must not emit a Chinese alias unless origin is CN", expanded.chinese)

        val results = sources.browse(
            filter = SearchFilter(query = "человек бензопила"),
            priority = listOf("mangadex", "remanga")
        )
        assertTrue(results.any { it.displayTitle("en") == "Chainsaw Man" })
        assertFalse(
            "Unenabled Chinese/CJK parsers must never be contacted during normal text search: $contactedHosts",
            contactedHosts.any { host ->
                listOf("baozimh", "komiic", "manhuagui", "webtoons", "rawkuma", "seiga", "naver").any { it in host }
            }
        )

        // matchTitle must link edition-suffixed EN manga to RU source even with +-1 year drift and 2 editions.
        val coloredEn = Manga(
            id = "md-color",
            sourceId = "mangadex",
            title = "Chainsaw Man - Digital Colored Comics",
            aliases = listOf("Человек-бензопила"),
            year = 2018
        )
        val ruCandidates = listOf(
            Manga("rm-1", "kt-readmanga_ru", "Человек-бензопила (Цветная версия)", year = 2019, ratingVotes = 200),
            Manga("rm-2", "kt-readmanga_ru", "Человек-бензопила / Chainsaw Man", year = 2019, ratingVotes = 5000)
        )
        val matched = matchTitle(coloredEn, setOf("chainsawmandigitalcoloredcomics", "человекбензопила"), ruCandidates)
        assertEquals("rm-2", matched?.id)

        // Unicode multiplication sign (SPY×FAMILY) must match ASCII "Spy x Family" and EN fallback parsers exist.
        assertTrue(sources.descriptors.any { it.id == "kt-weebcentral" && it.language == "en" })
        assertTrue(sources.descriptors.any { it.id == "kt-mangapill" && it.language == "en" })
        val mdSpy = Manga("md-spy", "mangadex", "SPY\u00D7FAMILY", year = 2019, languages = listOf("ru", "zh"))
        val wcSpy = Manga("wc-spy", "kt-weebcentral", "Spy x Family", year = 2019, languages = listOf("en"))
        val spyMatched = matchTitle(mdSpy, setOf("spyxfamily"), listOf(wcSpy))
        assertEquals("wc-spy", spyMatched?.id)
        val spyMerged = mergeMultilingual(listOf(mdSpy, wcSpy)) { if (it == "kt-weebcentral") "en" else "multi" }
        assertEquals(1, spyMerged.size)
        assertEquals(listOf("ru", "en", "zh"), spyMerged.single().languages)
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
