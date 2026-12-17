package app.koma.reader.ui

import app.koma.reader.core.Manga
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CoverRequestTest {
    private val manga = Manga("1", "kt-webtoons_en", "Title",
        cover = "https://webtoon-phinf.pstatic.net/cover.jpg",
        url = "https://m.webtoons.com/en/title/list?title_no=1#read")

    @Test fun onlySendsTheOriginToTheMatchingImageHost() {
        assertEquals("https://m.webtoons.com/", coverReferer(manga))
        assertEquals("https://m.webtoons.com/", coverReferer(manga.copy(sourceId = "kt-webtoons_zh")))
        assertEquals("https://comic.naver.com/", coverReferer(manga.copy(
            sourceId = "kt-naver_webtoon", url = "https://comic.naver.com/webtoon/list?titleId=42",
            cover = "https://image-comic.pstatic.net/cover.jpg")))
        assertEquals("https://a.zazaza.me/", coverReferer(manga.copy(
            sourceId = "kt-readmanga_ru", url = "https://a.zazaza.me/book",
            cover = "https://rm.one-way.work/cover.webp")))
        assertEquals("https://a.zazaza.me/", coverReferer(manga.copy(
            sourceId = "kt-readmanga_ru", url = "https://a.zazaza.me/book",
            cover = "https://staticrm.rmr.rocks/cover.jpg")))
    }

    @Test fun skipsLocalAndMismatchedOrInsecureUrls() {
        assertNull(coverReferer(manga.copy(sourceId = "local")))
        assertNull(coverReferer(manga.copy(cover = "https://webtoon-phinf.pstatic.net.example.org/cover")))
        assertNull(coverReferer(manga.copy(
            sourceId = "kt-readmanga_ru", url = "https://a.zazaza.me/book",
            cover = "https://rmr.rocks.evil.example/cover.jpg")))
        assertNull(coverReferer(manga.copy(cover = manga.cover.replace("https:", "http:"))))
        assertNull(coverReferer(manga.copy(url = "file:///private/book")))
        assertNull(coverReferer(manga.copy(url = "http://m.webtoons.com/title")))
    }
}
