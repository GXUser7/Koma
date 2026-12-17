package app.koma.reader.ui

import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.storage.ChapterItem
import app.koma.reader.storage.LibraryItem
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class ShelfUxTest {

    @Test fun libraryFilterAndSortCoversStatusesSearchAndOrder() {
        val csm = LibraryItem(
            manga = Manga("1", "mangadex", "Chainsaw Man", aliases = listOf("Человек-бензопила")),
            inLibrary = true, status = "CURRENT", lastRead = 5000L, unread = 3, downloaded = 2
        )
        val vagabond = LibraryItem(
            manga = Manga("2", "remanga", "Vagabond"),
            inLibrary = true, status = "COMPLETED", lastRead = 2000L, unread = 0, downloaded = 0
        )
        val op = LibraryItem(
            manga = Manga("3", "kt-readmanga_ru", "One Piece"),
            inLibrary = true, status = "CURRENT", lastRead = 4000L, unread = 7, downloaded = 5
        )
        val offlineOnly = LibraryItem(
            manga = Manga("4", "local", "Local CBZ"),
            inLibrary = false, status = "CURRENT", lastRead = 0L, unread = 0, downloaded = 1
        )
        val all = listOf(csm, vagabond, op, offlineOnly)

        assertEquals(listOf("1", "3", "2"), filterAndSortLibrary(all, LibraryFilter.ALL, LibrarySort.RECENT, "", "en").map { it.manga.id })
        assertEquals(listOf("1", "3", "2"), filterAndSortLibrary(all, LibraryFilter.ALL, LibrarySort.TITLE, "", "en").map { it.manga.id })
        assertEquals(listOf("3", "1", "2"), filterAndSortLibrary(all, LibraryFilter.ALL, LibrarySort.UNREAD, "", "en").map { it.manga.id })
        assertEquals(listOf("3", "1", "2"), filterAndSortLibrary(all, LibraryFilter.ALL, LibrarySort.DOWNLOADED, "", "en").map { it.manga.id })
        assertEquals(listOf("2"), filterAndSortLibrary(all, LibraryFilter.COMPLETED, LibrarySort.RECENT, "", "en").map { it.manga.id })
        assertEquals(listOf("1", "3", "4"), filterAndSortLibrary(all, LibraryFilter.DOWNLOADED, LibrarySort.RECENT, "", "en").map { it.manga.id })
        assertEquals(listOf("1"), filterAndSortLibrary(all, LibraryFilter.ALL, LibrarySort.RECENT, "бензопила", "en").map { it.manga.id })
    }

    @Test fun updatesGroupingMergesMultiChapterDropsByDayAndManga() {
        val day1 = LocalDate.of(2026, 12, 17).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + 3_600_000L
        val day2 = LocalDate.of(2026, 12, 16).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() + 3_600_000L

        fun ch(id: String, mangaId: String, num: Double, added: Long, title: String = "") = ChapterItem(
            key = "remanga:$mangaId:$id",
            mangaKey = "remanga:$mangaId",
            chapter = Chapter(id = id, mangaId = mangaId, sourceId = "remanga", number = num, language = "ru", title = title),
            added = added
        )

        val feed = listOf(
            ch("c1", "op", 1132.0, day1 + 2000L, "Остров"),
            ch("c2", "op", 1130.0, day1 + 1000L),
            ch("c3", "op", 1131.0, day1 + 1500L),
            ch("c4", "csm", 188.0, day1 + 500L, "Тишина"),
            ch("c5", "unfollowed", 10.0, day1 + 500L),
            ch("c6", "op", 1129.0, day2 + 1000L)
        )

        val grouped = groupUpdatesByDayAndManga(
            feed = feed,
            followedKeys = setOf("remanga:op", "remanga:csm"),
            zone = ZoneOffset.UTC
        )
        assertEquals(2, grouped.size)
        val (firstDay, firstGroups) = grouped[0]
        assertEquals(LocalDate.of(2026, 12, 17), firstDay)
        assertEquals(listOf("remanga:op", "remanga:csm"), firstGroups.map { it.mangaKey })
        assertEquals(listOf(1132.0, 1131.0, 1130.0), firstGroups[0].chapters.map { it.chapter.number })
        assertEquals("Гл. 1130–1132 · 3 новые", chapterRangeSummary(firstGroups[0].chapters))
        assertEquals("Гл. 188 · Тишина", chapterRangeSummary(firstGroups[1].chapters))
    }
}
