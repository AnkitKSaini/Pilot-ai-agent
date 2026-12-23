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
 * No screenshot is uploaded to Google by this class.
 */
object WordSearchOcrScanner {
    fun scan(frameBytes: ByteArray): JSONObject? {
        val bitmap = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size) ?: return null
        val width = bitmap.width
        val height = bitmap.height
        if (width < 200 || height < 200) {
            bitmap.recycle()
            return null
        }

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val image = InputImage.fromBitmap(bitmap, 0)
            val result = Tasks.await(recognizer.process(image), 15, TimeUnit.SECONDS)
            val elements = JSONArray()
            result.textBlocks.forEach { block ->
                block.lines.forEach lineLoop@ { line ->
                    line.elements.forEach elementLoop@ { element ->
                        val box = element.boundingBox ?: return@elementLoop
                        val text = element.text.trim()
                        val confidence = element.confidence?.toDouble() ?: 0.0
                        if (text.isBlank() || confidence < 0.88) return@elementLoop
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
            if (elements.length() < 6) return null

            val level = Regex("(?i)LEVEL\\s*#?\\s*(\\d{1,5})")
                .find(result.text)?.groupValues?.getOrNull(1)
            JSONObject()
                .put("width", width)
                .put("height", height)
                .put("level", level ?: JSONObject.NULL)
                .put("lines", elements)
        } finally {
            recognizer.close()
            bitmap.recycle()
        }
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
