package app.koma.reader.trackers

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

val readingStatuses = linkedMapOf(
    "CURRENT" to "Читаю", "COMPLETED" to "Прочитано", "PAUSED" to "Отложено",
    "DROPPED" to "Брошено", "PLANNING" to "В планах"
)

@Serializable
data class Progress(val id: Int, val chapter: Int, val status: String, val score: Int? = null) {
    init {
        require(id > 0 && chapter >= 0 && status in readingStatuses)
        require(score == null || score in 0..10)
    }

    fun advance(completed: Int) = copy(
        chapter = maxOf(chapter, completed),
        status = if (status == "PLANNING" && completed > 0) "CURRENT" else status
    )

    fun anilist() = buildJsonObject {
        put("mediaId", id)
        put("progress", chapter)
        put("status", status)
        score?.let { put("scoreRaw", it * 10) }
    }

    fun shikimori(userId: Int) = buildJsonObject {
        putJsonObject("user_rate") {
            put("user_id", userId)
            put("target_id", id)
            put("target_type", "Manga")
            put("chapters", chapter)
            put("status", when (status) {
                "CURRENT" -> "watching"
                "PLANNING" -> "planned"
                "PAUSED" -> "on_hold"
                else -> status.lowercase()
            })
            score?.let { put("score", it) }
        }
    }
}

// One pending revision per title and provider. A late reply cannot acknowledge a newer edit.
internal suspend fun flushQueue(
    entries: List<app.koma.reader.storage.PendingSync>,
    send: suspend (String, Progress) -> Unit,
    acknowledge: suspend (String, String, String) -> Unit
): List<String> {
    val errors = mutableListOf<String>()
    for (entry in entries) {
        try {
            send(entry.tracker, Json.decodeFromString(entry.payload))
            acknowledge(entry.mangaKey, entry.tracker, entry.payload)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            errors += "${entry.tracker} · ${e.message}"
        }
    }
    return errors
}
