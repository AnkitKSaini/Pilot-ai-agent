package ai.gamepilot.companion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Runs Google's bundled ML Kit text recognizer locally on the phone.
 * No screenshot is uploaded to Google by this class. Diagnostics contain
 * OCR metadata only (dimensions, counts and short recognized-token preview).
 */
object WordSearchOcrScanner {
    fun scan(frameBytes: ByteArray): JSONObject {
        val bitmap = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
            ?: return diagnosticOnly("image-decode-failed", null, null, 0, 0, 0, null, "Screenshot bytes could not be decoded.")
        val width = bitmap.width
        val height = bitmap.height
        if (width < 200 || height < 200) {
            bitmap.recycle()
            return diagnosticOnly("image-too-small", width, height, 0, 0, 0, null, "Decoded screenshot is smaller than 200x200.")
        }

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = Tasks.await(recognizer.process(image), 15, TimeUnit.SECONDS)
            val elements = JSONArray()
            val tokenPreview = JSONArray()
            var singleLetterCount = 0
            var multiCharacterCount = 0
            var lowConfidenceCount = 0
            var minConfidence = 1.0
            val singleLetterBoxes = mutableListOf<Triple<Double, Double, Double>>()
            result.textBlocks.forEach { block ->
                block.lines.forEach lineLoop@ { line ->
                    line.elements.forEach elementLoop@ { element ->
                        val box = element.boundingBox ?: return@elementLoop
                        val text = element.text.trim()
                        val confidence = element.confidence?.toDouble() ?: 0.0
                        if (text.isBlank()) return@elementLoop
                        if (text.length == 1 && text[0].isLetter()) {
                            singleLetterCount++
                            singleLetterBoxes.add(Triple(
                                (box.top + box.bottom) / 2.0 / height,
                                (box.left + box.right) / 2.0 / width,
                                (box.bottom - box.top).toDouble() / height
                            ))
                        }
                        if (text.length > 1) multiCharacterCount++
                        if (confidence < 0.88) lowConfidenceCount++
                        minConfidence = minOf(minConfidence, confidence)
                        if (tokenPreview.length() < 24) tokenPreview.put(text.take(20))
                        elements.put(JSONObject()
                            .put("text", text)
                            .put("left", (box.left.toDouble() / width).coerceIn(0.0, 1.0))
                            .put("top", (box.top.toDouble() / height).coerceIn(0.0, 1.0))
                            .put("right", (box.right.toDouble() / width).coerceIn(0.0, 1.0))
                            .put("bottom", (box.bottom.toDouble() / height).coerceIn(0.0, 1.0))
                            .put("confidence", confidence)
                            .put("contrast", estimateContrast(bitmap, box)))
                    }
                }
            }
            val level = Regex("(?i)LEVEL\\s*#?\\s*(\\d{1,5})")
                .find(result.text)?.groupValues?.getOrNull(1)
            val rowTolerance = max(0.004, (singleLetterBoxes.map { it.third }.sorted().let { heights ->
                if (heights.isEmpty()) 0.0 else heights[heights.size / 2]
            }) * 0.85)
            val rowGroups = mutableListOf<MutableList<Triple<Double, Double, Double>>>()
            singleLetterBoxes.sortedBy { it.first }.forEach { cell ->
                val matching = rowGroups.firstOrNull { group ->
                    kotlin.math.abs(group.map { it.first }.average() - cell.first) <= rowTolerance
                }
                if (matching == null) rowGroups.add(mutableListOf(cell)) else matching.add(cell)
            }
            val rowCellCounts = JSONArray()
            rowGroups.forEach { group -> rowCellCounts.put(group.size) }
            val diagnostics = JSONObject()
                .put("status", "ocr-completed")
                .put("estimatedGridRows", rowGroups.size)
                .put("estimatedGridColumns", rowGroups.maxOfOrNull { it.size } ?: 0)
                .put("rowCellCounts", rowCellCounts)
                .put("width", width)
                .put("height", height)
                .put("elementCount", elements.length())
                .put("singleLetterCount", singleLetterCount)
                .put("multiCharacterCount", multiCharacterCount)
                .put("lowConfidenceCount", lowConfidenceCount)
                .put("minimumConfidence", minConfidence)
                .put("levelDetected", level != null)
                .put("tokenPreview", tokenPreview)
            JSONObject()
                .put("width", width)
                .put("height", height)
                .put("level", level ?: JSONObject.NULL)
                .put("lines", elements)
                .put("diagnostics", diagnostics)
        } catch (error: Exception) {
            diagnosticOnly("ocr-error", width, height, 0, 0, 0, null,
                error.message ?: "ML Kit recognition failed.")
        } finally {
            recognizer.close()
            bitmap.recycle()
        }
    }

    private fun diagnosticOnly(
        status: String, width: Int?, height: Int?, elements: Int,
        singleLetters: Int, multiCharacter: Int, level: String?, reason: String
    ): JSONObject {
        val diagnostics = JSONObject()
            .put("status", status)
            .put("elementCount", elements)
            .put("singleLetterCount", singleLetters)
            .put("multiCharacterCount", multiCharacter)
            .put("levelDetected", level != null)
            .put("reason", reason)
        if (width != null) diagnostics.put("width", width)
        if (height != null) diagnostics.put("height", height)
        return JSONObject()
            .put("width", width ?: JSONObject.NULL)
            .put("height", height ?: JSONObject.NULL)
            .put("level", level ?: JSONObject.NULL)
            .put("lines", JSONArray())
            .put("diagnostics", diagnostics)
    }

    /**
     * Measures local foreground/background contrast inside an OCR word box.
     * The backend accepts only clearly dark/high-contrast active labels or
     * very faded labels. Mid-range values are deliberately rejected.
     */
    private fun estimateContrast(bitmap: Bitmap, source: Rect): Double {
        val left = source.left.coerceIn(0, bitmap.width - 1)
        val top = source.top.coerceIn(0, bitmap.height - 1)
        val right = source.right.coerceIn(left + 1, bitmap.width)
        val bottom = source.bottom.coerceIn(top + 1, bitmap.height)
        val sampleStep = max(1, minOf(right - left, bottom - top) / 18)
        val luminance = ArrayList<Int>()
        var y = top
        while (y < bottom) {
            var x = left
            while (x < right) {
                val pixel = bitmap.getPixel(x, y)
                val red = (pixel shr 16) and 0xFF
                val green = (pixel shr 8) and 0xFF
                val blue = pixel and 0xFF
                luminance.add((0.2126 * red + 0.7152 * green + 0.0722 * blue).toInt())
                x += sampleStep
            }
            y += sampleStep
        }
        if (luminance.size < 5) return 0.0
        luminance.sort()
        val median = luminance[luminance.size / 2]
        val low = luminance[(luminance.size * 10 / 100).coerceIn(0, luminance.lastIndex)]
        val high = luminance[(luminance.size * 90 / 100).coerceIn(0, luminance.lastIndex)]
        return max(median - low, high - median).toDouble()
    }
}