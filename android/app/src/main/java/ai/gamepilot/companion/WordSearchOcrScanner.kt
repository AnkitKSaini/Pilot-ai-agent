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
            // Second-pass OCR: isolate the board from the first-pass letter geometry,
            // crop it from the original-resolution frame, enlarge it, and recognize again.
            // This recovers small glyphs missed by full-screen OCR without reading UI labels.
            var boardCropPassLetters = 0
            if (singleLetterBoxes.size >= 24) {
                val minX = singleLetterBoxes.minOf { it.second } * width
                val maxX = singleLetterBoxes.maxOf { it.second } * width
                val minY = singleLetterBoxes.minOf { it.first } * height
                val maxY = singleLetterBoxes.maxOf { it.first } * height
                val padX = ((maxX - minX) / 12.0).coerceAtLeast(width * 0.018)
                val padY = ((maxY - minY) / 14.0).coerceAtLeast(height * 0.018)
                val cropRect = Rect(
                    (minX - padX).toInt().coerceIn(0, width - 2),
                    (minY - padY).toInt().coerceIn(0, height - 2),
                    (maxX + padX).toInt().coerceIn(1, width - 1),
                    (maxY + padY).toInt().coerceIn(1, height - 1)
                )
                if (cropRect.width() >= 80 && cropRect.height() >= 80) {
                    val crop = Bitmap.createBitmap(bitmap, cropRect.left, cropRect.top, cropRect.width(), cropRect.height())
                    // A 3x crop pass gives ML Kit more pixels for small board glyphs.
                    // Keep the same scale factor when mapping crop boxes back to screen coordinates.
                    val cropScale = 3
                    val enlarged = Bitmap.createScaledBitmap(crop, crop.width * cropScale, crop.height * cropScale, true)
                    if (enlarged !== crop) crop.recycle()
                    try {
                        val cropResult = Tasks.await(
                            recognizer.process(InputImage.fromBitmap(enlarged, 0)),
                            15, TimeUnit.SECONDS
                        )
                        cropResult.textBlocks.forEach { block ->
                            block.lines.forEach { line ->
                                line.elements.forEach elementLoop@ { element ->
                                    val box = element.boundingBox ?: return@elementLoop
                                    val value = element.text.trim().uppercase()
                                    val confidence = element.confidence?.toDouble() ?: 0.0
                                    if (value.length != 1 || value[0] !in 'A'..'Z' || confidence < 0.82) return@elementLoop
                                    val left = cropRect.left + box.left / cropScale.toDouble()
                                    val top = cropRect.top + box.top / cropScale.toDouble()
                                    val right = cropRect.left + box.right / cropScale.toDouble()
                                    val bottom = cropRect.top + box.bottom / cropScale.toDouble()
                                    val originalBox = Rect(
                                        left.toInt().coerceIn(0, width - 2),
                                        top.toInt().coerceIn(0, height - 2),
                                        right.toInt().coerceIn(1, width - 1),
                                        bottom.toInt().coerceIn(1, height - 1)
                                    )
                                    if (originalBox.width() < 1 || originalBox.height() < 1) return@elementLoop
                                    elements.put(JSONObject()
                                        .put("text", value)
                                        .put("left", left / width)
                                        .put("top", top / height)
                                        .put("right", right / width)
                                        .put("bottom", bottom / height)
                                        .put("confidence", confidence)
                                        .put("contrast", estimateContrast(bitmap, originalBox)))
                                    singleLetterCount++
                                    boardCropPassLetters++
                                    singleLetterBoxes.add(Triple(
                                        (top + bottom) / 2.0 / height,
                                        (left + right) / 2.0 / width,
                                        (bottom - top) / height
                                    ))
                                }
                            }
                        }
                    } finally {
                        enlarged.recycle()
                    }
                }
            }

            val level = Regex("(?i)LEVEL\\s*#?\\s*(\\d{1,5})")
                .find(result.text)?.groupValues?.getOrNull(1)
            // ML Kit element boxes vary slightly in height across glyphs.
            // Use a wider same-row band so an 8x7 board is not split into
            // artificial 5/6/7-cell rows by small vertical OCR jitter.
            val rowTolerance = max(0.004, (singleLetterBoxes.map { it.third }.sorted().let { heights ->
                if (heights.isEmpty()) 0.0 else heights[heights.size / 2]
            }) * 1.25)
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
                .put("boardCropPassLetters", boardCropPassLetters)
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
     * Estimates actual ink-to-background contrast for an OCR word box.
     * Earlier logic measured brightness variation only inside the glyph box;
     * this now samples a narrow outside ring for the local background and
     * compares it with pixels inside the text box. The server compares these
     * values relatively across target tiles, so different screen themes work.
     */
    private fun estimateContrast(bitmap: Bitmap, source: Rect): Double {
        val left = source.left.coerceIn(1, bitmap.width - 2)
        val top = source.top.coerceIn(1, bitmap.height - 2)
        val right = source.right.coerceIn(left + 1, bitmap.width - 1)
        val bottom = source.bottom.coerceIn(top + 1, bitmap.height - 1)
        val radius = max(2, minOf(right - left, bottom - top) / 5)
        val sampleStep = max(1, minOf(right - left, bottom - top) / 16)
        val background = ArrayList<Int>()
        val inkRegion = ArrayList<Int>()

        fun luminanceAt(x: Int, y: Int): Int {
            val pixel = bitmap.getPixel(x, y)
            val red = (pixel shr 16) and 0xFF
            val green = (pixel shr 8) and 0xFF
            val blue = pixel and 0xFF
            return (0.2126 * red + 0.7152 * green + 0.0722 * blue).toInt()
        }

        var y = max(0, top - radius)
        while (y <= minOf(bitmap.height - 1, bottom + radius)) {
            var x = max(0, left - radius)
            while (x <= minOf(bitmap.width - 1, right + radius)) {
                val inTextBox = x in left until right && y in top until bottom
                if (inTextBox) inkRegion.add(luminanceAt(x, y))
                else background.add(luminanceAt(x, y))
                x += sampleStep
            }
            y += sampleStep
        }
        if (background.size < 5 || inkRegion.size < 5) return 0.0
        background.sort()
        val backgroundMedian = background[background.size / 2]
        val differences = inkRegion.map { kotlin.math.abs(it - backgroundMedian) }.sorted()
        if (differences.size < 5) return 0.0
        return differences[(differences.size * 75 / 100).coerceIn(0, differences.lastIndex)].toDouble()
    }
}