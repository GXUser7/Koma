package app.koma.reader.storage

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val MAX_PAGE_BYTES = 128L * 1024 * 1024
private const val IN_MEMORY_PAGE_LIMIT = 8 * 1024 * 1024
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

    // Bounded-window parallel download: at most [concurrency] .part files exist on disk at once,
    // streamed into the STORED CBZ strictly in page order 0 .. count - 1.
    suspend fun write(
        target: File,
        count: Int,
        concurrency: Int = 4,
        fetch: suspend (index: Int, file: File) -> Unit
    ) = withContext(Dispatchers.IO) {
        require(count > 0) { "В главе нет страниц" }
        require(concurrency > 0) { "Некорректный параллелизм" }
        val folder = requireNotNull(target.parentFile)
        folder.mkdirs()
        val archive = File.createTempFile("cbz", ".part", folder)
        val window = minOf(concurrency, count)
        val trackedParts = ConcurrentHashMap.newKeySet<File>()
        try {
            ZipOutputStream(archive.outputStream().buffered(64 * 1024)).use { zip ->
                coroutineScope {
                    val permits = Semaphore(window)
                    val channel = Channel<Deferred<File>>(window)
                    launch {
                        for (index in 0 until count) {
                            permits.acquire()
                            currentCoroutineContext().ensureActive()
                            val slot = async {
                                currentCoroutineContext().ensureActive()
                                val part = File.createTempFile("img", ".part", folder)
                                trackedParts.add(part)
                                try {
                                    fetch(index, part)
                                    currentCoroutineContext().ensureActive()
                                    part
                                } catch (t: Throwable) {
                                    part.delete()
                                    trackedParts.remove(part)
                                    throw t
                                }
                            }
                            channel.send(slot)
                        }
                        channel.close()
                    }

                    for (index in 0 until count) {
                        val slot = channel.receive()
                        val page = slot.await()
                        try {
                            writeZipEntry(zip, index, page)
                        } finally {
                            page.delete()
                            trackedParts.remove(page)
                        }
                        permits.release()
                    }
                }
            }
            archive.commitTo(target)
        } finally {
            trackedParts.forEach { it.delete() }
            trackedParts.clear()
            archive.delete()
        }
    }

    private fun writeZipEntry(zip: ZipOutputStream, index: Int, page: File) {
        val fileLength = page.length()
        require(fileLength in 1..MAX_PAGE_BYTES) { "Некорректный размер изображения" }
        if (fileLength <= IN_MEMORY_PAGE_LIMIT) {
            val bytes = page.readBytes()
            require(bytes.size.toLong() == fileLength && bytes.isNotEmpty()) { "Некорректный размер изображения" }
            val extension = imageExtension(bytes)
            val crc = CRC32().apply { update(bytes) }.value
            zip.putNextEntry(ZipEntry((index + 1).toString().padStart(6, '0') + "." + extension).apply {
                method = ZipEntry.STORED
                this.crc = crc
                this.size = bytes.size.toLong()
                compressedSize = bytes.size.toLong()
            })
            zip.write(bytes)
            zip.closeEntry()
        } else {
            val extension = imageExtension(page)
            val crc = CRC32()
            val countedSize = CheckedInputStream(page.inputStream(), crc).use { input ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n == -1) break
                    total += n
                    require(total <= MAX_PAGE_BYTES) { "Страница больше 128 МБ" }
                }
                require(total > 0) { "Пустая страница" }
                total
            }
            zip.putNextEntry(ZipEntry((index + 1).toString().padStart(6, '0') + "." + extension).apply {
                method = ZipEntry.STORED
                this.crc = crc.value
                this.size = countedSize
                compressedSize = countedSize
            })
            page.inputStream().use { it.copyPageTo(zip) }
            zip.closeEntry()
        }
    }

    internal fun imageExtension(bytes: ByteArray): String {
        val header = String(bytes, 0, minOf(bytes.size, 16), Charsets.ISO_8859_1)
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

    fun imageExtension(page: File): String {
        require(page.length() in 1..MAX_PAGE_BYTES) { "Некорректный размер изображения" }
        val header = page.inputStream().use { it.readNBytesCompat(16) }
        return imageExtension(header)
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
