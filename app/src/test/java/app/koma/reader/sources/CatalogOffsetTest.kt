package app.koma.reader.sources

import app.koma.reader.core.PublishStatus
import app.koma.reader.core.SearchFilter
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Test

class CatalogOffsetTest {
    @Test fun secondPageUsesEachParsersOwnWindow() = runBlocking {
        val urls = mutableListOf<HttpUrl>()
        val client = onlineClient("KomaTest").addInterceptor { chain ->
            val request = chain.request()
            urls.add(request.url)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body("{}".toResponseBody()).build()
        }.build()
        val sources = Sources(client)
        sources.source("kt-readmanga_ru").browse(SearchFilter(), page = 1)
        assertEquals("50", urls.last().queryParameter("offset"))

        val naver = sources.source("kt-naver_webtoon")
        naver.browse(SearchFilter(query = "title"), page = 1)
        assertEquals("2", urls.last().queryParameter("page"))
        naver.browse(SearchFilter(statuses = setOf(PublishStatus.COMPLETED)), page = 1)
        assertEquals("2", urls.last().queryParameter("page"))
    }
}
