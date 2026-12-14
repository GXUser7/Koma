package app.koma.reader.storage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import app.koma.reader.KomaApp
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import java.io.File
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceStorageTest {
    private val app get() = ApplicationProvider.getApplicationContext<KomaApp>()
    private val storage get() = app.storage

    @Test fun importsCbzAndReadsPagesInNaturalOrder() = runBlocking(Dispatchers.IO) {
        withImportedBook("cbz") { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                for ((name, color) in listOf("10.png" to Color.BLUE, "2.png" to Color.RED)) {
                    zip.putNextEntry(ZipEntry("pages/$name"))
                    val image = Bitmap.createBitmap(160, 100, Bitmap.Config.ARGB_8888)
                    try {
                        image.eraseColor(color)
                        check(image.compress(Bitmap.CompressFormat.PNG, 100, zip))
                    } finally {
                        image.recycle()
                    }
                    zip.closeEntry()
                }
            }
        }
    }

    @Test fun importsPdfAndRendersBothPages() = runBlocking(Dispatchers.IO) {
        withImportedBook("pdf") { file ->
            val pdf = PdfDocument()
            try {
                listOf(Color.RED, Color.BLUE).forEachIndexed { i, color ->
                    val page = pdf.startPage(PdfDocument.PageInfo.Builder(320, 200, i + 1).create())
                    try {
                        page.canvas.drawColor(color)
                    } finally {
                        pdf.finishPage(page)
                    }
                }
                file.outputStream().use { pdf.writeTo(it) }
            } finally {
                pdf.close()
            }
        }
    }

    private suspend fun withImportedBook(extension: String, create: (File) -> Unit) {
        val original = File.createTempFile("device-book-", ".$extension", app.cacheDir)
        try {
            create(original)
            val manga = storage.importLocal(Uri.fromFile(original), language = "en")
            val chapter = Chapter("1", manga.id, "local", 1.0, "en", manga.title)
            val folder = File(app.filesDir, "chapters/local/${manga.id}")
            val stored = File(folder, "1.$extension")
            val cached = mutableListOf<File>()
            try {
                assertEquals("local", manga.sourceId)
                assertEquals(original.nameWithoutExtension, manga.title)
                val book = requireNotNull(storage.dao.item(manga.key))
                assertTrue(book.inLibrary)
                assertEquals(1, book.downloaded)
                assertEquals(chapter, storage.local.getChapters(manga).single())
                assertTrue(stored.isFile)
                assertEquals(original.length(), stored.length())
                assertPage(File(requireNotNull(Uri.parse(manga.cover).path)), red = true)
                // Чтение должно работать после потери доступа к исходному документу.
                assertTrue(original.delete())
                val pages = storage.pages(chapter)
                assertEquals(2, pages.size)
                for (index in listOf(1, 0)) {
                    val page = storage.pageFile(chapter, pages, index)
                    cached += page
                    assertPage(page, red = index == 0)
                    assertEquals(page, storage.pageFile(chapter, pages, index))
                }
                storage.progress(chapter, 1, pages.size)
                assertTrue(requireNotNull(storage.dao.chapter(chapter.key)).read)
            } finally {
                storage.delete(chapter)
                folder.delete() // Только пустой каталог только что созданного UUID.
            }
            assertNull(storage.dao.item(manga.key))
            assertNull(storage.dao.chapter(chapter.key))
            assertFalse(stored.exists())
            assertTrue(cached.none { it.exists() })
        } finally {
            original.delete()
        }
    }

    private fun assertPage(file: File, red: Boolean) {
        val bitmap = requireNotNull(BitmapFactory.decodeFile(file.path))
        try {
            val pixel = bitmap.getPixel(bitmap.width / 2, bitmap.height / 2)
            val difference = Color.red(pixel) - Color.blue(pixel)
            assertTrue(if (red) difference > 220 else difference < -220)
        } finally {
            bitmap.recycle()
        }
    }

    @Test fun restoresOnlyTheTemporaryBackupEntryWithoutClaimingDownloads() = runBlocking(Dispatchers.IO) {
        val manga = Manga(UUID.randomUUID().toString(), "local", "DeviceStorageTest")
        val chapter = Chapter("1", manga.id, "local", 1.0, "en")
        check(storage.dao.item(manga.key) == null && storage.dao.chapter(chapter.key) == null)
        val item = LibraryItem(manga, inLibrary = true, chapterKey = chapter.key, page = 2, count = 8, downloaded = 1)
        val entry = ChapterItem(chapter, downloaded = true, page = 2, count = 8)
        val file = File.createTempFile("device-backup-", ".json", app.cacheDir)
        try {
            // Исключаем из сценария остальные книги и историю владельца устройства.
            file.writeText(buildJsonObject {
                put("version", 1)
                put("items", Json.encodeToJsonElement(listOf(item)))
                put("chapters", Json.encodeToJsonElement(listOf(entry)))
            }.toString())
            assertEquals(1, storage.importBackup(Uri.fromFile(file)))
            val restored = requireNotNull(storage.dao.item(manga.key))
            assertTrue(restored.inLibrary)
            assertEquals(2, restored.page)
            assertEquals(0, restored.downloaded)
            assertFalse(requireNotNull(storage.dao.chapter(chapter.key)).downloaded)
        } finally {
            file.delete()
            storage.delete(chapter)
        }
    }
}
