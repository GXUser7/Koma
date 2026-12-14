package app.koma.reader.trackers

import app.koma.reader.storage.PendingSync
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgressTest {
    @Test fun mapsEveryReadingStatusAndBothScoreScales() {
        val statuses = mapOf(
            "CURRENT" to "watching", "COMPLETED" to "completed", "PAUSED" to "on_hold",
            "DROPPED" to "dropped", "PLANNING" to "planned"
        )
        assertEquals(statuses.keys, readingStatuses.keys)
        for ((local, remote) in statuses) {
            val entry = Progress(43, 12, local, 8)
            assertEquals(Json.parseToJsonElement(
                """{"mediaId":43,"progress":12,"status":"$local","scoreRaw":80}"""
            ), entry.anilist())
            assertEquals(Json.parseToJsonElement(
                """{"user_rate":{"user_id":18,"target_id":43,"target_type":"Manga",
                    "chapters":12,"status":"$remote","score":8}}"""
            ), entry.shikimori(18))
        }
    }

    @Test fun missingScoreIsDifferentFromAnExplicitZero() {
        val unrated = Progress(43, 0, "PLANNING")
        assertFalse("scoreRaw" in unrated.anilist())
        assertFalse("score" in unrated.shikimori(18).getValue("user_rate").jsonObject)
        for (score in listOf(0, 10)) {
            val rated = unrated.copy(score = score)
            assertEquals(JsonPrimitive(score * 10), rated.anilist()["scoreRaw"])
            assertEquals(JsonPrimitive(score), rated.shikimori(18).getValue("user_rate").jsonObject["score"])
        }
        for (score in listOf(-1, 11)) {
            assertThrows(IllegalArgumentException::class.java) { unrated.copy(score = score) }
        }
    }

    @Test fun rereadingDoesNotUndoProgressOrCompletion() {
        val planned = Progress(43, 0, "PLANNING", 6)
        assertEquals(planned, planned.advance(0))
        val current = planned.advance(5)
        assertEquals(Progress(43, 5, "CURRENT", 6), current)
        assertEquals(current, current.advance(1))
        val completed = current.copy(status = "COMPLETED")
        assertEquals(completed, completed.advance(2))
    }

    private fun pending(tracker: String, chapter: Int) =
        PendingSync("mangadex:book", tracker, Json.encodeToString(Progress(43, chapter, "CURRENT")))

    @Test fun networkFailureRetainsOnlyTheFailedEntryForRetry() = runBlocking {
        val first = pending("ANILIST", 5)
        val second = pending("SHIKIMORI", 5)
        val queue = mutableListOf(first, second)
        val sent = mutableListOf<String>()
        suspend fun acknowledge(key: String, tracker: String, payload: String) {
            queue.remove(PendingSync(key, tracker, payload))
        }
        val errors = flushQueue(queue.toList(), { tracker, progress ->
            assertEquals(5, progress.chapter)
            sent += tracker
            if (tracker == first.tracker) throw IOException("offline")
        }, ::acknowledge)
        assertEquals(listOf(first.tracker, second.tracker), sent)
        assertEquals(listOf(first), queue)
        assertEquals(listOf("ANILIST · offline"), errors)
        val retry = flushQueue(queue.toList(), { tracker, _ -> sent += tracker }, ::acknowledge)
        assertTrue(retry.isEmpty())
        assertTrue(queue.isEmpty())
        assertEquals(listOf(first.tracker, second.tracker, first.tracker), sent)
    }

    @Test fun lateResponseCarriesOnlyTheRevisionThatWasSent() = runBlocking {
        val old = pending("ANILIST", 5)
        val newer = pending("ANILIST", 6)
        var head: PendingSync? = old
        val errors = flushQueue(listOf(old), { _, progress ->
            assertEquals(5, progress.chapter)
            head = newer
        }, { key, tracker, payload ->
            // Как DELETE в KomaDao.clearPending, сравниваем ключ, трекер и сохранённую версию.
            val acknowledged = PendingSync(key, tracker, payload)
            assertEquals(old, acknowledged)
            if (head == acknowledged) head = null
        })
        assertTrue(errors.isEmpty())
        assertEquals(newer, head)
    }

    @Test fun cancellationIsPropagatedWithoutAcknowledging() {
        val entry = pending("SHIKIMORI", 5)
        assertThrows(CancellationException::class.java) {
            runBlocking {
                flushQueue(listOf(entry), { _, _ -> throw CancellationException() },
                    { _, _, _ -> throw AssertionError("Cancelled request was acknowledged") })
            }
        }
    }
}
