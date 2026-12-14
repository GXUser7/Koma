package app.koma.reader.ml

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/**
 * Manual host integration check. Use desktop ONNX Runtime, model files and a real
 * Japanese manga page. Never substitute CPU test doubles or package weights.
 */
object LiveModels {
    @JvmStatic
    fun main(args: Array<String>) = runBlocking {
        require(args.size == 3) { "LiveModels <models> <scan> <output.json>" }
        val folder = File(args[0])
        val image = requireNotNull(ImageIO.read(File(args[1])))
        val out = File(args[2])
        val w = image.width
        val h = image.height
        val boxes = Onnx.open(File(folder, "comic-text-detector.onnx")).use { session ->
            val detector = ComicDetector(session)
            val detected = tiles(w, h).flatMap { tile ->
                detector.detect(tile, tile.width, tile.height) { y, row ->
                    image.getRGB(tile.x0, tile.y0 + y, tile.width, 1, row, 0, tile.width)
                }
            }
            readingOrder(detected, rtl = true)
        }
        println("Comic Text Detector: $w x $h, ${boxes.size} blocks")
        check(boxes.isNotEmpty())
        Stages.process(
            cached = null, language = "ja", profile = "nllb",
            open = { Onnx.open(File(folder, "encoder_int8.onnx")) },
            recognize = { encoder ->
                Onnx.open(File(folder, "decoder_int8.onnx")).use { decoder ->
                    val ocr = JapaneseOcr(folder, encoder, decoder)
                    val lines = boxes.mapIndexed { i, box ->
                        val crop = image.getSubimage(box.x0, box.y0, box.width, box.height)
                        val side = JapaneseOcr.SIDE
                        val scaled = BufferedImage(side, side, BufferedImage.TYPE_INT_RGB)
                        val graphics = scaled.createGraphics()
                        try {
                            graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
                            graphics.drawImage(crop, 0, 0, side, side, null)
                        } finally {
                            graphics.dispose()
                        }
                        val text = ocr.read(scaled.getRGB(0, 0, side, side, null, 0, side))
                        check(text.isNotBlank())
                        SpeechBubble(i, box.x0.toFloat() / w, box.y0.toFloat() / h, box.x1.toFloat() / w,
                            box.y1.toFloat() / h, edgeColor(crop.width, crop.height, crop::getRGB), text)
                    }
                    TranslatedPage(w, h, "ja", lines)
                }
            },
            translate = { Nllb.translate(it, folder) },
            save = {
                out.writeText(Json.encodeToString(it))
                if (it.profile.isEmpty()) {
                    File(out.parentFile, "prompt.txt").writeText(Batch.prompt(it.language, it.bubbles, false))
                    File(out.parentFile, "batch.gbnf").writeText(Batch.grammar(it.bubbles))
                }
            }
        )
        println(out.readText())
    }
}

