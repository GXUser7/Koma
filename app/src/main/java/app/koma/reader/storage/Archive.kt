package app.koma.reader.storage

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val MAX_PAGE_BYTES = 128L * 1024 * 1024
private val images = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "avif", "heif", "heic")

internal fun isImage(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in images &&
        name.split('/', '\\').none { it.startsWith(".") || it == "__MACOSX" }

/** Не используем имена из архива в путях файловой системы. */
internal val pageOrder = Comparator<String> { first, second ->
    val a = first.lowercase()
    val b = second.lowercase()
    var i = 0
    var j = 0
    while (i < a.length && j < b.length) {
        if (a[i] in '0'..'9' && b[j] in '0'..'9') {
            val ai = i
            val bj = j
            while (i < a.length && a[i] in '0'..'9') i++
            while (j < b.length && b[j] in '0'..'9') j++
            val n = a.substring(ai, i).trimStart('0')
            val m = b.substring(bj, j).trimStart('0')
            if (n.length != m.length) return@Comparator n.length - m.length
            if (n != m) return@Comparator n.compareTo(m)
        } else {
            if (a[i] != b[j]) return@Comparator a[i] - b[j]
            i++
            j++
        }
    }
    compareValues(a.length - i, b.length - j).takeIf { it != 0 } ?: first.compareTo(second)
}

internal fun File.commitTo(target: File) {
    Files.move(toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

private fun InputStream.copyPageTo(output: OutputStream): Long {
    val bytes = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = read(bytes)
        if (n == -1) break
        total += n
        require(total <= MAX_PAGE_BYTES) { "Страница больше 128 МБ" }
        output.write(bytes, 0, n)
    }
    require(total > 0) { "Пустая страница" }
    return total
}

internal object Cbz {
    fun names(file: File): List<String> = ZipFile(file).use { zip ->
        val pages = zip.entries().asSequence()
            .filter { !it.isDirectory && isImage(it.name) }
            .map { it.name }.sortedWith(pageOrder).toList()
        require(pages.isNotEmpty()) { "Архив без изображений" }
        require(pages.toSet().size == pages.size) { "В архиве повторяются имена страниц" }
        pages
    }

    fun extract(file: File, name: String, output: File) {
        ZipFile(file).use { zip ->
            val entry = requireNotNull(zip.getEntry(name)) { "Нет страницы $name" }
            require(entry.size in 1..MAX_PAGE_BYTES) { "Некорректный размер страницы" }
            val crc = CRC32()
            val size = CheckedInputStream(zip.getInputStream(entry), crc).use { input ->
                output.outputStream().use { input.copyPageTo(it) }
            }
            require(size == entry.size && crc.value == entry.crc) { "Повреждена страница $name" }
        }
    }

    // В каждый момент во временном файле лежит максимум одна страница.
    suspend fun write(target: File, count: Int, fetch: suspend (index: Int, file: File) -> Unit) {
        require(count > 0) { "В главе нет страниц" }
        val folder = requireNotNull(target.parentFile)
        folder.mkdirs()
        val archive = File.createTempFile("cbz", ".part", folder)
        val page = File.createTempFile("img", ".part", folder)
        try {
            ZipOutputStream(archive.outputStream().buffered(64 * 1024)).use { zip ->
                repeat(count) { index ->
                    page.delete()
                    fetch(index, page)
                    val extension = imageExtension(page)
                    val crc = CRC32()
                    val size = CheckedInputStream(page.inputStream(), crc).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (input.read(buffer) != -1) Unit
                        crc.value to page.length()
                    }
                    zip.putNextEntry(ZipEntry((index + 1).toString().padStart(6, '0') + "." + extension).apply {
                        method = ZipEntry.STORED
                        this.crc = size.first
                        this.size = size.second
                        compressedSize = size.second
                    })
                    page.inputStream().use { it.copyPageTo(zip) }
                    zip.closeEntry()
                }
            }
            archive.commitTo(target)
        } finally {
            page.delete()
            archive.delete()
        }
    }

    fun imageExtension(page: File): String {
        require(page.length() in 1..MAX_PAGE_BYTES) { "Некорректный размер изображения" }
        val header = page.inputStream().use { it.readNBytesCompat(16) }.toString(Charsets.ISO_8859_1)
        return when {
            header.startsWith("\u00ff\u00d8\u00ff") -> "jpg"
            header.startsWith("\u0089PNG\r\n\u001a\n") -> "png"
            header.startsWith("GIF8") -> "gif"
            header.startsWith("BM") -> "bmp"
            header.startsWith("RIFF") && header.startsWith("WEBP", 8) -> "webp"
            header.startsWith("ftypavi", 4) -> "avif"
            header.startsWith("ftyphei", 4) || header.startsWith("ftypmif", 4) -> "heic"
            else -> error("Источник вернул не изображение")
        }
    }
}

private fun InputStream.readNBytesCompat(count: Int): ByteArray {
    val buffer = ByteArray(count)
    var offset = 0
    while (offset < count) {
        val n = read(buffer, offset, count - offset)
        if (n < 0) break
        offset += n
    }
    return buffer.copyOf(offset)
}

internal enum class BookFormat(val extension: String) { CBZ("cbz"), PDF("pdf") }

/** Поставщики SAF могут не передать имя, расширение или точный MIME-тип. */
internal fun copyBook(input: InputStream, file: File): BookFormat {
    file.outputStream().use { input.copyTo(it, 64 * 1024) }
    val prefix = file.inputStream().use { it.readNBytesCompat(1024) }.toString(Charsets.ISO_8859_1)
    if ("%PDF-" in prefix && !prefix.startsWith("PK")) return BookFormat.PDF
    require(prefix.startsWith("PK")) { "Выбери CBZ, ZIP или PDF" }
    Cbz.names(file)
    return BookFormat.CBZ
}
