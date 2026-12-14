package app.koma.reader.storage

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.documentfile.provider.DocumentFile
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.core.MangaSource
import app.koma.reader.core.Page
import app.koma.reader.core.SourceDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.max
import kotlin.math.sqrt

private const val LOCAL = "local"
private val safeName = Regex("[A-Za-z0-9_-][A-Za-z0-9._-]{0,127}")

// UUID и числовые идентификаторы остаются читаемыми, URL и спецсимволы не образуют пути.
internal fun pathId(id: String): String = if (safeName.matches(id)) id else {
    val sha = MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
    "~" + sha.joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}

internal fun File.chapterPath(chapter: Chapter, extension: String): File =
    resolve(pathId(chapter.sourceId)).resolve(pathId(chapter.mangaId))
        .resolve(pathId(chapter.id) + "." + extension)

private inline fun <T> File.withPdf(block: (PdfRenderer) -> T): T {
    val descriptor = ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_ONLY)
    // При успешном открытии владение дескриптором переходит к PdfRenderer.
    val renderer = try {
        PdfRenderer(descriptor)
    } catch (failure: Throwable) {
        descriptor.close()
        throw failure
    }
    return renderer.use(block)
}

private fun renderPdf(file: File, index: Int, target: File) = file.withPdf { renderer ->
    renderer.openPage(index).use { page ->
        val w = page.width.toDouble()
        val h = page.height.toDouble()
        require(w > 0 && h > 0) { "Некорректный размер PDF" }
        val scale = minOf(2048.0 / w, 8192.0 / h, sqrt(8_000_000 / (w * h)))
        val bitmap = Bitmap.createBitmap(max(1, (w * scale).toInt()), max(1, (h * scale).toInt()), Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.WHITE)
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
            target.outputStream().buffered().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "Не удалось записать страницу PDF" }
            }
        } finally {
            bitmap.recycle()
        }
    }
}

internal fun storedPages(file: File): List<Page> = if (file.extension == "pdf") {
    val count = file.withPdf { it.pageCount }
    require(count > 0) { "У PDF нет страниц" }
    List(count) { Page(file.toURI().toASCIIString() + "#page=" + (it + 1)) }
} else {
    Cbz.names(file).map { name ->
        Page("jar:" + file.toURI().toASCIIString() + "!/" + Uri.encode(name))
    }
}

internal fun extractPage(file: File, pages: List<Page>, index: Int, target: File) {
    if (file.extension == "pdf") {
        renderPdf(file, index, target)
    } else {
        // При завершении скачивания между открытием главы и чтением могли остаться сетевые URL.
        val url = pages[index].url
        val name = if (url.startsWith("jar:")) Uri.decode(url.substringAfterLast("!/"))
            else Cbz.names(file)[index]
        Cbz.extract(file, name, target)
    }
}

private fun makeCover(page: File, target: File) {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(page.absolutePath, opts)
    require(opts.outWidth > 0 && opts.outHeight > 0) { "Не удалось прочитать первую страницу" }
    opts.inJustDecodeBounds = false
    opts.inSampleSize = 1
    while (max(opts.outWidth, opts.outHeight) / opts.inSampleSize > 1024) {
        opts.inSampleSize *= 2
    }
    val cover = requireNotNull(BitmapFactory.decodeFile(page.absolutePath, opts)) { "Ошибка декодирования обложки" }
    try {
        target.outputStream().use {
            check(cover.compress(Bitmap.CompressFormat.JPEG, 90, it)) { "Не удалось сохранить обложку" }
        }
    } finally {
        cover.recycle()
    }
}

class LocalSource internal constructor(
    private val context: Context,
    private val dao: KomaDao,
    private val directory: File
) : MangaSource {
    override val descriptor = SourceDescriptor(LOCAL, "На устройстве", "multi")

    override suspend fun getTrending() = getLatest()
    override suspend fun getLatest() = dao.shelf().map { it.manga }.filter { it.sourceId == LOCAL }
    override suspend fun search(query: String) = getLatest().filter { it.title.contains(query, true) }
    override suspend fun getDetails(manga: Manga) = dao.item(manga.key)?.manga ?: manga
    override suspend fun getChapters(manga: Manga) = dao.chapterList(manga.key).map { it.chapter }
    override suspend fun getPages(chapter: Chapter) = withContext(Dispatchers.IO) {
        storedPages(requireNotNull(file(chapter)) { "Импортируй книгу повторно на этом устройстве" })
    }

    internal fun file(chapter: Chapter): File? =
        directory.chapterPath(chapter, "cbz").takeIf { it.isFile }
            ?: directory.chapterPath(chapter, "pdf").takeIf { it.isFile }

    internal fun coverFile(chapter: Chapter) = directory.chapterPath(chapter, "cover.jpg")

    internal suspend fun importBook(uri: Uri, tree: Boolean, language: String): Pair<Manga, ChapterItem> {
        val resolver = context.contentResolver
        // Некоторые провайдеры выдают только временное разрешение. Книга всё равно копируется полностью.
        try {
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: SecurityException) {
            // Разрешение ACTION_OPEN_DOCUMENT действует до завершения импорта.
        }
        val doc = requireNotNull(if (tree) DocumentFile.fromTreeUri(context, uri)
            else DocumentFile.fromSingleUri(context, uri)) { "Файл недоступен" }
        val label = doc.name ?: uri.lastPathSegment.orEmpty()
        val title = (if (tree) label else label.substringBeforeLast('.')).ifBlank { "Без названия" }
        val id = UUID.randomUUID().toString()
        val chapter = Chapter("1", id, LOCAL, 1.0, language, title)
        val cbz = directory.chapterPath(chapter, "cbz")
        val folder = requireNotNull(cbz.parentFile)
        check(folder.mkdirs()) { "Не удалось создать папку книги" }
        val tmp = File(folder, "import.part")
        try {
            val file = if (tree) {
                val pages = doc.listFiles().filter { it.isFile && isImage(it.name.orEmpty()) }
                    .sortedWith { a, b -> pageOrder.compare(a.name.orEmpty(), b.name.orEmpty()) }
                Cbz.write(cbz, pages.size) { index, target ->
                    kotlin.coroutines.coroutineContext.ensureActive()
                    requireNotNull(resolver.openInputStream(pages[index].uri)).use { input ->
                        target.outputStream().use { input.copyTo(it, 64 * 1024) }
                    }
                }
                cbz
            } else {
                val format = requireNotNull(resolver.openInputStream(uri)).use { copyBook(it, tmp) }
                directory.chapterPath(chapter, format.extension).also { tmp.commitTo(it) }
            }
            val pages = storedPages(file)
            extractPage(file, pages, 0, tmp)
            val cover = coverFile(chapter)
            makeCover(tmp, cover)
            val manga = Manga(id, LOCAL, title, cover = Uri.fromFile(cover).toString())
            return manga to ChapterItem(chapter, downloaded = true, count = pages.size)
        } catch (error: Throwable) {
            // В каталоге с только что созданным UUID нет пользовательских документов.
            folder.listFiles()?.forEach { it.delete() }
            folder.delete()
            throw error
        } finally {
            tmp.delete()
        }
    }
}
