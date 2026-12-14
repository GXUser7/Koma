package app.koma.reader.storage

import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.ml.SpeechBubble
import app.koma.reader.ml.TranslatedPage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class StorageTest {
    @get:Rule val folder = TemporaryFolder()
    private val png = Base64.getDecoder().decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+X8jcAAAAASUVORK5CYII="
    )
    private val gif = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==")

    @Test fun cbzStoredRoundTripAndRandomAccess() = runBlocking {
        val cbz = folder.newFile("stored.cbz")
        val pages = listOf(png, gif, png)
        Cbz.write(cbz, pages.size) { i, tmp -> tmp.writeBytes(pages[i]) }
        val names = Cbz.names(cbz)
        assertEquals(listOf("000001.png", "000002.gif", "000003.png"), names)
        ZipFile(cbz).use { zip ->
            names.forEach {
                val entry = zip.getEntry(it)
                assertEquals(ZipEntry.STORED, entry.method)
                assertEquals(entry.size, entry.compressedSize)
            }
        }
        val target = folder.newFile("page")
        for (index in listOf(2, 0, 1)) {
            Cbz.extract(cbz, names[index], target)
            assertArrayEquals(pages[index], target.readBytes())
        }
        assertEquals(2, folder.root.listFiles()!!.size)
    }

    @Test fun interruptedDownloadDoesNotReplacePreviousBook() = runBlocking {
        val cbz = folder.newFile("saved.cbz")
        Cbz.write(cbz, 1) { _, target -> target.writeBytes(png) }
        val original = cbz.readBytes()
        val error = runCatching {
            Cbz.write(cbz, 2) { i, target ->
                if (i == 0) target.writeBytes(png) else target.writeText("<html>503</html>")
            }
        }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertArrayEquals(original, cbz.readBytes())
        assertEquals(listOf(cbz), folder.root.listFiles()!!.toList())
    }

    @Test fun importDeflatedCbzAndSkipMetadata() {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            for (path in listOf("folder/10.PnG", "folder/2.png", "__MACOSX/._1.png", "../1.png", "ComicInfo.xml")) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(png)
                zip.closeEntry()
            }
        }
        val target = folder.newFile("file.cbz")
        assertEquals(BookFormat.CBZ, copyBook(bytes.toByteArray().inputStream(), target))
        assertEquals(listOf("folder/2.png", "folder/10.PnG"), Cbz.names(target))
        val first = folder.newFile("first")
        Cbz.extract(target, Cbz.names(target).first(), first)
        assertArrayEquals(png, first.readBytes())
    }

    @Test fun importPdfFromNamelessStreamPreservesDocument() {
        val source = onePagePdf()
        val target = folder.newFile("file.pdf")
        assertEquals(BookFormat.PDF, copyBook(source.inputStream(), target))
        assertArrayEquals(source, target.readBytes())
        assertThrows(IllegalArgumentException::class.java) {
            copyBook("not a book".byteInputStream(), target)
        }
    }

    @Test fun storagePathsCannotEscapeChapterDirectory() {
        val chapter = Chapter("c", "book", "source", 1.0, "ja")
        assertEquals(File(folder.root, "source/book/c.cbz"), folder.root.chapterPath(chapter, "cbz"))
        val foreign = chapter.copy(sourceId = "..", mangaId = "https://host/1", id = "../.private")
        val file = folder.root.chapterPath(foreign, "cbz")
        assertTrue(file.canonicalFile.toPath().startsWith(folder.root.canonicalFile.toPath()))
        assertEquals(3, file.relativeTo(folder.root).toPath().nameCount)
        assertNotEquals(file, folder.root.chapterPath(foreign.copy(id = ".."), "cbz"))
    }

    @Test fun backupRestoresHistoryWithoutClaimingFilesOnNewDevice() {
        val book = Manga("book", "local", "Моя книга", "file:///private/cover")
        val chapter = ChapterItem(Chapter("1", book.id, book.sourceId, 1.0, "en"),
            downloaded = true, page = 2, count = 5)
        val item = LibraryItem(book, inLibrary = true, page = 2, count = 5, lastRead = 13,
            chapterKey = chapter.key, downloaded = 1)
        val output = ByteArrayOutputStream()
        LibraryBackup(items = listOf(item), chapters = listOf(chapter)).write(output)
        val backup = LibraryBackup.read(output.toByteArray().inputStream())
        val read = backup.items.single()
        assertEquals(2, read.page)
        assertEquals(0, read.downloaded)
        assertEquals("", read.manga.cover)
        assertFalse(backup.chapters.single().downloaded)
        assertEquals(item, read.restored(item))
        val newer = item.copy(lastRead = 14, page = 4)
        assertEquals(newer, read.restored(newer))
        assertThrows(IllegalArgumentException::class.java) {
            LibraryBackup.read("""{"version":99,"items":[],"chapters":[]}""".byteInputStream())
        }
    }

    @Test fun roomTranslationKeepsOriginalGeometryAndRussianText() {
        val bubble = SpeechBubble(1, .1f, .2f, .4f, .6f, -1, "Hey!", "Эй!")
        val page = TranslatedPage(1000, 1600, "en", listOf(bubble), "fast")
        val codec = StorageConverters()
        val decoded = codec.toPage(codec.fromPage(page))
        assertEquals(page, decoded)
        assertEquals(bubble.polygon, decoded.bubbles.single().polygon)
    }

    @Test fun reindexedAndBackfilledChaptersAreNotNewReleases() {
        val previous = Chapter("id-1", "book", "site", 5.0, "ru")
        val releases = ReleaseIndex(listOf(previous, previous.copy(number = 12.0, language = "en")))
        assertFalse(ReleaseIndex(emptyList()).isNew(previous))
        assertFalse(releases.isNew(previous.copy(id = "reindexed", publishedAt = 1000L)))
        assertFalse(releases.isNew(previous.copy(id = "archive", number = 3.0)))
        assertFalse(releases.isNew(previous.copy(language = "ja", number = 1.0)))
        assertTrue(releases.isNew(previous.copy(number = 5.5)))
        assertTrue(releases.isNew(previous.copy(language = "en", number = 13.0)))
    }

    @Test fun reconcileResetsOrphanedActiveTasksOnlyWhenWorkerStopped() {
        val ch1 = Chapter("1", "book", "site", 1.0, "en")
        val ch2 = Chapter("2", "book", "site", 2.0, "ja")
        val ch3 = Chapter("3", "book", "site", 3.0, "en")
        val ch4 = Chapter("4", "book", "site", 4.0, "ko")
        val tasks = listOf(
            DownloadTask(ch1, translate = true, progress = 0.25f, state = "DOWNLOADING", error = "stale"),
            DownloadTask(ch2, translate = true, progress = 0.72f, state = "TRANSLATING", error = null),
            DownloadTask(ch3, translate = true, progress = 0.50f, state = "PAUSED", error = null),
            DownloadTask(ch4, translate = true, progress = 0.60f, state = "ERROR", error = "boom")
        )
        // Running worker -> states stay untouched.
        assertEquals(tasks, reconcileTaskStates(tasks, queueWorkerRunning = true))

        // Stopped/dead worker -> DOWNLOADING & TRANSLATING reset to QUEUED, PAUSED/ERROR preserved.
        val reconciled = reconcileTaskStates(tasks, queueWorkerRunning = false)
        assertEquals("QUEUED", reconciled[0].state)
        assertNull(reconciled[0].error)
        assertEquals(0.25f, reconciled[0].progress, 0.0001f)
        assertEquals("QUEUED", reconciled[1].state)
        assertNull(reconciled[1].error)
        assertEquals(0.72f, reconciled[1].progress, 0.0001f)
        assertEquals("PAUSED", reconciled[2].state)
        assertEquals("ERROR", reconciled[3].state)
        assertEquals("boom", reconciled[3].error)
    }

    @Test fun chargerGateAppliesOnlyToUnattendedDownloadedTranslateTasks() {
        val chapter = Chapter("1", "book", "site", 1.0, "en")
        val unattended = DownloadTask(chapter, translate = true, progress = 0.5f, state = "QUEUED", immediate = false)
        val explicit = unattended.copy(immediate = true)
        val plainDownload = unattended.copy(translate = false)

        assertTrue(isTaskWaitingForCharger(unattended, chargingOnlySetting = true, isDeviceCharging = false, isChapterDownloaded = true))
        assertFalse(isTaskWaitingForCharger(unattended, chargingOnlySetting = true, isDeviceCharging = true, isChapterDownloaded = true))
        assertFalse(isTaskWaitingForCharger(unattended, chargingOnlySetting = false, isDeviceCharging = false, isChapterDownloaded = true))
        assertFalse(isTaskWaitingForCharger(unattended, chargingOnlySetting = true, isDeviceCharging = false, isChapterDownloaded = false))
        assertFalse(isTaskWaitingForCharger(explicit, chargingOnlySetting = true, isDeviceCharging = false, isChapterDownloaded = true))
        assertFalse(isTaskWaitingForCharger(plainDownload, chargingOnlySetting = true, isDeviceCharging = false, isChapterDownloaded = true))
        assertFalse(isTaskWaitingForCharger(unattended.copy(state = "PAUSED"), chargingOnlySetting = true, isDeviceCharging = false, isChapterDownloaded = true))
        assertFalse(isTaskWaitingForCharger(unattended.copy(state = "TRANSLATING"), chargingOnlySetting = true, isDeviceCharging = false, isChapterDownloaded = true))
    }

    @Test fun queueEvaluatorSkipsBlockedTasksAndRunsEligibleChapters() {
        val chNet = Chapter("net", "book", "site", 1.0, "en")
        val chCharge = Chapter("charge", "book", "site", 2.0, "ja")
        val chReady = Chapter("ready", "book", "site", 3.0, "en")
        val chPaused = Chapter("paused", "book", "site", 4.0, "en")
        val tasks = listOf(
            DownloadTask(chNet, translate = true, state = "QUEUED", immediate = true),
            DownloadTask(chCharge, translate = true, progress = 0.5f, state = "QUEUED", immediate = false),
            DownloadTask(chReady, translate = true, progress = 0.5f, state = "QUEUED", immediate = true),
            DownloadTask(chPaused, translate = true, progress = 0.5f, state = "PAUSED", immediate = true)
        )
        val downloadedKeys = setOf(chCharge.key, chReady.key, chPaused.key)

        // Offline + off-charger: skips chNet (network) & chCharge (charger), runs chReady immediately!
        val eval = evaluateQueueTasks(
            tasks = tasks,
            isDownloaded = { it.key in downloadedKeys },
            isOnline = false,
            chargingOnlySetting = true,
            isDeviceCharging = false
        )
        assertEquals(chReady.key, eval.nextRunnable?.key)
        assertTrue(eval.hasImmediateRunnable)
        assertTrue(eval.hasNetworkBlocked)
        assertTrue(eval.hasChargingBlocked)

        // Deferring chReady leaves only blocked tasks (no runnable work right now).
        val evalDeferred = evaluateQueueTasks(
            tasks = tasks,
            deferredKeys = setOf(chReady.key),
            isDownloaded = { it.key in downloadedKeys },
            isOnline = false,
            chargingOnlySetting = true,
            isDeviceCharging = false
        )
        assertNull(evalDeferred.nextRunnable)
        assertFalse(evalDeferred.hasImmediateRunnable)
        assertTrue(evalDeferred.hasNetworkBlocked)
        assertTrue(evalDeferred.hasChargingBlocked)

        // Plugging charger in makes chCharge runnable even while offline!
        val evalOnCharger = evaluateQueueTasks(
            tasks = tasks,
            deferredKeys = setOf(chReady.key),
            isDownloaded = { it.key in downloadedKeys },
            isOnline = false,
            chargingOnlySetting = true,
            isDeviceCharging = true
        )
        assertEquals(chCharge.key, evalOnCharger.nextRunnable?.key)
        assertFalse(evalOnCharger.hasChargingBlocked)
        assertTrue(evalOnCharger.hasNetworkBlocked)
    }

    @Test fun autoOcrGateAllowsOnlySupportedNonRussianLanguagesWhenModelsInstalled() {
        assertTrue(shouldRunAutoOcr("en", modelsReady = true))
        assertTrue(shouldRunAutoOcr("en-US", modelsReady = true))
        assertTrue(shouldRunAutoOcr("ja", modelsReady = true))
        assertTrue(shouldRunAutoOcr("ko", modelsReady = true))
        assertTrue(shouldRunAutoOcr("zh-CN", modelsReady = true))
        assertFalse(shouldRunAutoOcr("ru", modelsReady = true))
        assertFalse(shouldRunAutoOcr("RU-ru", modelsReady = true))
        assertFalse(shouldRunAutoOcr("fr", modelsReady = true))
        assertFalse(shouldRunAutoOcr("en", modelsReady = false))
        assertFalse(shouldRunAutoOcr("ja", modelsReady = false))
    }

    // Одна страница PDF с таблицей xref. Здесь проверяется копирование потока SAF.
    // Открытие дескриптора PdfRenderer проверяется на Android.
    private fun onePagePdf(): ByteArray {
        val contents = "0.2 g 10 10 80 80 re f\n"
        val objects = listOf(
            "<< /Type /Catalog /Pages 2 0 R >>",
            "<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
            "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 100 100] /Resources << >> /Contents 4 0 R >>",
            "<< /Length #LEN >>\nstream\n#CONTENTSendstream".replace("#LEN", contents.length.toString())
                .replace("#CONTENTS", contents)
        )
        val pdf = StringBuilder("%PDF-1.4\n")
        val offsets = objects.mapIndexed { i, body ->
            pdf.length.also { pdf.append(i + 1).append(" 0 obj\n").append(body).append("\nendobj\n") }
        }
        val xref = pdf.length
        pdf.append("xref\n0 5\n0000000000 65535 f \n")
        offsets.forEach { pdf.append(it.toString().padStart(10, '0')).append(" 00000 n \n") }
        pdf.append("trailer\n<< /Size 5 /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n")
        return pdf.toString().toByteArray()
    }
}
