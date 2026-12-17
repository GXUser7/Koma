package app.koma.reader.sources

import app.koma.reader.core.Manga
import okhttp3.Response
import org.json.JSONException
import org.json.JSONObject
import java.util.LinkedHashMap

/** Extra public fields omitted by Kotatsu's Manga model. Reuse the catalog response, never fetch it twice. */
internal class ReMangaMetadata {
    private data class Info(
        val year: Int?,
        val aliases: List<String>,
        val author: String,
        val votes: Int?,
        val secondaryName: String?
    )
    private val data = object : LinkedHashMap<String, Info>(128, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Info>?) = size > 128
    }

    fun read(response: Response) {
        val path = response.request.url.pathSegments.filter(String::isNotBlank)
        if (path.take(2) != listOf("api", "v2")) return
        val catalog = path.getOrNull(2) == "search"
        val details = path.size == 4 && path[2] == "titles" && path[3] != "chapters"
        if (!catalog && !details) return
        try {
            val json = JSONObject(response.peekBody(512L * 1024).string())
            val entries = if (catalog) json.optJSONArray("results").objects() else listOf(json)
            for (entry in entries) {
                val slug = entry.string("dir") ?: continue
                val votes = entry.optInt("total_votes", -1).takeIf { it >= 0 }
                    ?: entry.optInt("count_rating", -1).takeIf { it >= 0 }
                val info = Info(
                    year = entry.optInt("issue_year").takeIf { it > 0 },
                    aliases = entry.string("another_name")?.split(" / ").orEmpty(),
                    author = entry.optJSONArray("creators").objects().filter { it.optInt("type") == 4 }
                        .mapNotNull { it.string("name") }.joinToString(),
                    votes = votes,
                    secondaryName = entry.string("secondary_name")
                )
                synchronized(data) { data["/manga/$slug"] = info }
            }
        } catch (_: JSONException) {
            // An oversized or non-JSON response is handled by the source parser itself.
        }
    }

    fun enrich(manga: Manga): Manga {
        val info = synchronized(data) { data[manga.extra] } ?: return manga
        return manga.copy(
            year = info.year ?: manga.year,
            aliases = (manga.aliases + listOfNotNull(info.secondaryName) + info.aliases)
                .map(String::trim).filter(String::isNotBlank).distinct() - manga.title,
            author = info.author.ifEmpty { manga.author },
            ratingVotes = info.votes ?: manga.ratingVotes,
            languages = manga.languages.ifEmpty { listOf("ru") }
        )
    }
}

