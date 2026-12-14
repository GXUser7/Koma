package app.koma.reader.ml

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

@Serializable
internal data class Translation(val id: Int, val ru: String)

@Serializable
private data class SourceText(val id: Int, val src: String)

internal data class PromptPlan(
    val prefix: String,
    val dynamic: String,
    val grammar: String,
    val jsonSchema: String,
    val sampling: SamplingConfig
)

internal object Batch {
    private val json = Json { ignoreUnknownKeys = true }

    // Exact fullwidth (U+FF5C) and SentencePiece metaspace (U+2581) control tokens for Hy-MT2/3.
    internal const val HY_BOS = "<\uFF5Chy_begin\u2581of\u2581sentence\uFF5C>"
    internal const val HY_SYS_END = "<\uFF5Chy_place\u2581holder\u2581no\u25813\uFF5C>"
    internal const val HY_USER = "<\uFF5Chy_User\uFF5C>"
    internal const val HY_ASSISTANT = "<\uFF5Chy_Assistant\uFF5C>"

    // PFML3 native prefix for PLaMo-3 Translate 2B.
    // CRITICAL: MUST NOT start with "<|plamo:bos|>" because bridge.cpp tokenizes prefix
    // with add_special=true, parse_special=true (adding <|plamo:bos|> would cause double BOS [1, 1]!).
    internal const val PLAMO3_PREFIX = "<|plamo:tag|>dataset<|plamo:msg|>translation"
    internal const val PLAMO3_PREV_PAGE_SEED_PAIRS = 2
    internal const val PLAMO3_MAX_HISTORY_PAIRS = 12
    internal const val PLAMO3_MAX_HISTORY_CHARS = 2200
    internal const val PLAMO3_HISTORY_ITEM_MAX_CHARS = 160

    private const val PLAMO3_INPUT_PREFIX = "<|plamo:tag|>input<|plamo:key|>lang<|plamo:val|>"
    private const val PLAMO3_MSG_TAG = "<|plamo:msg|>"
    private const val PLAMO3_OUTPUT_PREFIX = "<|plamo:tag|>output<|plamo:key|>lang<|plamo:val|>ru<|plamo:msg|>"

    // SubWave native Gemma 4 turn format for TranslateGemma4 Sub E4B.
    // CRITICAL:
    // 1. Prefix MUST NOT start with "<bos>" because bridge.cpp tokenizes prefix with
    //    add_special=true, parse_special=true (adding "<bos>" would produce double BOS [2, 2]!).
    // 2. Prefix MUST NOT contain "<|think|>" and dynamic turn MUST end at "<|turn>model\n"
    //    WITHOUT "<|channel>thought\n<channel|>" — live GGUF probing proved empty thought channels
    //    trigger English CoT reasoning on the fine-tuned SubWave checkpoint!
    internal const val GEMMA4_SUB_PREV_PAGE_SEED_PAIRS = 2
    internal const val GEMMA4_SUB_MAX_HISTORY_PAIRS = 4
    internal const val GEMMA4_SUB_MAX_HISTORY_CHARS = 900
    internal const val GEMMA4_SUB_HISTORY_ITEM_MAX_CHARS = 180

    /**
     * Freeze every bubble ID, array length, and order in GBNF, and bound each string
     * to 1..240 chars so a model can never loop unboundedly inside one bubble.
     */
    fun grammar(bubbles: List<SpeechBubble>): String {
        val items = bubbles.joinToString(""" ws "," ws """) {
            """ "{" ws "\"id\"" ws ":" ws "${it.id}" ws "," ws "\"ru\"" ws ":" ws string ws "}" """
        }
        return """
            root ::= ws "[" ws $items ws "]" ws
            ws ::= [ \t\n]{0,4}
            string ::= "\"" char{1,240} "\""
            char ::= [^"\\\x00-\x1F\x7F] | "\\" (["\\bfnrt] | "u" [0-9a-fA-F]{4})
        """.trimIndent()
    }

    /** Strict JSON Schema for LiteRT-LM ResponseFormat.json(). */
    fun jsonSchema(bubbles: List<SpeechBubble>): String {
        val count = bubbles.size
        return """{"type":"array","minItems":$count,"maxItems":$count,"items":{"type":"object","properties":{"id":{"type":"integer"},"ru":{"type":"string","minLength":1,"maxLength":240}},"required":["id","ru"],"additionalProperties":false}}"""
    }

    fun languageName(code: String): String = when (code.lowercase().substringBefore('-')) {
        "ja" -> "Japanese"
        "ko" -> "Korean"
        "zh" -> "Chinese"
        "en" -> "English"
        else -> code
    }

    /** Static chapter/manga prefix — cached in KV memory across pages via preparePrefix(). */
    fun buildSystemPrompt(
        language: String,
        context: TranslationContext,
        family: ModelFamily = ModelFamily.HYMT
    ): String {
        if (family == ModelFamily.GEMMA4_SUB) {
            return buildGemma4SubSystemPrompt(language, context)
        }
        val lang = language.lowercase().substringBefore('-')
        val name = languageName(lang)
        val sb = StringBuilder(1024)
        if (family == ModelFamily.HYMT || family == ModelFamily.HYMT_7B) {
            // Compact MT-native instruction for Hy-MT3 (no verbose chat-persona preamble).
            sb.append(
                "Translate manga speech bubbles from $name to natural colloquial Russian.\n" +
                    "- Match the speaker's exact tone (casual, comedic, rude, or suggestive) — never censor, and never add profanity that is not in the source.\n" +
                    "- Preserve exact numbers, time units, negations (don't/not/〜な/〜ん), who acts on whom, and character names.\n" +
                    "- Translate ONLY each item's own text; when one sentence spans multiple bubbles, split the Russian across matching IDs without stealing or repeating the next bubble's words.\n" +
                    "- Read all bubbles together for continuity. Output ONLY a JSON array [{\"id\":0,\"ru\":\"...\"}] matching every input id in order.\n"
            )
            sb.append("\nExample:\n")
            when (lang) {
                "ja" -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"逃げ出したところを\"},{\"id\":1,\"src\":\"レンが捕まえるんだ\"},{\"id\":2,\"src\":\"勝手に行くなよ\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он выскочит,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"},{\"id\":2,\"ru\":\"Не уходи без спросу!\"}]\n"
                )
                "ko" -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"도망치는 틈을 노려서\"},{\"id\":1,\"src\":\"렌이 붙잡을 거야\"},{\"id\":2,\"src\":\"혼자 가지 마\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он рванёт бежать,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"},{\"id\":2,\"ru\":\"Не уходи один!\"}]\n"
                )
                "zh" -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"等他逃出来的时候\"},{\"id\":1,\"src\":\"莲会抓住他的\"},{\"id\":2,\"src\":\"别擅自行动\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он выскочит,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"},{\"id\":2,\"ru\":\"Не действуй самовольно!\"}]\n"
                )
                else -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"The moment he runs out,\"},{\"id\":1,\"src\":\"Ren will catch him.\"},{\"id\":2,\"src\":\"Don't go off on your own!\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он выскочит,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"},{\"id\":2,\"ru\":\"Не уходи без спросу!\"}]\n"
                )
            }
        } else {
            sb.append(
                "You are a skilled Russian manga localization translator. " +
                    "Translate every speech bubble from $name into vivid, natural, colloquial Russian dialogue.\n" +
                    "Rules:\n" +
                    "1. Match the speaker's exact tone (casual, comedic, rude, or suggestive) — never censor, and never add profanity that is not in the source.\n" +
                    "2. Preserve exact numbers, time units, negations (don't/not/〜な/〜ん), who acts on whom, and character names.\n" +
                    "3. Consecutive bubbles often continue one sentence — read the whole page for coherence, but translate ONLY each item's own text: split the Russian across matching IDs without stealing or repeating the next bubble's words.\n" +
                    "4. Keep each Russian line punchy and concise enough to fit a manga speech bubble. Keep character names and terms consistent.\n" +
                    "5. Return ONLY a strict JSON array [{\"id\":0,\"ru\":\"...\"}] matching every input id in order.\n"
            )
            sb.append("\nExamples:\n")
            when (lang) {
                "ja" -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"逃げ出したところを\"},{\"id\":1,\"src\":\"レンが捕まえるんだ\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он выскочит,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"}]\n" +
                        "Input: [{\"id\":0,\"src\":\"勝手に行くなよ\"},{\"id\":1,\"src\":\"ふざけんな、そんな無茶な！\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Не уходи без спросу!\"},{\"id\":1,\"ru\":\"Да ты шутишь, это же безумие!\"}]\n"
                )
                "ko" -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"도망치는 틈을 노려서\"},{\"id\":1,\"src\":\"렌이 붙잡을 거야\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он рванёт бежать,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"}]\n" +
                        "Input: [{\"id\":0,\"src\":\"혼자 가지 마\"},{\"id\":1,\"src\":\"웃기지 마, 내가 왜?\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Не уходи один!\"},{\"id\":1,\"ru\":\"Не смеши, с какой стати?\"}]\n"
                )
                "zh" -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"等他逃出来的时候\"},{\"id\":1,\"src\":\"莲会抓住他的\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он выскочит,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"}]\n" +
                        "Input: [{\"id\":0,\"src\":\"别擅自行动\"},{\"id\":1,\"src\":\"别开玩笑了，你疯了吗？\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Не действуй самовольно!\"},{\"id\":1,\"ru\":\"Хватит шутить, ты спятил?\"}]\n"
                )
                else -> sb.append(
                    "Input: [{\"id\":0,\"src\":\"The moment he runs out,\"},{\"id\":1,\"src\":\"Ren will catch him.\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Как только он выскочит,\"},{\"id\":1,\"ru\":\"Рэн его перехватит.\"}]\n" +
                        "Input: [{\"id\":0,\"src\":\"Don't go off on your own!\"},{\"id\":1,\"src\":\"Are you kidding me?! That's insane!\"}]\n" +
                        "Output: [{\"id\":0,\"ru\":\"Не уходи без спросу!\"},{\"id\":1,\"ru\":\"Ты издеваешься?! Это же безумие!\"}]\n"
                )
            }
        }
        if (context.title.isNotBlank()) {
            sb.append("\nManga: ").append(escapeControlTokens(context.title.trim()))
            if (context.genres.isNotEmpty()) {
                sb.append(" (").append(escapeControlTokens(context.genres.take(5).joinToString(", "))).append(")")
            }
            sb.append('\n')
        }
        if (context.glossary.isNotEmpty()) {
            sb.append("Glossary (use these exact Russian renderings):\n")
            for (term in context.glossary.take(32)) {
                val src = escapeControlTokens(term.source.trim())
                val tgt = escapeControlTokens(term.target.trim())
                if (src.isNotEmpty() && tgt.isNotEmpty()) {
                    sb.append("- ").append(src).append(" => ").append(tgt)
                    if (term.note.isNotBlank()) sb.append(" (").append(escapeControlTokens(term.note.trim())).append(")")
                    sb.append('\n')
                }
            }
        }
        return sb.toString().trimEnd()
    }

    /** Dynamic per-page user payload (previous page context + current page bubbles JSON). */
    fun buildUserPayload(
        bubbles: List<SpeechBubble>,
        previousLines: List<Pair<String, String>> = emptyList()
    ): String {
        val sb = StringBuilder(512)
        if (previousLines.isNotEmpty()) {
            sb.append("Previous page (context only, do not translate):\n")
            for ((orig, ru) in previousLines.takeLast(4)) {
                val cleanOrig = escapeControlTokens(orig.trim()).take(80)
                val cleanRu = escapeControlTokens(ru.trim()).take(80)
                if (cleanOrig.isNotEmpty() && cleanRu.isNotEmpty()) {
                    sb.append("- ").append(cleanOrig).append(" -> ").append(cleanRu).append('\n')
                }
            }
            sb.append('\n')
        }
        val source = json.encodeToString(bubbles.map { SourceText(it.id, it.original) })
            .let(::escapeControlTokens)
        sb.append("Translate this page into Russian JSON:\n").append(source)
        return sb.toString()
    }

    /**
     * Build model-native prefix/dynamic split, GBNF grammar, JSON schema, and sampling config.
     * - For LiteRT-LM: prefix & dynamic are plain text (engine applies native chat template & ThinkingConfig).
     * - For llama.cpp GGUF: prefix & dynamic carry exact native control tokens with thinking pre-closed.
     */
    fun plan(
        family: ModelFamily,
        language: String,
        bubbles: List<SpeechBubble>,
        context: TranslationContext = TranslationContext(),
        isLiteRt: Boolean = false,
        repeatPenaltyBoost: Float = 0f,
        tempBoost: Float = 0f,
        presencePenaltyBoost: Float = 0f,
        frequencyPenaltyBoost: Float = 0f,
        seed: Int = 0
    ): PromptPlan {
        val systemPrompt = buildSystemPrompt(language, context, family)
        val userPayload = buildUserPayload(bubbles, context.previousLines)
        val (prefix, dynamic) = if (isLiteRt) {
            systemPrompt to userPayload
        } else {
            when (family) {
                ModelFamily.HYMT -> {
                    "$HY_BOS$systemPrompt$HY_SYS_END" to "$HY_USER$userPayload$HY_ASSISTANT"
                }
                ModelFamily.HYMT_7B -> {
                    // Hy-MT3-7B GGUF native chat tokens (<|startoftext|> / <|extra_4|> / <|extra_0|>).
                    "<|startoftext|>$systemPrompt<|extra_4|>" to "$userPayload<|extra_0|>"
                }
                ModelFamily.PLAMO3 -> {
                    PLAMO3_PREFIX to buildPlamo3Dynamic(
                        language = language,
                        src = bubbles.firstOrNull()?.original.orEmpty(),
                        history = context.previousLines.takeLast(PLAMO3_PREV_PAGE_SEED_PAIRS)
                    )
                }
                ModelFamily.GEMMA4_SUB -> {
                    buildGemma4SubPrefix(language, context) to buildGemma4SubDynamic(
                        src = bubbles.firstOrNull()?.original.orEmpty(),
                        history = context.previousLines.takeLast(GEMMA4_SUB_PREV_PAGE_SEED_PAIRS)
                    )
                }
                else -> {
                    "$HY_BOS$systemPrompt$HY_SYS_END" to "$HY_USER$userPayload$HY_ASSISTANT"
                }
            }
        }
        val maxTokens = (bubbles.size * 96 + 64).coerceIn(128, 1024)
        val isHyMt = family == ModelFamily.HYMT || family == ModelFamily.HYMT_7B
        val baseTemp = if (isHyMt) 0.35f else 0.38f
        val isRetry = tempBoost > 0f || repeatPenaltyBoost > 0f || seed != 0
        val sampling = when (family) {
            ModelFamily.PLAMO3 -> plamo3Sampling(retry = isRetry)
            ModelFamily.GEMMA4_SUB -> gemma4SubSampling(retry = isRetry)
            else -> SamplingConfig(
                temp = (baseTemp + tempBoost).coerceIn(0.10f, 0.95f),
                minP = 0.05f,
                topP = if (isHyMt) 0.60f else 0.85f,
                topK = 20,
                repeatPenalty = (1.03f + repeatPenaltyBoost).coerceIn(1.0f, 1.45f),
                repeatLastN = 64,
                maxTokens = maxTokens,
                presencePenalty = presencePenaltyBoost.coerceIn(0.0f, 1.5f),
                frequencyPenalty = frequencyPenaltyBoost.coerceIn(0.0f, 1.5f),
                seed = seed
            )
        }
        return PromptPlan(
            prefix = prefix,
            dynamic = dynamic,
            grammar = if (family == ModelFamily.PLAMO3 || family == ModelFamily.GEMMA4_SUB) "" else grammar(bubbles),
            jsonSchema = jsonSchema(bubbles),
            sampling = sampling
        )
    }

    /** Compatibility helper for desktop LiveModels tool. */
    fun prompt(language: String, bubbles: List<SpeechBubble>, gemma: Boolean = false): String {
        val family = if (gemma) ModelFamily.GEMMA4_SUB else ModelFamily.HYMT
        val p = plan(family, language, bubbles, TranslationContext(), isLiteRt = false)
        return p.prefix + p.dynamic
    }

    private fun escapeControlTokens(text: String): String =
        text.replace("<", "\\u003c")

    private val plamoTagRegex = Regex("<\\|plamo:[^|>]*\\|>", RegexOption.IGNORE_CASE)
    private val plamoPrefixRegex = Regex("<\\|plamo:", RegexOption.IGNORE_CASE)
    private val multiSpaceRegex = Regex("\\s+")
    private val cjkLeakRegex = Regex("[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uac00-\\ud7af]")

    /** Strip PFML3 control tokens & normalize line breaks so raw OCR text can never break PLaMo-3 turns. */
    private fun escapePlamoControl(text: String): String =
        text.replace(plamoTagRegex, "")
            .replace(plamoPrefixRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()

    private fun plamo3TurnLength(lang: String, cleanSrc: String, cleanRu: String): Int =
        PLAMO3_INPUT_PREFIX.length + lang.length + PLAMO3_MSG_TAG.length + cleanSrc.length +
            PLAMO3_OUTPUT_PREFIX.length + cleanRu.length

    private fun compactPlamo3HistoryIfNeeded(
        lang: String,
        history: MutableList<Pair<String, String>>,
        maxPairs: Int = PLAMO3_MAX_HISTORY_PAIRS,
        maxChars: Int = PLAMO3_MAX_HISTORY_CHARS,
        resetKeepPairs: Int = PLAMO3_PREV_PAGE_SEED_PAIRS
    ) {
        var totalChars = history.sumOf { (s, r) -> plamo3TurnLength(lang, s, r) }
        if (history.size <= maxPairs && totalChars <= maxChars) return
        // Compact once to the last `resetKeepPairs` turns rather than popping index 0 on every bubble,
        // so subsequent bubbles resume append-only KV LCP prefix reuse safely inside n_ctx=2048.
        val keep = history.takeLast(resetKeepPairs.coerceIn(0, maxPairs.coerceAtLeast(0))).toMutableList()
        totalChars = keep.sumOf { (s, r) -> plamo3TurnLength(lang, s, r) }
        while (keep.isNotEmpty() && totalChars > maxChars) {
            val removed = keep.removeAt(0)
            totalChars -= plamo3TurnLength(lang, removed.first, removed.second)
        }
        history.clear()
        history.addAll(keep)
    }

    /**
     * Build the dynamic PFML3 multi-turn prompt for PLaMo-3 Translate 2B.
     * Preserves the full append-only intra-page [history] up to [maxHistoryPairs] / [maxHistoryChars]
     * so llama.cpp KV cache Longest Common Prefix (LCP) reuse avoids redundant per-bubble prefill.
     */
    fun buildPlamo3Dynamic(
        language: String,
        src: String,
        history: List<Pair<String, String>> = emptyList(),
        maxHistoryPairs: Int = PLAMO3_MAX_HISTORY_PAIRS,
        maxHistoryChars: Int = PLAMO3_MAX_HISTORY_CHARS
    ): String {
        val lang = language.lowercase().substringBefore('-')
        val cleanCurrent = escapePlamoControl(src)
        val cleaned = ArrayList<Pair<String, String>>(history.size)
        if (maxHistoryPairs > 0 && maxHistoryChars > 0) {
            for ((prevSrc, prevRu) in history) {
                val cleanSrc = escapePlamoControl(prevSrc).take(PLAMO3_HISTORY_ITEM_MAX_CHARS)
                val cleanRu = escapePlamoControl(prevRu).take(PLAMO3_HISTORY_ITEM_MAX_CHARS)
                if (cleanSrc.isNotEmpty() && cleanRu.isNotEmpty()) {
                    cleaned.add(cleanSrc to cleanRu)
                }
            }
        }
        val startByPairs = (cleaned.size - maxHistoryPairs.coerceAtLeast(0)).coerceAtLeast(0)
        val bounded = cleaned.subList(startByPairs, cleaned.size)
        val extraCurrentChars = (cleanCurrent.length - PLAMO3_HISTORY_ITEM_MAX_CHARS).coerceAtLeast(0)
        val effectiveMaxChars = (maxHistoryChars - extraCurrentChars).coerceAtLeast(0)
        var firstIdx = 0
        var totalChars = bounded.sumOf { (s, r) -> plamo3TurnLength(lang, s, r) }
        while (firstIdx < bounded.size && totalChars > effectiveMaxChars) {
            val (s, r) = bounded[firstIdx]
            totalChars -= plamo3TurnLength(lang, s, r)
            firstIdx++
        }
        val sb = StringBuilder(totalChars + cleanCurrent.length + 140)
        for (i in firstIdx until bounded.size) {
            val (cleanSrc, cleanRu) = bounded[i]
            sb.append(PLAMO3_INPUT_PREFIX).append(lang)
                .append(PLAMO3_MSG_TAG).append(cleanSrc)
            sb.append(PLAMO3_OUTPUT_PREFIX).append(cleanRu)
        }
        sb.append(PLAMO3_INPUT_PREFIX).append(lang)
            .append(PLAMO3_MSG_TAG).append(cleanCurrent)
        sb.append(PLAMO3_OUTPUT_PREFIX)
        return sb.toString()
    }

    /** Verified PLaMo-3 sampling: greedy first pass (63/63, 0 CJK), mild stochastic retry on bad output. */
    fun plamo3Sampling(retry: Boolean = false): SamplingConfig = if (!retry) {
        SamplingConfig(
            temp = 0.0f,
            minP = 0.0f,
            topP = 1.0f,
            topK = 1,
            repeatPenalty = 1.0f,
            repeatLastN = 64,
            maxTokens = 128,
            seed = 0
        )
    } else {
        SamplingConfig(
            temp = 0.25f,
            minP = 0.05f,
            topP = 0.85f,
            topK = 20,
            repeatPenalty = 1.08f,
            repeatLastN = 64,
            maxTokens = 128,
            seed = 1337
        )
    }

    /** Detect unexpected Japanese/Chinese/Korean script leakage inside Russian translation output. */
    fun hasCjkLeak(text: String): Boolean = cjkLeakRegex.containsMatchIn(text)

    /** Clean raw PLaMo-3 single-bubble output (strip any trailing `<|plamo:...`, normalize whitespace/quotes). */
    fun parsePlamo3Output(raw: String): String {
        val cut = plamoPrefixRegex.find(raw)?.let { raw.substring(0, it.range.first) } ?: raw
        var s = cut.replace(multiSpaceRegex, " ").trim()
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"') && s.count { it == '"' } == 2) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s
    }

    /**
     * Translate a page bubble-by-bubble with PLaMo-3 using append-only intra-page history
     * (seeded from up to 2 preceding-page pairs) so KV cache LCP reuse stays intact across
     * the page, compacting only if context exceeds [PLAMO3_MAX_HISTORY_PAIRS] or
     * [PLAMO3_MAX_HISTORY_CHARS], and retrying any blank, looped, or CJK-leaking bubble once
     * with [plamo3Sampling](retry = true).
     */
    fun translatePlamo3(
        language: String,
        bubbles: List<SpeechBubble>,
        previousLines: List<Pair<String, String>> = emptyList(),
        onBubbleStart: ((index: Int, total: Int) -> Unit)? = null,
        generate: (dynamicPrompt: String, sampling: SamplingConfig) -> String
    ): List<SpeechBubble> {
        if (bubbles.isEmpty()) return emptyList()
        val lang = language.lowercase().substringBefore('-')
        val history = previousLines.mapNotNull { (prevSrc, prevRu) ->
            val cleanSrc = escapePlamoControl(prevSrc).take(PLAMO3_HISTORY_ITEM_MAX_CHARS)
            val cleanRu = escapePlamoControl(prevRu).take(PLAMO3_HISTORY_ITEM_MAX_CHARS)
            if (cleanSrc.isNotEmpty() && cleanRu.isNotEmpty()) cleanSrc to cleanRu else null
        }.takeLast(PLAMO3_PREV_PAGE_SEED_PAIRS).toMutableList()
        compactPlamo3HistoryIfNeeded(lang, history)
        val results = ArrayList<SpeechBubble>(bubbles.size)
        for ((idx, bubble) in bubbles.withIndex()) {
            onBubbleStart?.invoke(idx, bubbles.size)
            if (!isTranslatableBubbleText(bubble.original)) {
                results.add(bubble.copy(ru = bubble.original.trim()))
                continue
            }
            val dynamic = buildPlamo3Dynamic(lang, bubble.original, history)
            val first = parsePlamo3Output(generate(dynamic, plamo3Sampling(retry = false)))
            val firstBad = first.isBlank() || hasRepetitionLoop(first) || hasCjkLeak(first)
            val finalRu = if (!firstBad) {
                first
            } else {
                val second = try {
                    parsePlamo3Output(generate(dynamic, plamo3Sampling(retry = true)))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MemoryPressureException) {
                    throw e
                } catch (_: Throwable) {
                    ""
                }
                val secondClean = second.isNotBlank() && !hasRepetitionLoop(second) && !hasCjkLeak(second)
                when {
                    secondClean -> second
                    first.isBlank() && second.isNotBlank() -> second
                    hasCjkLeak(first) && second.isNotBlank() && !hasCjkLeak(second) -> second
                    hasRepetitionLoop(first) && second.isNotBlank() && !hasRepetitionLoop(second) -> second
                    else -> first
                }
            }
            check(finalRu.isNotBlank()) { "PLaMo-3 вернула пустой перевод" }
            if (!hasCjkLeak(finalRu) && !hasRepetitionLoop(finalRu)) {
                val cleanSrc = escapePlamoControl(bubble.original).take(PLAMO3_HISTORY_ITEM_MAX_CHARS)
                val cleanRu = escapePlamoControl(finalRu).take(PLAMO3_HISTORY_ITEM_MAX_CHARS)
                if (cleanSrc.isNotEmpty() && cleanRu.isNotEmpty()) {
                    history.add(cleanSrc to cleanRu)
                    compactPlamo3HistoryIfNeeded(lang, history)
                }
            }
            results.add(bubble.copy(ru = finalRu))
        }
        return results
    }

    private val gemma4ControlRegex = Regex(
        "<(?:bos|eos|pad|unk|mask|\\|turn|turn\\||\\|think\\||\\|thought\\||\\|channel|channel\\||\\|tool[^>|]*|tool[^>|]*\\|)>",
        RegexOption.IGNORE_CASE
    )
    private val subWaveSectionRegex = Regex(
        "\\[(?:PREVIOUS_SOURCE|PREVIOUS_TRANSLATION|CURRENT_SOURCE|CURRENT_TRANSLATION|TRANSLATION)]",
        RegexOption.IGNORE_CASE
    )
    private val thinkBlockRegex = Regex("<(?:thought|think)>.*?</(?:thought|think)>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val gemma4StopCutRegex = Regex(
        "(?:<turn\\|>|<\\|turn>|<eos>|<\\|tool_call>|<\\|tool_response>|\\[CURRENT_SOURCE]|\\[PREVIOUS_SOURCE]|\\[PREVIOUS_TRANSLATION])",
        RegexOption.IGNORE_CASE
    )
    private val leadingSubWaveLabelRegex = Regex(
        "^\\s*\\[(?:CURRENT_TRANSLATION|TRANSLATION)]\\s*:?\\s*",
        RegexOption.IGNORE_CASE
    )

    /** Strip Gemma 4 control tokens & SubWave markers so raw OCR text cannot break turns or sections. */
    internal fun sanitizeGemma4SubText(text: String): String =
        text.replace(gemma4ControlRegex, "")
            .replace(subWaveSectionRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()

    /**
     * Exact official SubWave system instruction for TranslateGemma4 Sub E4B
     * (matching the `17slever17/translate-gemma-4-sub-e4b-GGUF` model card and benchmark
     * that scored EN 4.8/5 & JA 4.4/5), with optional manga title & glossary in `RULES:`.
     */
    fun buildGemma4SubSystemPrompt(
        language: String,
        context: TranslationContext = TranslationContext()
    ): String {
        val name = languageName(language)
        val sb = StringBuilder(384)
        sb.append("TASK: Translate ").append(name).append(" subtitles into Russian.\n")
        val rules = buildList {
            val title = sanitizeGemma4SubText(context.title)
            if (title.isNotEmpty()) {
                val genres = context.genres.take(4).map(::sanitizeGemma4SubText).filter { it.isNotEmpty() }
                add(if (genres.isNotEmpty()) "Title: $title (${genres.joinToString(", ")})" else "Title: $title")
            }
            val glossaryParts = context.glossary.take(24).mapNotNull { term ->
                val src = sanitizeGemma4SubText(term.source)
                val tgt = sanitizeGemma4SubText(term.target)
                if (src.isEmpty() || tgt.isEmpty()) null
                else {
                    val note = sanitizeGemma4SubText(term.note)
                    if (note.isNotEmpty()) "$src => $tgt ($note)" else "$src => $tgt"
                }
            }
            if (glossaryParts.isNotEmpty()) {
                add("Glossary: ${glossaryParts.joinToString("; ")}")
            }
        }
        if (rules.isNotEmpty()) {
            sb.append("RULES: ").append(rules.joinToString(". ")).append(".\n")
        }
        sb.append("STYLE: friendly.\n")
        sb.append(
            "Translate only CURRENT_SOURCE. PREVIOUS_SOURCE and PREVIOUS_TRANSLATION are context only. " +
                "Preserve meaning, tone, slang, profanity, uncertainty, repetitions and incomplete speech. " +
                "Return only the final translation without labels or commentary."
        )
        return sb.toString()
    }

    /**
     * Static KV-cached system turn for TranslateGemma4 Sub E4B.
     * Deliberately omits `<bos>` (bridge.cpp passes `add_special=true`) and `<|think|>` (disables reasoning).
     */
    fun buildGemma4SubPrefix(
        language: String,
        context: TranslationContext = TranslationContext()
    ): String = "<|turn>system\n${buildGemma4SubSystemPrompt(language, context)}<turn|>\n"

    /**
     * Build the dynamic Gemma 4 SubWave turn (`[PREVIOUS_SOURCE] / [PREVIOUS_TRANSLATION] / [CURRENT_SOURCE]`).
     * Ends at `<|turn>model\n` without empty thought-channel prefill so the fine-tuned SubWave model
     * emits the clean Russian translation directly and stops on EOG `<turn|>`.
     */
    fun buildGemma4SubDynamic(
        src: String,
        history: List<Pair<String, String>> = emptyList(),
        maxHistoryPairs: Int = GEMMA4_SUB_MAX_HISTORY_PAIRS,
        maxHistoryChars: Int = GEMMA4_SUB_MAX_HISTORY_CHARS
    ): String {
        val cleanCurrent = sanitizeGemma4SubText(src)
        val cleaned = ArrayList<Pair<String, String>>(history.size)
        if (maxHistoryPairs > 0 && maxHistoryChars > 0) {
            for ((prevSrc, prevRu) in history) {
                val cs = sanitizeGemma4SubText(prevSrc).take(GEMMA4_SUB_HISTORY_ITEM_MAX_CHARS)
                val cr = sanitizeGemma4SubText(prevRu).take(GEMMA4_SUB_HISTORY_ITEM_MAX_CHARS)
                if (cs.isNotEmpty() && cr.isNotEmpty()) {
                    cleaned.add(cs to cr)
                }
            }
        }
        val startByPairs = (cleaned.size - maxHistoryPairs.coerceAtLeast(0)).coerceAtLeast(0)
        val bounded = cleaned.subList(startByPairs, cleaned.size)
        var firstIdx = 0
        var totalChars = bounded.sumOf { (s, r) -> s.length + r.length + 2 }
        while (firstIdx < bounded.size && totalChars > maxHistoryChars) {
            val (s, r) = bounded[firstIdx]
            totalChars -= (s.length + r.length + 2)
            firstIdx++
        }
        val sb = StringBuilder(totalChars + cleanCurrent.length + 128)
        sb.append("<|turn>user\n")
        if (firstIdx < bounded.size) {
            sb.append("[PREVIOUS_SOURCE]\n")
            for (i in firstIdx until bounded.size) {
                if (i > firstIdx) sb.append('\n')
                sb.append(bounded[i].first)
            }
            sb.append("\n\n[PREVIOUS_TRANSLATION]\n")
            for (i in firstIdx until bounded.size) {
                if (i > firstIdx) sb.append('\n')
                sb.append(bounded[i].second)
            }
            sb.append("\n\n")
        }
        sb.append("[CURRENT_SOURCE]\n").append(cleanCurrent)
        sb.append("<turn|>\n<|turn>model\n")
        return sb.toString()
    }

    /** Verified SubWave sampling: low-temp benchmark pass (EN 4.8/5, JA 4.4/5), stronger retry on bad output. */
    fun gemma4SubSampling(retry: Boolean = false): SamplingConfig = if (!retry) {
        SamplingConfig(
            temp = 0.15f,
            minP = 0.05f,
            topP = 0.85f,
            topK = 20,
            repeatPenalty = 1.02f,
            repeatLastN = 64,
            maxTokens = 160,
            seed = 42
        )
    } else {
        SamplingConfig(
            temp = 0.30f,
            minP = 0.05f,
            topP = 0.85f,
            topK = 20,
            repeatPenalty = 1.08f,
            repeatLastN = 64,
            maxTokens = 160,
            presencePenalty = 0.15f,
            seed = 1337
        )
    }

    /**
     * Clean raw TranslateGemma4 Sub E4B single-bubble output:
     * strips any leaked reasoning/thought channels (`<|thought|>`, `<|channel>thought...<channel|>`,
     * `<think>...</think>`, `<thought>...</thought>`), trailing turn/control tokens, and collapses whitespace.
     */
    fun parseGemma4SubOutput(raw: String): String {
        var s = thinkBlockRegex.replace(raw, "")
        val channelEnd = s.lastIndexOf("<channel|>")
        if (channelEnd >= 0) {
            s = s.substring(channelEnd + "<channel|>".length)
        }
        val thoughtMarker = s.lastIndexOf("<|thought|>")
        if (thoughtMarker >= 0) {
            s = s.substring(thoughtMarker + "<|thought|>".length)
        }
        val openChannel = s.indexOf("<|channel>")
        if (openChannel >= 0) {
            s = s.substring(0, openChannel)
        }
        s = gemma4StopCutRegex.find(s)?.let { s.substring(0, it.range.first) } ?: s
        s = leadingSubWaveLabelRegex.replace(s, "")
        s = s.replace(gemma4ControlRegex, "")
            .replace(multiSpaceRegex, " ")
            .trim()
        if (s.length >= 2 && s.startsWith('"') && s.endsWith('"') && s.count { it == '"' } == 2) {
            s = s.substring(1, s.length - 1).trim()
        }
        return s
    }

    /**
     * Translate a page bubble-by-bubble with TranslateGemma4 Sub E4B in its native SubWave sliding-context
     * format (up to 4 preceding pairs, seeded with up to 2 pairs from the preceding page), fast-skipping
     * non-translatable bubbles via [isTranslatableBubbleText] and retrying any blank, looped, or
     * CJK-leaking bubble once with [gemma4SubSampling](retry = true).
     */
    fun translateGemma4Sub(
        bubbles: List<SpeechBubble>,
        previousLines: List<Pair<String, String>> = emptyList(),
        onBubbleStart: ((index: Int, total: Int) -> Unit)? = null,
        generate: (dynamicPrompt: String, sampling: SamplingConfig) -> String
    ): List<SpeechBubble> {
        if (bubbles.isEmpty()) return emptyList()
        val history = previousLines.mapNotNull { (prevSrc, prevRu) ->
            val cleanSrc = sanitizeGemma4SubText(prevSrc).take(GEMMA4_SUB_HISTORY_ITEM_MAX_CHARS)
            val cleanRu = sanitizeGemma4SubText(prevRu).take(GEMMA4_SUB_HISTORY_ITEM_MAX_CHARS)
            if (cleanSrc.isNotEmpty() && cleanRu.isNotEmpty()) cleanSrc to cleanRu else null
        }.takeLast(GEMMA4_SUB_PREV_PAGE_SEED_PAIRS).toMutableList()
        val results = ArrayList<SpeechBubble>(bubbles.size)
        for ((idx, bubble) in bubbles.withIndex()) {
            onBubbleStart?.invoke(idx, bubbles.size)
            if (!isTranslatableBubbleText(bubble.original)) {
                results.add(bubble.copy(ru = bubble.original.trim()))
                continue
            }
            val dynamic = buildGemma4SubDynamic(bubble.original, history)
            val first = parseGemma4SubOutput(generate(dynamic, gemma4SubSampling(retry = false)))
            val firstBad = first.isBlank() || hasRepetitionLoop(first) || hasCjkLeak(first)
            val finalRu = if (!firstBad) {
                first
            } else {
                val second = try {
                    parseGemma4SubOutput(generate(dynamic, gemma4SubSampling(retry = true)))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: MemoryPressureException) {
                    throw e
                } catch (_: Throwable) {
                    ""
                }
                val secondClean = second.isNotBlank() && !hasRepetitionLoop(second) && !hasCjkLeak(second)
                when {
                    secondClean -> second
                    first.isBlank() && second.isNotBlank() -> second
                    hasCjkLeak(first) && second.isNotBlank() && !hasCjkLeak(second) -> second
                    hasRepetitionLoop(first) && second.isNotBlank() && !hasRepetitionLoop(second) -> second
                    else -> first
                }
            }
            check(finalRu.isNotBlank()) { "TranslateGemma4 Sub вернула пустой перевод" }
            if (!hasCjkLeak(finalRu) && !hasRepetitionLoop(finalRu)) {
                val cleanSrc = sanitizeGemma4SubText(bubble.original).take(GEMMA4_SUB_HISTORY_ITEM_MAX_CHARS)
                val cleanRu = sanitizeGemma4SubText(finalRu).take(GEMMA4_SUB_HISTORY_ITEM_MAX_CHARS)
                if (cleanSrc.isNotEmpty() && cleanRu.isNotEmpty()) {
                    history.add(cleanSrc to cleanRu)
                    while (history.size > GEMMA4_SUB_MAX_HISTORY_PAIRS) {
                        history.removeAt(0)
                    }
                }
            }
            results.add(bubble.copy(ru = finalRu))
        }
        return results
    }

    private val laughTokens = setOf("ха", "хи", "хе", "хо", "ах", "ох", "эх", "ух", "ня")

    /**
     * Detect degenerate LLM repetition loops (e.g. "Кхм-кхм, кхм-кхм, кхм-кхм, кхм-кхм!..."
     * or "Раз в полгода, почти раз в полгода" or "не-й-й-й-й-й") while avoiding false positives
     * on natural manga speech ("Всего 1 минуту!!", "Ха-ха!", "Ха-ха-ха!", "Эй, эй!", "А-а-а-а!").
     */
    fun hasRepetitionLoop(text: String): Boolean {
        val raw = text.trim().lowercase()
        if (raw.length < 10) return false

        // 1. Word-level consecutive n-gram & duplicated-clause checks.
        val words = raw.split(Regex("[^\\p{L}\\p{Nd}]+")).filter { it.isNotEmpty() }
        if (words.size >= 3) {
            // Single-word runaway repeat: >= 4 consecutive for len>=2 (e.g. "кхм" x 6+), or >= 3 for len>=4.
            var run = 1
            for (i in 1 until words.size) {
                if (words[i] == words[i - 1]) {
                    run++
                    val w = words[i]
                    if ((w.length >= 4 && run >= 3) || (w.length >= 2 && w !in laughTokens && run >= 4) || run >= 6) {
                        return true
                    }
                } else {
                    run = 1
                }
            }
            // Consecutive multi-word n-gram repeat >= 3x (2..8 words).
            for (n in 2..minOf(8, words.size / 3)) {
                for (i in 0..words.size - n * 3) {
                    var match = true
                    for (k in 0 until n) {
                        if (words[i + k] != words[i + n + k] || words[i + k] != words[i + 2 * n + k]) {
                            match = false
                            break
                        }
                    }
                    if (match) return true
                }
            }
            // Duplicated long half-sentence clause (>= 3 words and >= 10 letters repeated >= 2x in one bubble).
            if (words.size >= 6) {
                for (n in 3..minOf(10, words.size / 2)) {
                    for (i in 0..words.size - n * 2) {
                        var letters = 0
                        for (k in 0 until n) letters += words[i + k].length
                        if (letters < 10) continue
                        for (j in i + n..words.size - n) {
                            var same = true
                            for (k in 0 until n) {
                                if (words[i + k] != words[j + k]) {
                                    same = false
                                    break
                                }
                            }
                            if (same) return true
                        }
                    }
                }
            }
        }

        // 2. Raw character/syllable stutter (2..20 char substring containing a letter).
        val maxSpan = minOf(20, raw.length / 3)
        for (len in 2..maxSpan) {
            val needRepeats = if (len >= 4) 3 else 4
            val limit = raw.length - len * needRepeats
            var i = 0
            while (i <= limit) {
                val sub = raw.substring(i, i + len)
                if (sub.any { it.isLetter() } && sub.trim('-', ' ', '!', '?', '.', ',') !in laughTokens) {
                    var count = 1
                    while (i + (count + 1) * len <= raw.length &&
                        raw.regionMatches(i, raw, i + count * len, len)
                    ) {
                        count++
                        if (count >= needRepeats) return true
                    }
                }
                i++
            }
        }
        return false
    }

    fun parse(reply: String, requested: List<SpeechBubble>): List<SpeechBubble> {
        val cleaned = extractJsonArray(reply)
        val entries = json.decodeFromString<List<Translation>>(cleaned)
        require(entries.size == requested.size && entries.all { it.ru.isNotBlank() })
        val byId = entries.associateBy { it.id }
        require(byId.keys == requested.map { it.id }.toSet())
        return requested.map { it.copy(ru = byId.getValue(it.id).ru.trim()) }
    }

    private fun extractJsonArray(raw: String): String {
        var s = raw.trim()
        // Defensively strip any leaked reasoning block if a non-GBNF backend emitted one.
        val thinkEnd = s.indexOf("</think>")
        if (thinkEnd >= 0) s = s.substring(thinkEnd + "</think>".length).trim()
        val channelEnd = s.indexOf("<channel|>")
        if (channelEnd >= 0) s = s.substring(channelEnd + "<channel|>".length).trim()
        // Strip markdown code fences if present.
        if (s.startsWith("```")) {
            s = s.substringAfter('\n', s).substringBeforeLast("```").trim()
        }
        val start = s.indexOf('[')
        val end = s.lastIndexOf(']')
        return if (start >= 0 && end > start) s.substring(start, end + 1) else s
    }

    fun translate(bubbles: List<SpeechBubble>, generate: (List<SpeechBubble>) -> String): List<SpeechBubble> =
        translate(bubbles, retryGenerate = null, generate = generate)

    private val nonWordRegex = Regex("[^\\p{L}\\p{Nd}]+")

    private fun normalizeSourceText(text: String): String =
        text.lowercase().replace(nonWordRegex, "")

    private fun tokenizeWords(text: String): List<String> =
        text.lowercase().split(nonWordRegex).filter { it.isNotEmpty() }

    /**
     * Detect adjacent bubbles whose originals are genuinely distinct (normalized `src[i] != src[i+1]`,
     * both >= 4 chars), yet whose Russian translations collapsed into near-identical cloned sentences
     * (token Jaccard >= 0.72 or >= 80% word containment, length >= 12 chars) — e.g. when an LLM fuses
     * a split sentence into Box A and then repeats it verbatim in Box B.
     * Returns 0-based indices of all colliding bubbles.
     */
    fun findDuplicateAdjacentBubbles(sources: List<String>, translated: List<String>): Set<Int> {
        val count = minOf(sources.size, translated.size)
        if (count < 2) return emptySet()
        val flagged = mutableSetOf<Int>()
        for (i in 0 until count - 1) {
            val srcA = normalizeSourceText(sources[i])
            val srcB = normalizeSourceText(sources[i + 1])
            if (srcA.length < 4 || srcB.length < 4 || srcA == srcB) continue

            val ruA = translated[i].trim()
            val ruB = translated[i + 1].trim()
            if (ruA.length < 12 || ruB.length < 12) continue

            val tokensA = tokenizeWords(ruA)
            val tokensB = tokenizeWords(ruB)
            if (tokensA.isEmpty() || tokensB.isEmpty()) continue
            if (tokensA.sumOf { it.length } < 10 || tokensB.sumOf { it.length } < 10) continue

            val setA = tokensA.toSet()
            val setB = tokensB.toSet()
            val overlap = setA.count { it in setB }
            val union = setA.size + setB.size - overlap
            val jaccard = if (union == 0) 0.0 else overlap.toDouble() / union
            val minSize = minOf(setA.size, setB.size)
            val containment = if (minSize == 0) 0.0 else overlap.toDouble() / minSize

            if (jaccard >= 0.72 || (minSize >= 3 && containment >= 0.80)) {
                flagged.add(i)
                flagged.add(i + 1)
            }
        }
        return flagged
    }

    /**
     * Translate a batch of bubbles, falling back to per-bubble decode on malformed JSON,
     * retrying colliding adjacent duplicate bubbles individually (so they cannot steal each other's
     * words again), and retrying bubbles that exhibit degenerate repetition loops once via [retryGenerate].
     */
    fun translate(
        bubbles: List<SpeechBubble>,
        retryGenerate: ((List<SpeechBubble>) -> String)?,
        generate: (List<SpeechBubble>) -> String
    ): List<SpeechBubble> {
        if (bubbles.isEmpty()) return emptyList()
        val translatable = bubbles.filter { isTranslatableBubbleText(it.original) }
        if (translatable.isEmpty()) {
            return bubbles.map { it.copy(ru = it.original.trim()) }
        }
        val translatedMap = translateTranslatableBatch(translatable, retryGenerate, generate).associateBy { it.id }
        return bubbles.map { b -> translatedMap[b.id] ?: b.copy(ru = b.original.trim()) }
    }

    private fun translateTranslatableBatch(
        bubbles: List<SpeechBubble>,
        retryGenerate: ((List<SpeechBubble>) -> String)?,
        generate: (List<SpeechBubble>) -> String
    ): List<SpeechBubble> {
        val reply = generate(bubbles)
        val initial = try {
            parse(reply, bubbles)
        } catch (_: IllegalArgumentException) {
            require(bubbles.size > 1) { "Не удалось разобрать перевод реплики" }
            bubbles.map { bubble ->
                val one = listOf(bubble)
                parse(generate(one), one).single()
            }
        }
        if (retryGenerate == null) return initial

        val duplicateIndices = findDuplicateAdjacentBubbles(
            sources = initial.map { it.original },
            translated = initial.map { it.ru }
        )
        val loopedIndices = initial.indices.filter { hasRepetitionLoop(initial[it].ru) }.toSet()
        if (duplicateIndices.isEmpty() && loopedIndices.isEmpty()) return initial

        val retriedById = mutableMapOf<Int, SpeechBubble>()

        // 1. Retry colliding adjacent duplicate bubbles INDIVIDUALLY so neither can see or clone the neighbor!
        for (idx in duplicateIndices.sorted()) {
            val one = listOf(initial[idx].copy(ru = ""))
            val retried = try {
                parse(retryGenerate(one), one).single()
            } catch (e: CancellationException) {
                throw e
            } catch (e: MemoryPressureException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            retried?.let { retriedById[it.id] = it }
        }

        // 2. Retry remaining repetition-loop bubbles together once (with single-bubble fallback on parse error).
        val loopedOnly = (loopedIndices - duplicateIndices).sorted().map { initial[it].copy(ru = "") }
        if (loopedOnly.isNotEmpty()) {
            val loopedResults = try {
                parse(retryGenerate(loopedOnly), loopedOnly).associateBy { it.id }
            } catch (e: CancellationException) {
                throw e
            } catch (e: MemoryPressureException) {
                throw e
            } catch (_: Throwable) {
                if (loopedOnly.size > 1) {
                    loopedOnly.mapNotNull { b ->
                        try {
                            parse(retryGenerate(listOf(b)), listOf(b)).single()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: MemoryPressureException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                    }.associateBy { it.id }
                } else {
                    emptyMap()
                }
            }
            retriedById.putAll(loopedResults)
        }

        if (retriedById.isEmpty()) return initial
        return initial.mapIndexed { idx, item ->
            val replacement = retriedById[item.id] ?: return@mapIndexed item
            if (idx in duplicateIndices) {
                if (replacement.ru.isNotBlank() && !hasRepetitionLoop(replacement.ru)) replacement else item
            } else {
                if (!hasRepetitionLoop(replacement.ru) || replacement.ru.length < item.ru.length) replacement else item
            }
        }
    }
}

