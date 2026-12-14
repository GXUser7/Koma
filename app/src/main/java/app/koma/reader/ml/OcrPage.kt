package app.koma.reader.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException

/**
 * Staged Burst-OCR runner: loads ComicDetector once across a burst of pages, closes it,
 * then loads Manga-OCR (or ML Kit TextRecognizer) once across all detected crops and closes it.
 * All bitmaps are bounded tiles so 20,000px webtoons never allocate a full-page bitmap.
 */
internal class OcrPage(
    private val app: Context,
    private val detectorDir: File,
    private val japanese: File?,
    private val language: String
) : AutoCloseable {
    private var detection = Onnx.open(File(detectorDir, "comic-text-detector.onnx"))
    private var released = false

    private data class DetectedScan(val file: File, val width: Int, val height: Int, val boxes: List<Box>)

    suspend fun scan(
        file: File,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)? = null
    ): TranslatedPage = scanBurst(listOf(file), onProgress = onProgress).single()

    @Suppress("DEPRECATION")
    suspend fun scanBurst(
        files: List<File>,
        onPageReady: (suspend (index: Int, page: TranslatedPage) -> Unit)? = null,
        onProgress: ((stage: String, done: Int, total: Int) -> Unit)? = null
    ): List<TranslatedPage> {
        if (files.isEmpty()) return emptyList()
        // Pass 1: Detect boxes for all pages in the burst using ONE ComicDetector session.
        val detected = ArrayList<DetectedScan>(files.size)
        try {
            val detector = ComicDetector(detection)
            for ((fileIdx, file) in files.withIndex()) {
                currentCoroutineContext().ensureActive()
                onProgress?.invoke("detect", fileIdx, files.size)
                val source = requireNotNull(BitmapRegionDecoder.newInstance(file.path, false)) {
                    "Формат страницы не поддерживается"
                }
                try {
                    val boxes = detectWith(detector, source)
                    detected.add(DetectedScan(file, source.width, source.height, boxes))
                } finally {
                    source.recycle()
                }
            }
        } finally {
            // Free 95 MB detector before opening 134 MB Manga-OCR or ML Kit.
            close()
        }

        // Pass 2: Recognize all crops across the burst using ONE OCR session.
        val results = ArrayList<TranslatedPage>(detected.size)
        val hasAnyBoxes = detected.any { it.boxes.isNotEmpty() }
        if (!hasAnyBoxes) {
            for ((idx, scan) in detected.withIndex()) {
                val page = TranslatedPage(scan.width, scan.height, language, emptyList())
                results.add(page)
                onPageReady?.invoke(idx, page)
            }
            return results
        }

        suspend fun recognizeAll(recognize: suspend (Bitmap) -> String) {
            for ((idx, scan) in detected.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (scan.boxes.isEmpty()) {
                    val page = TranslatedPage(scan.width, scan.height, language, emptyList())
                    results.add(page)
                    onPageReady?.invoke(idx, page)
                    continue
                }
                val source = requireNotNull(BitmapRegionDecoder.newInstance(scan.file.path, false)) {
                    "Формат страницы не поддерживается"
                }
                try {
                    val bubbles = mutableListOf<SpeechBubble>()
                    val width = scan.width.toFloat()
                    val height = scan.height.toFloat()
                    val totalBoxes = scan.boxes.size
                    for ((boxIdx, box) in scan.boxes.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        onProgress?.invoke("ocr", boxIdx + 1, totalBoxes)
                        source.withTile(box) { crop ->
                            val text = recognize(crop).trim()
                            if (text.isNotEmpty()) {
                                bubbles.add(SpeechBubble(
                                    bubbles.size, box.x0 / width, box.y0 / height, box.x1 / width, box.y1 / height,
                                    edgeColor(crop.width, crop.height, crop::getPixel), text
                                ))
                            }
                        }
                    }
                    val page = TranslatedPage(scan.width, scan.height, language, bubbles)
                    results.add(page)
                    onPageReady?.invoke(idx, page)
                } finally {
                    source.recycle()
                }
            }
        }

        if (japanese != null) {
            Onnx.open(File(japanese, "encoder_int8.onnx")).use { encoder ->
                Onnx.open(File(japanese, "decoder_int8.onnx")).use { decoder ->
                    val ocr = JapaneseOcr(japanese, encoder, decoder)
                    val side = JapaneseOcr.SIDE
                    val pixels = IntArray(side * side)
                    recognizeAll { crop ->
                        val scaled = Bitmap.createScaledBitmap(crop, side, side, true)
                        try {
                            scaled.getPixels(pixels, 0, side, 0, 0, side, side)
                            ocr.read(pixels)
                        } finally {
                            if (scaled !== crop) scaled.recycle()
                        }
                    }
                }
            }
        } else {
            val recognizer = when (language) {
                "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
                "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            }
            recognizer.use {
                ensureRecognizerInstalled(it)
                recognizeAll { crop ->
                    // Pad tight crops with a white border & upscale tiny bubbles (<48px) for ML Kit v2 accuracy.
                    val prepared = padForMlKit(crop)
                    try {
                        // ML Kit retains the bitmap until its Task completes, including after user cancellation.
                        val raw = withContext(NonCancellable) {
                            recognizer.process(InputImage.fromBitmap(prepared, 0)).await().text
                        }
                        cleanOcrText(raw, language)
                    } finally {
                        prepared.recycle()
                    }
                }
            }
        }
        return results
    }

    private fun padForMlKit(crop: Bitmap): Bitmap {
        val scale = if (minOf(crop.width, crop.height) < 48) 2 else 1
        val targetW = crop.width * scale
        val targetH = crop.height * scale
        val pad = 16
        val out = Bitmap.createBitmap(targetW + pad * 2, targetH + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.WHITE)
        val src = Rect(0, 0, crop.width, crop.height)
        val dst = Rect(pad, pad, pad + targetW, pad + targetH)
        canvas.drawBitmap(crop, src, dst, null)
        return out
    }

    // Sideloaded APKs do not benefit from install-time Play Store prefetch.
    // Wait for the module before scanning so a pending download cannot cache empty OCR.
    private suspend fun ensureRecognizerInstalled(recognizer: TextRecognizer) {
        val installer = ModuleInstall.getClient(app)
        if (installer.areModulesAvailable(recognizer).await().areModulesAvailable()) return
        val installed = CompletableDeferred<Unit>()
        val listener = InstallStatusListener { update ->
            when (update.installState) {
                InstallState.STATE_COMPLETED -> installed.complete(Unit)
                InstallState.STATE_CANCELED, InstallState.STATE_FAILED ->
                    installed.completeExceptionally(IOException("Ошибка модуля OCR · ${update.errorCode}"))
            }
        }
        val request = ModuleInstallRequest.newBuilder().addApi(recognizer).setListener(listener).build()
        try {
            val result = installer.installModules(request).await()
            if (!result.areModulesAlreadyInstalled()) {
                withTimeoutOrNull(300_000L) { installed.await() }
                    ?: throw IOException("Google Play ещё загружает OCR · повтори позже")
            }
        } finally {
            installer.unregisterListener(listener)
        }
    }

    private suspend fun detectWith(detector: ComicDetector, source: BitmapRegionDecoder): List<Box> {
        val all = mutableListOf<Box>()
        for (tile in tiles(source.width, source.height)) {
            currentCoroutineContext().ensureActive()
            source.withTile(tile) { bitmap ->
                val pixels = IntArray(bitmap.width * bitmap.height)
                bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
                all.addAll(detector.detectPixels(tile, pixels, bitmap.width, bitmap.height))
            }
        }
        return readingOrder(all, rtl = language == "ja")
    }

    override fun close() {
        if (!released) {
            released = true
            detection.close()
        }
    }

    private inline fun BitmapRegionDecoder.withTile(box: Box, block: (Bitmap) -> Unit) {
        val options = BitmapFactory.Options().apply {
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inSampleSize = 1
            while (maxOf(box.width, box.height) / inSampleSize > 2048) inSampleSize *= 2
        }
        val rect = Rect(box.x0, box.y0, box.x1, box.y1)
        val bitmap = requireNotNull(decodeRegion(rect, options)) { "Не удалось прочесть фрагмент страницы" }
        try {
            block(bitmap)
        } finally {
            bitmap.recycle()
        }
    }
}

