package app.koma.reader.sources

import app.koma.reader.storage.Cbz
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Explicit JVM integration check. This entry point never runs as part of offline unit tests. */
object LiveSources {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        val client = onlineClient("Koma/1.0 (source integration check)").build()
        try {
            val sources = Sources(client)
            if (args.isEmpty()) {
                println(sources.descriptors.joinToString("\n") { "${it.id} · ${it.name} · ${it.language}" })
                return@runBlocking
            }
            if (args.singleOrNull() == "--feeds") {
                println("latest ReManga: ${sources.source("remanga").getLatest().size}")
                println("trending: ${sources.trending().groupingBy { it.sourceId }.eachCount()}")
                println("popular: ${sources.popular().groupingBy { it.sourceId }.eachCount()}")
                return@runBlocking
            }
            require(args.size == 2 || args.size == 6) {
                "LiveSources <sourceId> <query> [<title> <chapter> <language> <file.cbz>]"
            }
            val source = sources.source(args[0])
            val results = source.search(args[1])
            println("hits: ${results.size}")
            if (args.size == 2) {
                results.forEach { println(it.title) }
                return@runBlocking
            }
            val out = File(args[5]).absoluteFile
            require(out.extension.equals("cbz", true) && !out.exists()) { "Нужен путь для нового CBZ" }
            val book = source.getDetails(results.single { it.title.equals(args[2], true) })
            val chapters = source.getChapters(book)
            val chapter = chapters.first { it.number == args[3].toDouble() && it.language == args[4] }
            val pages = source.getPages(chapter)
            println("${book.title}, ch=${chapter.number}, ${chapter.language}, pages=${pages.size}")
            Cbz.write(out, pages.size) { index, page -> sources.download(pages[index], page) }
            ZipFile(out).use { archive ->
                val entries = archive.entries().asSequence().toList()
                check(entries.size == pages.size && entries.all { it.method == ZipEntry.STORED })
                println("${out.name} bytes=${out.length()}, STORED=${entries.size}")
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }
}

