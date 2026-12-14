package app.koma.reader.ml

import kotlinx.serialization.Serializable

/** Bounds are relative to the original scan. All colours are opaque sRGB ARGB. */
@Serializable
data class SpeechBubble(
    val id: Int,
    val left: Float, val top: Float, val right: Float, val bottom: Float,
    val color: Int,
    val original: String,
    val ru: String = ""
) {
    val polygon: List<Float> get() = listOf(left, top, right, top, right, bottom, left, bottom)
}

@Serializable
data class TranslatedPage(
    val width: Int,
    val height: Int,
    val language: String,
    val bubbles: List<SpeechBubble>,
    /** Empty while OCR has finished but translation has not. */
    val profile: String = ""
)

/** Per-manga glossary entry injected into the cached static translation prefix. */
data class GlossaryTerm(val source: String, val target: String, val note: String = "")

/** Context passed to the translator for coherent, manga-aware localization. */
data class TranslationContext(
    val mangaKey: String = "",
    val title: String = "",
    val genres: List<String> = emptyList(),
    val glossary: List<GlossaryTerm> = emptyList(),
    val previousLines: List<Pair<String, String>> = emptyList()
)

/** Live per-stage translation state observed by Reader UI (Exception-Based UX). */
sealed class TranslationStatus {
    data object Idle : TranslationStatus()
    data class ModelMissing(
        val profileId: String,
        val modelName: String,
        val sizeBytes: Long,
        val pageIndex: Int
    ) : TranslationStatus()
    data class ModelIncomplete(
        val profileId: String,
        val modelName: String,
        val percent: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val pageIndex: Int
    ) : TranslationStatus()
    data class DownloadingModel(
        val profileId: String,
        val modelName: String,
        val percent: Int,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val pageIndex: Int
    ) : TranslationStatus()
    data class LoadingModel(
        val modelName: String,
        val backendLabel: String,
        val pageIndex: Int,
        val startedAtMs: Long = System.currentTimeMillis()
    ) : TranslationStatus()
    data class DetectingText(
        val pageIndex: Int,
        val startedAtMs: Long = System.currentTimeMillis()
    ) : TranslationStatus()
    data class RecognizingOcr(
        val done: Int,
        val total: Int,
        val pageIndex: Int,
        val startedAtMs: Long = System.currentTimeMillis()
    ) : TranslationStatus()
    data class Translating(
        val modelName: String,
        val backendLabel: String,
        val bubbleCount: Int,
        val generatedTokens: Int = 0,
        val pageIndex: Int,
        val phaseLabel: String = "Перевожу",
        val startedAtMs: Long = System.currentTimeMillis(),
        val isPrefetch: Boolean = false
    ) : TranslationStatus()
    data class Error(
        val title: String,
        val message: String,
        val profileId: String,
        val pageIndex: Int
    ) : TranslationStatus()
    data class Done(
        val bubbleCount: Int,
        val fromCache: Boolean,
        val pageIndex: Int
    ) : TranslationStatus()
}

data class PrefetchStatus(
    val chapterKey: String = "",
    val activePage: Int? = null,
    val inFlightPage: Int? = null,
    val prefetchingPage: Int? = null,
    val prefetchStage: String = "",
    val cachedPages: Int = 0,
    val totalPages: Int = 0
)

enum class ModelFamily { OCR, HYMT, HYMT_7B, PLAMO3, GEMMA4 }

data class AiModelSpec(
    val id: String,
    val name: String,
    val bytes: Long,
    val kind: String = "ONNX",
    val minRamGb: Double = 0.0,
    val estRamGb: Double = 0.5,
    val note: String = "",
    val isTranslator: Boolean = false,
    val isLiteRt: Boolean = false,
    val family: ModelFamily = ModelFamily.OCR
)

data class ModelState(
    val downloaded: Long = 0,
    val installed: Boolean = false,
    val running: Boolean = false,
    val error: String? = null
)

internal data class ModelFile(val path: String, val bytes: Long, val sha256: String) {
    val name get() = path.substringAfterLast('/')
}

internal class Bundle(
    val spec: AiModelSpec,
    private val repo: String,
    private val commit: String,
    vararg val files: ModelFile
) {
    fun url(file: ModelFile) = "https://huggingface.co/$repo/resolve/$commit/${file.path}"
}

/** Migrate legacy profile IDs from older installs cleanly to the new catalog. */
fun normalizeProfile(id: String): String = when (id) {
    "fast", "litert_gemma4_e4b", "litert_gemma4_e2b",
    "plamo3_2b", "hymt3_7b", "litert_hymt3", "hymt3" -> id
    "litert_qwen35_4b", "gemma" -> "litert_gemma4_e2b"
    "qwen", "qwen35_2b", "qwen35_4b", "qwen35_abliterated" -> "plamo3_2b"
    "hymt2", "nllb" -> "hymt3"
    "litert_hymt2", "litert_qwen35_2b" -> "litert_hymt3"
    else -> "litert_hymt3"
}

/** Ordered list of selectable translation profiles (UI + validation). */
val translatorProfiles: List<String> = listOf(
    "litert_gemma4_e4b",
    "litert_gemma4_e2b",
    "plamo3_2b",
    "hymt3_7b",
    "litert_hymt3",
    "hymt3",
    "fast"
)

fun modelSpecOrNull(id: String): AiModelSpec? = manifest[normalizeProfile(id)]?.spec

// HF LFS hashes are digests of raw files, not Git object IDs. All entries below are ungated.
internal val manifest: Map<String, Bundle> = listOf(
    Bundle(
        AiModelSpec(
            id = "detector",
            name = "Comic Text Detector",
            bytes = 94_669_756L,
            kind = "ONNX",
            estRamGb = 0.20,
            note = "Поиск баблов · все языки"
        ),
        "kuanhusn/mangayaku-onnx-int8",
        "ab0139dc5dbbb50a41ab89bd40b4697296f8519e",
        ModelFile("comic-text-detector.onnx", 94_669_756L, "1a86ace74961413cbd650002e7bb4dcec4980ffa21b2f19b86933372071d718f")
    ),
    Bundle(
        AiModelSpec(
            id = "mangaocr",
            name = "Manga OCR · JA",
            bytes = 88_720_502L + 44_940_527L + 30_216L,
            kind = "ONNX int8",
            estRamGb = 0.35,
            note = "Японский вертикальный текст и фуригана"
        ),
        "kuanhusn/mangayaku-onnx-int8",
        "ab0139dc5dbbb50a41ab89bd40b4697296f8519e",
        ModelFile("encoder_int8.onnx", 88_720_502L, "57e72eedf7b3b21ba986e8d6b66b2ea1ee6b77e4f8cb066bc95e8aad8db3bd61"),
        ModelFile("decoder_int8.onnx", 44_940_527L, "681c79789d4a92e47ffdb4e715c1c35c5476284a05d53e1ee5a8998c28ff3878"),
        ModelFile("vocab.txt", 30_216L, "5cb5c5586d98a2f331d9f8828e4586479b0611bfba5d8c3b6dadffc84d6a36a3")
    ),
    Bundle(
        AiModelSpec(
            id = "litert_gemma4_e4b",
            name = "Gemma 4 · E4B (GPU LiteRT)",
            bytes = 3_659_530_240L,
            kind = "LiteRT-LM · GPU/CPU",
            minRamGb = 10.0,
            estRamGb = 3.5,
            note = "Флагманский быстрый GPU · 12–16 ГБ",
            isTranslator = true,
            isLiteRt = true,
            family = ModelFamily.GEMMA4
        ),
        "litert-community/gemma-4-E4B-it-litert-lm",
        "f254b5ba6e36f7d89cc7892e268e9877bc20f0a0",
        ModelFile("gemma-4-E4B-it.litertlm", 3_659_530_240L, "0b2a8980ce155fd97673d8e820b4d29d9c7d99b8fa6806f425d969b145bd52e0")
    ),
    Bundle(
        AiModelSpec(
            id = "litert_gemma4_e2b",
            name = "Gemma 4 · E2B (GPU LiteRT)",
            bytes = 2_588_147_712L,
            kind = "LiteRT-LM · GPU/CPU",
            minRamGb = 7.5,
            estRamGb = 2.1,
            note = "Быстрый GPU для 8 ГБ · 3.50/5",
            isTranslator = true,
            isLiteRt = true,
            family = ModelFamily.GEMMA4
        ),
        "litert-community/gemma-4-E2B-it-litert-lm",
        "0cf3bf1bda4b23e529296ca85ea8ba97807e027c",
        ModelFile("gemma-4-E2B-it.litertlm", 2_588_147_712L, "181938105e0eefd105961417e8da75903eacda102c4fce9ce90f50b97139a63c")
    ),
    Bundle(
        AiModelSpec(
            id = "plamo3_2b",
            name = "PLaMo-3 · 2B (JA/EN)",
            bytes = 1_807_203_040L,
            kind = "GGUF Q4_K_M · GPU/CPU",
            minRamGb = 6.0,
            estRamGb = 2.2,
            note = "Живой перевод манги · 1.68 ГБ · 6–8+ ГБ",
            isTranslator = true,
            isLiteRt = false,
            family = ModelFamily.PLAMO3
        ),
        "pfnet/plamo-3-translate-2b-GGUF",
        "784723518cc5a92bdca184a79b4b9934c9543b2d",
        ModelFile("plamo-3-translate-2b-Q4_K_M.gguf", 1_807_203_040L, "1ffd9073afcc70e35ccc942428aa2b73d7aa2b9ea779bf504b775369e0276c13")
    ),
    Bundle(
        AiModelSpec(
            id = "hymt3_7b",
            name = "Hy-MT3 · 7B (Макс. качество)",
            bytes = 5_145_531_232L,
            kind = "GGUF Q4_K_M · GPU/CPU",
            minRamGb = 11.0,
            estRamGb = 5.5,
            note = "Студийный перевод 4.53/5 · 12–16 ГБ · Adreno / ночной предперевод",
            isTranslator = true,
            family = ModelFamily.HYMT_7B
        ),
        "tencent/Hy-MT3-7B-GGUF",
        "4447cb3fa166b0a9b7219fe942a7fa979ac46423",
        ModelFile("Hy-MT3-7B-Q4_K_M.gguf", 5_145_531_232L, "e08a5098918c6615e1a84fbe714637237bfdc832e17761bdde4bb65878eb17c9")
    ),
    Bundle(
        AiModelSpec(
            id = "litert_hymt3",
            name = "Hy-MT3 · GPU (LiteRT)",
            bytes = 1_827_115_008L,
            kind = "LiteRT-LM int8 · GPU/CPU",
            minRamGb = 6.0,
            estRamGb = 2.1,
            note = "Быстрый GPU без нагрева · 3.85/5 · 6–8+ ГБ",
            isTranslator = true,
            isLiteRt = true,
            family = ModelFamily.HYMT
        ),
        "litert-community/Hy-MT3-1.8B",
        "e5979123dc5c341fe7a1247585aa62109ee3b92b",
        ModelFile("Hy-MT3-1.8B_int8.litertlm", 1_827_115_008L, "3f85ee21ad6b1b86991a5510ec4669098cea54763a9c46b6aad4d8936d265963")
    ),
    Bundle(
        AiModelSpec(
            id = "hymt3",
            name = "Hy-MT3 · 1.8B (GGUF)",
            bytes = 1_348_432_160L,
            kind = "GGUF Q4_K_M · GPU/CPU",
            minRamGb = 6.0,
            estRamGb = 1.6,
            note = "Vulkan GPU / CPU для любых телефонов · 3.85/5 · 6+ ГБ",
            isTranslator = true,
            family = ModelFamily.HYMT
        ),
        "tencent/Hy-MT3-1.8B-GGUF",
        "02969629feae5b30a9c084179517a5de188f8862",
        ModelFile("Hy-MT3-1.8B-Q4_K_M.gguf", 1_348_432_160L, "bae6e591103654ff43ef0de7d1492f6e6df1f955505f6bb2cc52e86fc399a942")
    )
).associateBy { it.spec.id }

