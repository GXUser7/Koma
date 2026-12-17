package app.koma.reader.storage

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.koma.reader.core.Chapter
import app.koma.reader.core.Manga
import app.koma.reader.ml.TranslatedPage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal val storageJson = Json { ignoreUnknownKeys = true }

/** Источники иногда перевыпускают весь архив с новыми ID. Сравниваем
 * номера внутри языка и не принимаем старые переводы за новый выпуск. */
internal class ReleaseIndex(previous: List<Chapter>) {
    private val latest = previous.groupBy { it.language }.mapValues { (_, items) -> items.maxOf { it.number } }
    private val highest = latest.values.maxOrNull()

    fun isNew(chapter: Chapter): Boolean {
        val threshold = latest[chapter.language] ?: highest ?: return false
        return chapter.number > threshold
    }
}

class StorageConverters {
    @TypeConverter fun toManga(json: String): Manga = storageJson.decodeFromString(json)
    @TypeConverter fun fromManga(manga: Manga) = storageJson.encodeToString(manga)
    @TypeConverter fun toChapter(json: String): Chapter = storageJson.decodeFromString(json)
    @TypeConverter fun fromChapter(chapter: Chapter) = storageJson.encodeToString(chapter)
    @TypeConverter fun toPage(json: String): TranslatedPage = storageJson.decodeFromString(json)
    @TypeConverter fun fromPage(page: TranslatedPage) = storageJson.encodeToString(page)
}

@Serializable
@Entity(tableName = "library")
data class LibraryItem(
    val manga: Manga,
    @PrimaryKey val key: String = manga.key,
    val inLibrary: Boolean = false,
    val follow: Boolean = false,
    val autoRu: Boolean = false,
    val autoDownload: Boolean = false,
    val status: String = "CURRENT",
    val chapterKey: String = "",
    val page: Int = 0,
    val count: Int = 0,
    val lastRead: Long = 0,
    val unread: Int = 0,
    val downloaded: Int = 0,
    val error: String? = null,
    val initialized: Boolean = false
)

@Serializable
@Entity(tableName = "chapters", indices = [Index("mangaKey"), Index("added")])
data class ChapterItem(
    val chapter: Chapter,
    @PrimaryKey val key: String = chapter.key,
    val mangaKey: String = "${chapter.sourceId}:${chapter.mangaId}",
    val downloaded: Boolean = false,
    val page: Int = 0,
    val count: Int = 0,
    val read: Boolean = false,
    val fresh: Boolean = false,
    val added: Long = 0,
    val number: Double = chapter.number
)

@Entity(tableName = "download_queue")
data class DownloadTask(
    val chapter: Chapter,
    val translate: Boolean,
    @PrimaryKey val key: String = chapter.key,
    val progress: Float = 0f,
    val state: String = "QUEUED",
    val error: String? = null,
    val request: String = "",
    val immediate: Boolean = false,
    val created: Long = System.currentTimeMillis()
)

@Entity(tableName = "feeds")
data class Feed(
    @PrimaryKey val key: String,
    val payload: String,
    val updated: Long = System.currentTimeMillis()
) {
    fun expired(ttlMillis: Long) = System.currentTimeMillis() - updated !in 0 until ttlMillis
}

@Entity(tableName = "tracker_bindings", primaryKeys = ["mangaKey", "tracker"])
data class TrackerBinding(val mangaKey: String, val tracker: String, val payload: String)

@Entity(tableName = "sync_queue", primaryKeys = ["mangaKey", "tracker"])
data class PendingSync(val mangaKey: String, val tracker: String, val payload: String)

@Entity(tableName = "translations", primaryKeys = ["chapterKey", "page"])
data class TranslatedPageEntity(val chapterKey: String, val page: Int, val data: TranslatedPage)

@Entity(tableName = "glossary_entries", primaryKeys = ["mangaKey", "source"])
data class GlossaryEntry(
    val mangaKey: String,
    val source: String,
    val target: String,
    val note: String = ""
)

@Dao
abstract class KomaDao {
    @Query("SELECT * FROM library WHERE inLibrary ORDER BY lastRead DESC, rowid DESC")
    abstract fun library(): Flow<List<LibraryItem>>

    @Query("SELECT * FROM library ORDER BY lastRead DESC, rowid DESC")
    abstract fun all(): Flow<List<LibraryItem>>

    @Query("SELECT * FROM library WHERE `key` = :key")
    abstract fun observe(key: String): Flow<LibraryItem?>

    @Query("SELECT * FROM library WHERE `key` = :key")
    abstract suspend fun item(key: String): LibraryItem?

    @Query("SELECT * FROM library WHERE inLibrary ORDER BY lastRead DESC, rowid DESC")
    abstract suspend fun shelf(): List<LibraryItem>

    @Query("SELECT * FROM library WHERE follow = 1 AND status != 'COMPLETED'")
    abstract suspend fun followed(): List<LibraryItem>

    @Query("UPDATE library SET error = :message WHERE `key` = :key")
    abstract suspend fun failure(key: String, message: String?)

    @Upsert
    abstract suspend fun putItem(item: LibraryItem)

    // UI может держать копию, полученную до последнего чтения/окончания загрузки.
    @Transaction
    open suspend fun save(item: LibraryItem) {
        val current = this.item(item.key) ?: item
        putItem(current.copy(inLibrary = item.inLibrary, follow = item.follow, autoRu = item.autoRu,
            autoDownload = item.autoDownload, status = item.status))
    }

    @Query("SELECT * FROM chapters WHERE mangaKey = :key ORDER BY number DESC, rowid DESC")
    abstract fun chapters(key: String): Flow<List<ChapterItem>>

    @Query("SELECT * FROM chapters WHERE mangaKey = :key ORDER BY number DESC, rowid DESC")
    abstract suspend fun chapterList(key: String): List<ChapterItem>

    @Query("SELECT * FROM chapters WHERE `key` = :key")
    abstract suspend fun chapter(key: String): ChapterItem?

    @Query("SELECT * FROM chapters WHERE added > 0 ORDER BY added DESC, number DESC")
    abstract fun updates(): Flow<List<ChapterItem>>

    @Query("SELECT updated FROM feeds WHERE `key` = 'last-chapter-check'")
    abstract fun lastCheck(): Flow<Long?>

    @Upsert
    abstract suspend fun putChapters(entries: List<ChapterItem>)

    @Upsert
    abstract suspend fun putChapter(entry: ChapterItem)

    @Query("DELETE FROM chapters WHERE `key` = :key")
    abstract suspend fun removeChapter(key: String)

    @Query("DELETE FROM library WHERE `key` = :key")
    abstract suspend fun removeItem(key: String)

    @Query("""
        UPDATE library SET
            unread = (SELECT COUNT(*) FROM chapters WHERE mangaKey = :key AND fresh = 1),
            downloaded = (SELECT COUNT(*) FROM chapters WHERE mangaKey = :key AND downloaded = 1)
        WHERE `key` = :key
    """)
    abstract suspend fun recount(key: String)

    @Query("SELECT * FROM download_queue ORDER BY created")
    abstract fun tasks(): Flow<List<DownloadTask>>

    @Query("SELECT * FROM download_queue ORDER BY created")
    abstract suspend fun taskList(): List<DownloadTask>

    @Query("SELECT * FROM download_queue WHERE `key` = :key")
    abstract suspend fun task(key: String): DownloadTask?

    @Upsert
    abstract suspend fun putTask(task: DownloadTask)

    @Query("UPDATE download_queue SET state=:state, progress=:progress, error=:error WHERE `key`=:key AND request=:request AND state != 'PAUSED'")
    abstract suspend fun advance(key: String, request: String, state: String, progress: Float, error: String?): Int

    @Query("UPDATE download_queue SET state = CASE WHEN state = 'TRANSLATING' THEN 'PAUSED' ELSE 'QUEUED' END, error=NULL WHERE state IN ('DOWNLOADING', 'TRANSLATING')")
    abstract suspend fun resetActiveTasks(): Int

    @Query("UPDATE download_queue SET state='QUEUED', error=NULL WHERE `key`=:key AND request=:request AND state IN ('DOWNLOADING', 'TRANSLATING')")
    abstract suspend fun resetTaskIfActive(key: String, request: String): Int

    @Query("DELETE FROM download_queue WHERE `key`=:key AND request=:request")
    abstract suspend fun removeTask(key: String, request: String)

    @Query("SELECT * FROM translations WHERE chapterKey=:chapterKey AND page=:page")
    abstract fun observeTranslation(chapterKey: String, page: Int): Flow<TranslatedPageEntity?>

    fun translationFlow(chapterKey: String, page: Int): Flow<TranslatedPage?> =
        observeTranslation(chapterKey, page).map { it?.data }

    @Query("SELECT * FROM translations WHERE chapterKey=:chapterKey AND page=:page")
    abstract suspend fun translation(chapterKey: String, page: Int): TranslatedPageEntity?

    @Query("SELECT * FROM translations WHERE chapterKey=:chapterKey")
    abstract fun observeChapterTranslations(chapterKey: String): Flow<List<TranslatedPageEntity>>

    @Upsert
    abstract suspend fun putTranslation(entry: TranslatedPageEntity)

    @Query("DELETE FROM translations WHERE chapterKey=:chapterKey")
    abstract suspend fun removeTranslations(chapterKey: String)

    @Query("DELETE FROM translations WHERE chapterKey=:chapterKey AND page=:page")
    abstract suspend fun removeTranslation(chapterKey: String, page: Int)

    @Query("SELECT * FROM glossary_entries WHERE mangaKey=:mangaKey ORDER BY source")
    abstract fun observeGlossary(mangaKey: String): Flow<List<GlossaryEntry>>

    @Query("SELECT * FROM glossary_entries WHERE mangaKey=:mangaKey ORDER BY source")
    abstract suspend fun glossary(mangaKey: String): List<GlossaryEntry>

    @Upsert
    abstract suspend fun putGlossary(entry: GlossaryEntry)

    @Query("DELETE FROM glossary_entries WHERE mangaKey=:mangaKey AND source=:source")
    abstract suspend fun removeGlossary(mangaKey: String, source: String)

    @Query("SELECT * FROM feeds WHERE `key` = :key")
    abstract suspend fun feed(key: String): Feed?

    @Upsert
    abstract suspend fun cache(feed: Feed)

    @Query("DELETE FROM feeds WHERE `key` != 'last-chapter-check'")
    abstract suspend fun clearFeeds()

    @Upsert
    abstract suspend fun bind(binding: TrackerBinding)

    @Transaction
    open suspend fun bindAndQueue(binding: TrackerBinding) {
        bind(binding)
        queue(PendingSync(binding.mangaKey, binding.tracker, binding.payload))
    }

    @Query("SELECT * FROM tracker_bindings WHERE mangaKey=:key")
    abstract suspend fun bindings(key: String): List<TrackerBinding>

    @Query("SELECT * FROM tracker_bindings")
    abstract suspend fun allBindings(): List<TrackerBinding>

    @Query("DELETE FROM tracker_bindings WHERE mangaKey=:key AND tracker=:tracker")
    abstract suspend fun removeBinding(key: String, tracker: String)

    @Query("DELETE FROM sync_queue WHERE mangaKey=:key AND tracker=:tracker")
    abstract suspend fun removePending(key: String, tracker: String)

    @Transaction
    open suspend fun unbind(key: String, tracker: String) {
        removePending(key, tracker)
        removeBinding(key, tracker)
    }

    @Upsert
    abstract suspend fun queue(item: PendingSync)

    @Query("SELECT * FROM sync_queue ORDER BY rowid")
    abstract suspend fun pending(): List<PendingSync>

    @Query("SELECT * FROM sync_queue WHERE mangaKey=:key AND tracker=:tracker")
    abstract suspend fun pending(key: String, tracker: String): PendingSync?

    @Query("DELETE FROM sync_queue WHERE mangaKey=:key AND tracker=:tracker AND payload=:payload")
    abstract suspend fun clearPending(key: String, tracker: String, payload: String)

    @Query("DELETE FROM sync_queue WHERE tracker=:tracker")
    abstract suspend fun clearPendingTracker(tracker: String)

    @Query("DELETE FROM tracker_bindings WHERE tracker=:tracker")
    abstract suspend fun clearBindings(tracker: String)

    @Transaction
    open suspend fun clearTracker(tracker: String) {
        clearPendingTracker(tracker)
        clearBindings(tracker)
    }
}

@Database(
    entities = [LibraryItem::class, ChapterItem::class, Feed::class, TranslatedPageEntity::class,
        DownloadTask::class, TrackerBinding::class, PendingSync::class, GlossaryEntry::class],
    version = 2,
    exportSchema = true
)
@TypeConverters(StorageConverters::class)
abstract class KomaDatabase : RoomDatabase() {
    abstract fun dao(): KomaDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `glossary_entries` (" +
                        "`mangaKey` TEXT NOT NULL, " +
                        "`source` TEXT NOT NULL, " +
                        "`target` TEXT NOT NULL, " +
                        "`note` TEXT NOT NULL, " +
                        "PRIMARY KEY(`mangaKey`, `source`))"
                )
            }
        }
    }
}
