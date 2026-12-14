# Локальное хранилище Koma

Все API находятся в `app.koma.reader.storage`. Индексы страниц с нуля. Методы с диском или сетью приостанавливающие и сами переключают контекст.

```kotlin
// Application реализует StorageHost, инициализирует в onCreate
interface StorageHost { val storage: Storage }
class Storage(context: Context) {
    val dao: KomaDao
    val local: LocalSource // MangaSource, id "local"
    lateinit var source: (String) -> MangaSource
    lateinit var download: suspend (Page, File) -> Unit
    lateinit var translator: MangaTranslator
    var profile: () -> String = { "fast" }
    var charging: () -> Boolean = { false }

    suspend fun importLocal(uri: Uri, tree: Boolean = false, language: String = "en"): Manga
    suspend fun exportBackup(uri: Uri)
    suspend fun importBackup(uri: Uri): Int
    suspend fun clearCache()
    suspend fun cacheBytes(): Long
    suspend fun chapterBytes(): Long
    suspend fun merge(manga: Manga, chapters: List<Chapter>) // сохраняет детали и главы, сохраняя статусы
    suspend fun progress(chapter: Chapter, page: Int, count: Int) // после merge()
    suspend fun pages(chapter: Chapter): List<Page> // локальные и удалённые
    suspend fun pageFile(chapter: Chapter, pages: List<Page>, page: Int): File // для Coil, без получения всего CBZ
    suspend fun translate(chapter: Chapter, page: Int, file: File, language: String): TranslatedPage
    suspend fun delete(chapter: Chapter) // удалить скачанное
    suspend fun enqueue(chapter: Chapter, translate: Boolean = false, now: Boolean = false)
    suspend fun now(task: DownloadTask)
    suspend fun pause(task: DownloadTask)
    suspend fun cancel(task: DownloadTask)
    fun schedule(hours: Int, wifiOnly: Boolean)
    fun checkNow()
    suspend fun chargingChanged()
}

data class LibraryItem(val manga: Manga, val key: String = manga.key,
    val inLibrary: Boolean = false, val follow: Boolean = false, val autoRu: Boolean = false,
    val autoDownload: Boolean = false, val status: String = "CURRENT",
    val chapterKey: String = "", val page: Int = 0, val count: Int = 0, val lastRead: Long = 0,
    val unread: Int = 0, val downloaded: Int = 0, val error: String? = null)
data class ChapterItem(val chapter: Chapter, val key: String, val mangaKey: String,
    val downloaded: Boolean, val page: Int, val count: Int, val read: Boolean,
    val fresh: Boolean, val added: Long)
data class DownloadTask(val chapter: Chapter, val translate: Boolean, val key: String,
    val progress: Float, val state: String, val error: String?)
// state = QUEUED / DOWNLOADING / TRANSLATING / PAUSED / ERROR. По завершении исчезает.
data class Feed(val key:String, val payload:String, val updated:Long = System.currentTimeMillis()) {
    fun expired(ttlMillis:Long): Boolean
}
data class TrackerBinding(val mangaKey:String, val tracker:String, val payload:String)
data class PendingSync(val mangaKey:String, val tracker:String, val payload:String)

interface KomaDao {
    fun library(): Flow<List<LibraryItem>> // только inLibrary
    fun all(): Flow<List<LibraryItem>> // с историей и скачанными вне полки
    fun observe(key: String): Flow<LibraryItem?>
    suspend fun item(key: String): LibraryItem?
    suspend fun save(item: LibraryItem) // меняет флаги и статус
    fun chapters(key: String): Flow<List<ChapterItem>> // key = manga.key, по убыванию
    suspend fun chapter(key: String): ChapterItem?
    fun updates(): Flow<List<ChapterItem>> // по убыванию времени добавления
    fun lastCheck(): Flow<Long?> // unix ms
    fun tasks(): Flow<List<DownloadTask>>
    fun translationFlow(chapterKey: String, page: Int): Flow<TranslatedPage?>
    suspend fun feed(key: String): Feed?
    suspend fun cache(feed: Feed)
    suspend fun bind(binding: TrackerBinding)
    suspend fun bindAndQueue(binding: TrackerBinding)
    suspend fun bindings(key: String): List<TrackerBinding>
    suspend fun allBindings(): List<TrackerBinding>
    suspend fun unbind(key: String, tracker: String)
    suspend fun queue(item: PendingSync)
    suspend fun pending(): List<PendingSync>
    suspend fun pending(key: String, tracker: String): PendingSync?
    suspend fun clearPending(key: String, tracker: String, payload: String)
    suspend fun clearTracker(tracker: String)
}
```

Перед открытием каталога можно показать ранее сохранённые главы через dao.chapters. При получении новых данных из сети нужен вызов storage.merge. Для сохранения флагов подойдёт dao.save(item.copy(...)). Для проверки обновлений можно наблюдать WorkManager.getWorkInfosForUniqueWorkFlow(CHECK_NOW) и dao.lastCheck(). Уведомления на Android 13+ требуют разрешения POST_NOTIFICATIONS в UI.

## Поведение и проверки

* Новая глава должна превышать последний известный номер на том же языке. Повторная индексация с новыми ID и публикация старых выпусков не создают уведомлений. Ненумерованные главы с одинаковым номером не поднимут бейдж.
* Загрузка CBZ и предперевод — последовательные задания WorkManager. Только второе зависит от зарядки. При смене этой настройки вызывается `chargingChanged()`, ручной запуск сохраняет приоритет. Для предперевода извлекается одна временная страница, которая затем удаляется.
* Бэкап JSON хранит полку, настройки книг и позиции. Файлы книг и кэш перевода в него не входят. Импорт на новое устройство не выставляет флаг скачивания. На том же устройстве сохраняются скачанные главы и более свежая история чтения.
* `StorageTest` проверяет создание, атомарную замену и чтение CBZ, копирование потоков CBZ и PDF, формирование путей, JSON-бэкап, кодирование перевода для Room и фильтр повторных публикаций. Проверка системного SAF, отрисовки PdfRenderer, уведомлений и планирования WorkManager требует Android.
