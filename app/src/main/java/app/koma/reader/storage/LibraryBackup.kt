package app.koma.reader.storage

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.InputStream
import java.io.OutputStream

/**
 * Снимок полки и истории. Не включает токены, параметры авторизации,
 * загруженные главы, исходные документы и тяжёлые записи кэша перевода.
 */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
internal data class LibraryBackup(
    val version: Int = 1,
    val items: List<LibraryItem>,
    val chapters: List<ChapterItem>
) {
    fun write(output: OutputStream) {
        val data = copy(items = items.map { it.portable() },
            chapters = chapters.map { it.copy(downloaded = false) })
        storageJson.encodeToStream(data, output)
    }

    companion object {
        fun read(input: InputStream): LibraryBackup {
            val data = storageJson.decodeFromStream<LibraryBackup>(input)
            require(data.version == 1) { "Эта версия резервной копии не поддерживается" }
            val keys = data.items.map { it.key }.toSet()
            require(keys.size == data.items.size &&
                data.items.all { it.key == it.manga.key && it.page >= 0 && it.count >= 0 } &&
                data.chapters.all {
                    it.key == it.chapter.key && it.mangaKey in keys &&
                        it.mangaKey == "${it.chapter.sourceId}:${it.chapter.mangaId}" &&
                        it.page >= 0 && it.count >= 0 && it.number == it.chapter.number
                }) { "Резервная копия повреждена" }
            return data
        }
    }
}

private fun LibraryItem.portable(): LibraryItem {
    val safeCover = manga.cover.takeIf { it.startsWith("https://") || it.startsWith("http://") }.orEmpty()
    return copy(manga = manga.copy(cover = safeCover), downloaded = 0, inLibrary = true, error = null)
}

internal fun LibraryItem.restored(local: LibraryItem?): LibraryItem {
    if (local == null) return portable()
    if (local.lastRead > lastRead) return local.copy(inLibrary = true)
    return portable().copy(manga = local.manga, downloaded = local.downloaded)
}

internal fun ChapterItem.restored(local: ChapterItem?, preferLocal: Boolean): ChapterItem {
    if (local == null) return copy(downloaded = false)
    if (preferLocal) return local
    return copy(chapter = local.chapter, downloaded = local.downloaded, read = read || local.read)
}
