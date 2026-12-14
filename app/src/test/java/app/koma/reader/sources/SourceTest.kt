package app.koma.reader.sources

import app.koma.reader.core.Manga
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class SourceTest {
    private fun fixture(name: String) =
        checkNotNull(javaClass.getResourceAsStream("/sources/$name.json")).bufferedReader().use { it.readText() }

    private fun recorded(response: (HttpUrl) -> String): Sources {
        val client = onlineClient("KomaTest").addInterceptor { chain ->
            val request = chain.request()
            val contents = response(request.url)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK")
                .body(contents.toResponseBody("application/json".toMediaType())).build()
        }.build()
        return Sources(client)
    }

    @Test fun parsesDexV5AndLinksToBothTrackers() = runBlocking {
        val dex = recorded {
            if (it.host != "api.mangadex.org" || it.queryParameter("title") != "Killer Ape") {
                throw IOException("Некорректная ссылка поиска")
            }
            fixture("dex-search")
        }.source("mangadex") as MangaDex
        val hit = dex.search("Killer Ape").single()
        assertEquals("Killer Ape", hit.title)
        assertEquals("Kawabe Masamichi", hit.author)
        assertEquals(105088, hit.anilistId)
        assertEquals(119146, hit.malId)
        assertEquals(2018, hit.year)
        assertTrue("Sci-Fi" in hit.genres)
        assertTrue(hit.cover.endsWith("b9d90bf6-2685-4054-8950-6c118fe4ba26.jpg.512.jpg"))
        val entry = JSONObject(fixture("dex-chapters")).getJSONArray("data").getJSONObject(0)
        val chapter = requireNotNull(dex.parseChapter(entry, "127820bd-8fc5-47b8-8782-e680317bf41d"))
        assertEquals("en", chapter.language)
        assertEquals(1.0, chapter.number, 0.0)
        assertEquals("2018-01-15T16:38:24Z", java.time.Instant.ofEpochMilli(chapter.publishedAt).toString())
        entry.getJSONObject("attributes").put("isUnavailable", true)
        assertNull(dex.parseChapter(entry, hit.id))
    }

    @Test fun dexIdentifiesNativeClientAndHandlesHtmlInsteadOfJson() = runBlocking {
        val html = "<!doctype html><title>MangaDex - Browser verification</title>"
        var sent: okhttp3.Request? = null
        val client = onlineClient("KomaTest", browserUserAgent = "WebView").addInterceptor { chain ->
            sent = chain.request()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(html.toResponseBody("text/html".toMediaType())).build()
        }.build()
        val error = runCatching { Sources(client).source("mangadex").search("One Piece") }.exceptionOrNull()
        assertEquals(KOMA_AGENT, sent?.header("User-Agent"))
        assertEquals("application/json", sent?.header("Accept"))
        assertTrue(error is VerificationRequired)
        assertEquals(sent?.url.toString(), (error as VerificationRequired).url)

        val unavailable = recorded { "<!doctype html><title>Maintenance</title>" }.source("mangadex")
        val failure = runCatching { unavailable.search("One Piece") }.exceptionOrNull()
        assertTrue(failure is IOException && failure !is VerificationRequired)
        assertTrue(failure?.message.orEmpty().contains("веб-страницу"))
        assertFalse(failure?.message.orEmpty().contains("<!doctype"))
    }

    @Test fun realKotatsuRemangaParserHandlesEscapedSlugPaginationAndNestedPages() = runBlocking {
        val calls = mutableListOf<HttpUrl>()
        val sources = recorded { url ->
            calls.add(url)
            when {
                url.encodedPath.contains("/search") -> fixture("remanga-search")
                url.pathSegments.contains("<17.06.2026>look-back") -> fixture("remanga-details")
                "979144" in url.pathSegments -> fixture("remanga-pages")
                url.queryParameter("branch_id") == "29382" && url.queryParameter("page") == "1" -> fixture("remanga-chapters")
                url.queryParameter("branch_id") == "29382" && url.queryParameter("page") == "2" -> fixture("remanga-empty")
                else -> throw IOException("Нет записанного ответа $url")
            }
        }
        val parser = sources.source("remanga")
        val manga = parser.search("Look Back").single()
        assertEquals("Оглянись назад", manga.title)
        assertEquals(2021, manga.year)
        assertTrue("ルックバック" in manga.aliases)
        assertEquals("https://api.remanga.org/media/titles/look-back/cover_bdc5afad.webp", manga.cover)
        val details = parser.getDetails(manga)
        assertTrue("Драма" in details.genres)
        val ch = parser.getChapters(details).single()
        assertEquals("ru", ch.language)
        assertEquals(1.0, ch.number, 0.0)
        val pages = parser.getPages(ch)
        assertEquals(2, pages.size)
        assertTrue(pages[0].url.endsWith("5381768341f22212b83c43a0620c7834.webp"))
        assertEquals(5, calls.size)
        assertTrue(calls.all { it.host == "api.remanga.org" })
        sources.setDomain("remanga", "https://реманга.орг/")
        parser.search("Look Back")
        assertEquals("api." + java.net.IDN.toASCII("реманга.орг"), calls.last().host)
    }

    @Test fun rankingOutageUsesActualRemangaDataWithOriginalSourceId() = runBlocking {
        val sources = recorded { url ->
            if (url.host != "api.remanga.org") throw IOException("Сбой сети")
            fixture("remanga-search")
        }
        val hit = sources.trending().single()
        assertEquals("remanga", hit.sourceId)
        assertEquals("Оглянись назад", hit.title)
        val origin = Manga("751", "anilist", "Look Back", year = 2021, anilistId = 751)
        val result = sources.resolve(origin, listOf("mangadex", "remanga"))
        assertEquals(hit.key, result.key)
        assertEquals(origin.anilistId, result.anilistId)
    }

    @Test fun rejectsUrlsWithCredentialsAndPathsAsMirrorHosts() {
        val sources = recorded { throw IOException("Соединение не ожидалось") }
        listOf("http://remanga.org", "https://remanga.org/user", "https://abc@remanga.org").forEach {
            assertThrows(IllegalArgumentException::class.java) { sources.setDomain("remanga", it) }
        }
    }

    @Test fun readerNeverRequestsPaidRemangaChaptersWithoutPurchase() = runBlocking {
        val sources = recorded { url ->
            when {
                url.encodedPath.contains("/search") -> fixture("remanga-search")
                "chapters" !in url.pathSegments -> fixture("remanga-details")
                url.queryParameter("page") == "1" -> JSONObject(fixture("remanga-chapters")).apply {
                    getJSONArray("results").getJSONObject(0).put("is_paid", true)
                }.toString()
                else -> fixture("remanga-empty")
            }
        }
        val provider = sources.source("remanga")
        assertTrue(provider.getChapters(provider.search("Look Back").single()).isEmpty())
    }

    @Test fun cloudflareNeedsManualActionAndDoesNotRetry() = runBlocking {
        for (code in listOf(403, 503)) {
            var count = 0
            val client = onlineClient("KomaTest").addInterceptor { chain ->
                count++
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(code).message("Unavailable")
                    .body("".toResponseBody()).build()
            }.build()
            val error = runCatching { Sources(client).source("remanga").search("Look Back") }.exceptionOrNull()
            assertTrue(error is VerificationRequired)
            assertTrue((error as VerificationRequired).url.startsWith("https://api.remanga.org/"))
            assertEquals(1, count)
        }
    }

    @Test fun exactTrackerIdBeatsLookalikeNames() {
        val original = Manga("1", "anilist", "Книга", anilistId = 1)
        val noId = Manga("2", "remanga", "Книга")
        val match = Manga("3", "mangadex", "Book", anilistId = 1)
        val conflict = Manga("4", "mangadex", "Книга", anilistId = 4)
        assertEquals(match, matchTitle(original, setOf("книга"), listOf(noId, conflict, match)))
        assertNull(matchTitle(original, setOf("книга"), listOf(conflict)))
        assertNull(matchTitle(original, setOf("книга"), listOf(noId, noId.copy(id = "5"))))
    }
}

