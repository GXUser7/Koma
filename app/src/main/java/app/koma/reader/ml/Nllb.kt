package app.koma.reader.ml

import ai.onnxruntime.OnnxTensor
import com.google.gson.stream.JsonReader
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.text.Normalizer

/** Tokenizer for the pinned Xenova NLLB vocabulary (SentencePiece BPE + metaspace). */
internal class NllbTokenizer(file: File) {
    private val pieces = ArrayList<String>(256_204)
    private val ids = HashMap<String, Int>(350_000)
    private val merges = MergeRanks()

    init {
        JsonReader(file.bufferedReader()).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() != "model") {
                    reader.skipValue()
                    continue
                }
                reader.beginObject()
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "vocab" -> {
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val piece = reader.nextName()
                                val id = reader.nextInt()
                                check(id == pieces.size)
                                pieces.add(piece)
                                ids[piece] = id
                            }
                            reader.endObject()
                        }
                        "merges" -> {
                            reader.beginArray()
                            while (reader.hasNext()) {
                                val rule = reader.nextString()
                                merges.add(ids.getValue(rule.substringBefore(' ')), ids.getValue(rule.substringAfter(' ')))
                            }
                            reader.endArray()
                        }
                        else -> reader.skipValue()
                    }
                }
                reader.endObject()
            }
            reader.endObject()
        }
        check(pieces.size == 256_204)
    }

    // 514,098 BPE pairs in 8 MiB. Store two 18-bit token IDs and a 20-bit priority per slot.
    private class MergeRanks {
        private val table = LongArray(1 shl 20)
        private val mask = table.lastIndex
        private var rank = 0

        private fun slot(pair: Long): Int {
            var index = ((pair * -7046029254386353131L) ushr 44).toInt()
            while (table[index] != 0L && table[index] ushr 20 != pair) index = (index + 1) and mask
            return index
        }

        fun add(a: Int, b: Int) {
            val key = (a.toLong() shl 18) or b.toLong()
            table[slot(key)] = (key shl 20) or (++rank).toLong()
        }

        fun get(a: Int, b: Int): Int =
            table[slot((a.toLong() shl 18) or b.toLong())].toInt() and mask
    }

    fun encode(text: String): List<Int> {
        val result = mutableListOf<Int>()
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
        for (word in normalized.split(Regex("\\s+"))) {
            val symbols = mutableListOf<Int>()
            symbols.add(ids.getValue("▁"))
            var index = 0
            while (index < word.length) {
                val next = index + Character.charCount(word.codePointAt(index))
                symbols.add(ids[word.substring(index, next)] ?: 3)
                index = next
            }
            while (symbols.size > 1) {
                var best = Int.MAX_VALUE
                var at = -1
                for (i in 0 until symbols.lastIndex) {
                    val rank = merges.get(symbols[i], symbols[i + 1])
                    if (rank in 1 until best) {
                        best = rank
                        at = i
                    }
                }
                if (at < 0) break
                symbols[at] = ids.getValue(pieces[symbols[at]] + pieces[symbols.removeAt(at + 1)])
            }
            result.addAll(symbols)
        }
        return result
    }

    fun language(code: String): Long = ids.getValue(when (code) {
        "ja" -> "jpn_Jpan"
        "zh" -> "zho_Hans"
        "ko" -> "kor_Hang"
        "en" -> "eng_Latn"
        "ru" -> "rus_Cyrl"
        else -> error("Язык $code не поддерживается в NLLB")
    }).toLong()

    fun decode(tokens: List<Int>): String = tokens
        .filter { it in 4 until 256_001 && it < pieces.size }
        .joinToString("") { pieces[it] }
        .replace('▁', ' ')
        .trim()
}

internal object Nllb {
    private data class Encoded(val owner: Int, val length: Int, val hidden: FloatArray)

    suspend fun translate(page: TranslatedPage, folder: File): List<SpeechBubble> {
        val tokenizer = NllbTokenizer(File(folder, "tokenizer.json"))
        val source = tokenizer.language(page.language)
        val prefix = longArrayOf(2, tokenizer.language("ru"))
        val encoded = mutableListOf<Encoded>()
        // The encoder and decoder each hold an embedding matrix. Never open both together.
        Onnx.open(File(folder, "encoder_model_quantized.onnx")).use { encoder ->
            for (line in page.bubbles) {
                for (chunk in tokenizer.encode(line.original).chunked(64)) {
                    currentCoroutineContext().ensureActive()
                    val ids = longArrayOf(source, *chunk.map { it.toLong() }.toLongArray(), 2)
                    Onnx.tokens(ids).use { tokens ->
                        Onnx.tokens(LongArray(ids.size) { 1 }).use { mask ->
                            encoder.run(mapOf("input_ids" to tokens, "attention_mask" to mask)).use { output ->
                                val data = (output[0] as OnnxTensor).floatBuffer
                                val hidden = FloatArray(data.remaining())
                                data.get(hidden)
                                encoded.add(Encoded(line.id, ids.size, hidden))
                            }
                        }
                    }
                }
            }
        }
        val lines = mutableMapOf<Int, MutableList<String>>()
        Onnx.open(File(folder, "decoder_model_quantized.onnx")).use { decoder ->
            val greedy = Onnx.Greedy(decoder, 256_204, 80)
            for ((owner, length, hidden) in encoded) {
                Onnx.tokens(LongArray(length) { 1 }).use { mask ->
                    Onnx.hidden(hidden, length).use { memory ->
                        val inputs = mapOf("encoder_hidden_states" to memory, "encoder_attention_mask" to mask)
                        val text = tokenizer.decode(greedy.decode(inputs, prefix, 2))
                        lines.getOrPut(owner) { mutableListOf() }.add(text.ifBlank { "…" })
                    }
                }
            }
        }
        return page.bubbles.map { it.copy(ru = lines.getValue(it.id).joinToString(" ").trim()) }
    }
}

