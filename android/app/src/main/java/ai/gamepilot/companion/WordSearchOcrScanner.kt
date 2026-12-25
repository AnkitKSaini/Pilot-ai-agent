package ai.gamepilot.companion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.MatOfPoint
import org.opencv.core.Rect as CvRect
import org.opencv.imgproc.Imgproc
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Runs Google's bundled ML Kit text recognizer locally on the phone.
 * No screenshot is uploaded to Google by this class. Diagnostics contain
 * OCR metadata only (dimensions, counts and short recognized-token preview).
 */
object WordSearchOcrScanner {
    private data class BoardGeometry(
        val rect: Rect,
        val centersX: List<Double>,
        val centersY: List<Double>,
        val cellWidth: Double,
        val cellHeight: Double,
        val rows: Int,
        val columns: Int,
        val coverage: Double
    )

    private data class TargetBoxGeometry(val rect: Rect, val wordCount: Int)
    private data class OpenCvGeometryResult(val geometry: BoardGeometry, val anchors: Int, val status: String)

    /**
     * Finds the compact word-list region immediately above and aligned with the
     * detected puzzle board. This is a spatial ROI, not a claim that arbitrary
     * text elsewhere on the screen belongs to the target list.
     */
    private fun detectTargetBox(
        elements: JSONArray,
        board: BoardGeometry,
        width: Int,
        height: Int
    ): TargetBoxGeometry? {
        data class WordToken(val word: String, val left: Double, val top: Double, val right: Double, val bottom: Double) {
            val cx get() = (left + right) / 2.0
            val cy get() = (top + bottom) / 2.0
        }
        val gridLeft = board.rect.left.toDouble() / width
        val gridTop = board.rect.top.toDouble() / height
        val gridRight = board.rect.right.toDouble() / width
        val gridBottom = board.rect.bottom.toDouble() / height
        val gridWidth = gridRight - gridLeft
        val gridHeight = gridBottom - gridTop
        val words = mutableListOf<WordToken>()
        for (index in 0 until elements.length()) {
            val item = elements.optJSONObject(index) ?: continue
            val raw = item.optString("text").uppercase()
            val parts = raw.split(Regex("[^A-Z]+")).filter { it.length in 2..20 }
            if (parts.isEmpty()) continue
            val left = item.optDouble("left", -1.0)
            val top = item.optDouble("top", -1.0)
            val right = item.optDouble("right", -1.0)
            val bottom = item.optDouble("bottom", -1.0)
            if (left < 0.0 || top < 0.0 || right <= left || bottom <= top) continue
            val token = WordToken(parts.first(), left, top, right, bottom)
            if (token.cy >= gridTop || token.cy < 0.02) continue
            if (token.right < gridLeft - gridWidth * 0.08 || token.left > gridRight + gridWidth * 0.08) continue
            parts.forEach { word -> words.add(token.copy(word = word)) }
        }
        if (words.size < 2 || gridWidth <= 0.0 || gridHeight <= 0.0) return null

        val groups = mutableListOf<MutableList<WordToken>>()
        words.sortedWith(compareBy<WordToken> { it.cy }.thenBy { it.cx }).forEach { token ->
            val group = groups.firstOrNull { existing ->
                val minLeft = minOf(existing.minOf { it.left }, token.left)
                val maxRight = maxOf(existing.maxOf { it.right }, token.right)
                val minTop = minOf(existing.minOf { it.top }, token.top)
                val maxBottom = maxOf(existing.maxOf { it.bottom }, token.bottom)
                val nearest = existing.minOf { other -> kotlin.math.hypot(other.cx - token.cx, other.cy - token.cy) }
                nearest <= 0.22 && maxRight - minLeft <= gridWidth * 1.18 &&
                    maxBottom - minTop <= gridHeight * 0.30
            }
            if (group == null) groups.add(mutableListOf(token)) else group.add(token)
        }

        val selected = groups.mapNotNull { group ->
            val distinct = group.map { it.word }.distinct().size
            if (distinct < 2) return@mapNotNull null
            val left = group.minOf { it.left }
            val top = group.minOf { it.top }
            val right = group.maxOf { it.right }
            val bottom = group.maxOf { it.bottom }
            val overlap = max(0.0, minOf(right, gridRight) - maxOf(left, gridLeft))
            val overlapRatio = overlap / gridWidth
            val centerX = (left + right) / 2.0
            val gap = gridTop - bottom
            if (right - left > gridWidth * 1.18 || bottom - top > gridHeight * 0.30 ||
                overlapRatio < 0.55 || centerX < gridLeft - gridWidth * 0.08 ||
                centerX > gridRight + gridWidth * 0.08 || gap !in -0.02..0.18) return@mapNotNull null
            Triple(group, distinct, distinct * 10.0 + overlapRatio * 5.0 - kotlin.math.abs(gap) * 12.0)
        }.maxByOrNull { it.third } ?: return null

        val group = selected.first
        val left = ((group.minOf { it.left } - 0.018) * width).toInt().coerceIn(0, width - 2)
        val top = ((group.minOf { it.top } - 0.018) * height).toInt().coerceIn(0, height - 2)
        val right = ((group.maxOf { it.right } + 0.018) * width).toInt().coerceIn(left + 1, width - 1)
        val bottom = ((group.maxOf { it.bottom } + 0.018) * height).toInt().coerceIn(top + 1, height - 1)
        return TargetBoxGeometry(Rect(left, top, right, bottom), selected.second)
    }
    /**
     * Stage 1 only: crop the calibrated Target Words box and OCR that crop.
     * This method deliberately does not inspect or infer the puzzle grid.
     * Returned coordinates are mapped back to the original captured frame.
     */
    fun scanTargetBox(frameBytes: ByteArray, targetRegion: Rect): JSONObject {
        val bitmap = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
            ?: return JSONObject().put("status", "image-decode-failed")
                .put("words", JSONArray()).put("message", "Screenshot could not be decoded.")
        val width = bitmap.width
        val height = bitmap.height
        val rect = Rect(
            targetRegion.left.coerceIn(0, width),
            targetRegion.top.coerceIn(0, height),
            targetRegion.right.coerceIn(0, width),
            targetRegion.bottom.coerceIn(0, height)
        )
        if (rect.width() < 40 || rect.height() < 20) {
            bitmap.recycle()
            return JSONObject().put("status", "invalid-target-crop")
                .put("words", JSONArray()).put("message", "Target Words Box crop is too small or outside the screenshot.")
        }

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val crop = Bitmap.createBitmap(bitmap, rect.left, rect.top, rect.width(), rect.height())
            val bestByWord = linkedMapOf<String, JSONObject>()
            var ocrElements = 0
            var lowConfidenceElements = 0
            try {
                // Run OCR only on the isolated target crop. Two scales improve
                // readability; duplicate words are merged by spelling and position.
                for (scale in listOf(2, 3)) {
                    val scaledWidth = (crop.width * scale).coerceAtMost(4096)
                    val scaledHeight = (crop.height * scale).coerceAtMost(4096)
                    val enlarged = Bitmap.createScaledBitmap(crop, scaledWidth, scaledHeight, true)
                    try {
                        val result = Tasks.await(
                            recognizer.process(InputImage.fromBitmap(enlarged, 0)),
                            15, TimeUnit.SECONDS
                        )
                        result.textBlocks.forEach { block ->
                            block.lines.forEach { line ->
                                line.elements.forEach elementLoop@ { element ->
                                    ocrElements++
                                    val box = element.boundingBox ?: return@elementLoop
                                    val confidence = element.confidence?.toDouble() ?: 0.0
                                    if (confidence < 0.82) {
                                        lowConfidenceElements++
                                        return@elementLoop
                                    }
                                    val words = Regex("[A-Z]{2,20}")
                                        .findAll(element.text.uppercase())
                                        .map { it.value }
                                        .distinct()
                                    val left = rect.left + box.left.toDouble() * crop.width / enlarged.width
                                    val top = rect.top + box.top.toDouble() * crop.height / enlarged.height
                                    val right = rect.left + box.right.toDouble() * crop.width / enlarged.width
                                    val bottom = rect.top + box.bottom.toDouble() * crop.height / enlarged.height
                                    words.forEach { word ->
                                        val candidate = JSONObject()
                                            .put("text", word)
                                            .put("left", (left / width).coerceIn(0.0, 1.0))
                                            .put("top", (top / height).coerceIn(0.0, 1.0))
                                            .put("right", (right / width).coerceIn(0.0, 1.0))
                                            .put("bottom", (bottom / height).coerceIn(0.0, 1.0))
                                            .put("confidence", confidence)
                                            .put("region", "target_words")
                                        val previous = bestByWord[word]
                                        if (previous == null ||
                                            confidence > previous.optDouble("confidence", 0.0)) {
                                            bestByWord[word] = candidate
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        enlarged.recycle()
                    }
                }
            } finally {
                crop.recycle()
            }

            val words = JSONArray()
            bestByWord.values.forEach { words.put(it) }
            val averageConfidence = bestByWord.values
                .map { it.optDouble("confidence", 0.0) }
                .average()
                .takeIf { it.isFinite() } ?: 0.0
            val passed = bestByWord.size >= 2 && averageConfidence >= 0.82
            JSONObject()
                .put("status", if (passed) "target-box-verified" else "target-box-needs-review")
                .put("stage", "target_words_only")
                .put("words", words)
                .put("wordCount", bestByWord.size)
                .put("averageConfidence", averageConfidence)
                .put("ocrElements", ocrElements)
                .put("lowConfidenceElements", lowConfidenceElements)
                .put("cropWidth", rect.width())
                .put("cropHeight", rect.height())
                .put("message", if (passed)
                    "Target Words Box read successfully. Puzzle Grid has not been scanned."
                else
                    "Target words were not read confidently enough. Puzzle Grid was not scanned.")
        } catch (error: Exception) {
            JSONObject().put("status", "target-ocr-error")
                .put("stage", "target_words_only")
                .put("words", JSONArray())
                .put("message", error.message ?: "Target Words OCR failed.")
        } finally {
            recognizer.close()
            bitmap.recycle()
        }
    }

    /**
     * Stage 2 only: isolate the calibrated Puzzle Grid box before OCR.
     * The target-word crop is never passed to the recognizer in this stage.
     */
    fun scanGridBox(frameBytes: ByteArray, gridRegion: Rect): JSONObject {
        val source = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
            ?: return diagnosticOnly("image-decode-failed", null, null, 0, 0, 0, null,
                "Screenshot bytes could not be decoded for Puzzle Grid scan.")
        val rect = Rect(
            gridRegion.left.coerceIn(0, source.width),
            gridRegion.top.coerceIn(0, source.height),
            gridRegion.right.coerceIn(0, source.width),
            gridRegion.bottom.coerceIn(0, source.height)
        )
        if (rect.width() < 100 || rect.height() < 100) {
            source.recycle()
            return diagnosticOnly("invalid-grid-crop", rect.width(), rect.height(), 0, 0, 0, null,
                "Puzzle Grid crop is too small or outside the screenshot.")
        }
        return try {
            val crop = Bitmap.createBitmap(source, rect.left, rect.top, rect.width(), rect.height())
            try {
                val output = ByteArrayOutputStream()
                crop.compress(Bitmap.CompressFormat.JPEG, 95, output)
                val localRect = Rect(0, 0, crop.width, crop.height)
                val result = scan(output.toByteArray(), null, localRect)
                result.put("stage", "puzzle_grid_only")
                result.put("gridCropWidth", crop.width)
                result.put("gridCropHeight", crop.height)
                result.put("targetWordsOcr", "NOT_RUN")
                result
            } finally {
                crop.recycle()
            }
        } catch (error: Exception) {
            diagnosticOnly("grid-crop-error", rect.width(), rect.height(), 0, 0, 0, null,
                error.message ?: "Puzzle Grid crop OCR failed.")
        } finally {
            source.recycle()
        }
    }

    fun scan(frameBytes: ByteArray, targetRegion: Rect? = null, gridRegion: Rect? = null): JSONObject {
        val bitmap = BitmapFactory.decodeByteArray(frameBytes, 0, frameBytes.size)
            ?: return diagnosticOnly("image-decode-failed", null, null, 0, 0, 0, null, "Screenshot bytes could not be decoded.")
        val width = bitmap.width
        val height = bitmap.height
        // A calibrated Puzzle Grid crop can be smaller than a full-screen
        // capture. Keep the full-screen safety threshold, but allow a valid
        // isolated grid crop to be OCR-scanned once it is large enough for
        // the calibrated cell geometry.
        val minimumDimension = if (gridRegion != null) 80 else 200
        if (width < minimumDimension || height < minimumDimension) {
            bitmap.recycle()
            return diagnosticOnly(
                "image-too-small", width, height, 0, 0, 0, null,
                "Decoded image is smaller than the required ${minimumDimension}x${minimumDimension} pixels."
            )
        }

        // Keep a dedicated pixel source for all later crops and contrast reads.
        // No Bitmap passed to ML Kit is ever reused as a crop source.
        val cropSourceBitmap = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            ?: run {
                bitmap.recycle()
                return diagnosticOnly("bitmap-copy-failed", width, height, 0, 0, 0, null,
                    "Could not create an independent Puzzle Grid crop source.")
            }
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        var bitmapStage = "initial-ocr"
        return try {
            val initialOcrBitmap = cropSourceBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Could not copy screenshot bitmap for OCR.")
            val result = try {
                Tasks.await(
                    recognizer.process(InputImage.fromBitmap(initialOcrBitmap, 0)),
                    15, TimeUnit.SECONDS
                )
            } finally {
                if (!initialOcrBitmap.isRecycled) initialOcrBitmap.recycle()
            }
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
                            val centerX = (box.left + box.right) / 2.0
                            val centerY = (box.top + box.bottom) / 2.0
                            val belongsToGrid = gridRegion == null || gridRegion.contains(centerX.toInt(), centerY.toInt())
                            if (belongsToGrid) {
                                singleLetterBoxes.add(Triple(
                                    centerY / height,
                                    centerX / width,
                                    (box.bottom - box.top).toDouble() / height
                                ))
                            }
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
                            .put("contrast", estimateContrast(cropSourceBitmap, box))
                                            .put("region", "puzzle_grid"))
                    }
                }
            }
            // Second-pass OCR: derive a crop from the strongest regular letter lattice,
            // not from every letter-shaped UI label on the screen. Grid dimensions are
            // inferred independently for each level (4..10 rows and columns).
            var boardCropPassLetters = 0
            var cellCropAttempts = 0
            var cellCropAccepted = 0
            val detectedBoardGeometry = detectBoardGeometry(singleLetterBoxes, width, height)
            // KickCash calibration: the user-confirmed puzzle is 10 rows by 9 columns.
            // When a calibrated Grid Box is supplied, derive all 90 cell centers
            // from that rectangle instead of shrinking to a partial OCR lattice.
            val calibratedGeometry = gridRegion?.let { region ->
                calibratedTenByNineGeometry(region, width, height)
            }
            // OpenCV independently detects dark glyph components on the
            // borderless white board. Their centres refine the calibrated
            // lattice before OCR crops are generated; OCR remains responsible
            // for reading each letter and no component is treated as a letter.
            val openCvGeometry = if (calibratedGeometry != null && gridRegion != null) {
                refineGeometryWithOpenCv(cropSourceBitmap, gridRegion, calibratedGeometry)
            } else null
            val boardGeometry = calibratedGeometry?.let { base ->
                val geometry = openCvGeometry?.geometry ?: refineCalibratedGeometry(base, singleLetterBoxes)
                geometry
            } ?: detectedBoardGeometry
            val cropRect = gridRegion ?: boardGeometry?.rect
            if (cropRect != null && cropRect.width() >= 80 && cropRect.height() >= 80) {
                bitmapStage = "grid-region-crop"
                val crop = Bitmap.createBitmap(cropSourceBitmap, cropRect.left, cropRect.top, cropRect.width(), cropRect.height())
                // Two scales provide complementary recognition without an oversized bitmap.
                try {
                    for (cropScale in listOf(2, 3)) {
                        val scaledWidth = (crop.width * cropScale).coerceAtMost(4096)
                        val scaledHeight = (crop.height * cropScale).coerceAtMost(4096)
                        val scaleX = scaledWidth.toDouble() / crop.width
                        val scaleY = scaledHeight.toDouble() / crop.height
                        val enlarged = Bitmap.createScaledBitmap(crop, scaledWidth, scaledHeight, true)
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
                                        val left = cropRect.left + box.left / scaleX
                                        val top = cropRect.top + box.top / scaleY
                                        val right = cropRect.left + box.right / scaleX
                                        val bottom = cropRect.top + box.bottom / scaleY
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
                                            .put("contrast", estimateContrast(cropSourceBitmap, originalBox))
                                            .put("region", "puzzle_grid"))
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
                } finally {
                    // Android may return the original bitmap when the requested
                    // crop covers the entire source (as in a calibrated grid-only
                    // scan). Never recycle the shared crop source here.
                    if (crop !== cropSourceBitmap && !crop.isRecycled) crop.recycle()
                }

                // Read each expected board cell independently. Never invent a
                // missing letter: an unreadable or ambiguous cell stays unread.
                val geometry = boardGeometry
                if (geometry != null) {
                    // Use a wider center crop so ML Kit sees the complete glyph even when
                    // the screen capture or grid calibration is slightly offset.
                    // The crop remains inside each cell to avoid neighboring letters.
                    val halfCellX = (geometry.cellWidth * width * 0.42).toInt().coerceAtLeast(5)
                    val halfCellY = (geometry.cellHeight * height * 0.42).toInt().coerceAtLeast(5)
                    geometry.centersY.forEach { centerY ->
                        geometry.centersX.forEach cellLoop@ { centerX ->
                            cellCropAttempts++
                            val cx = (centerX * width).toInt()
                            val cy = (centerY * height).toInt()
                            val cellRect = Rect(
                                (cx - halfCellX).coerceAtLeast(0),
                                (cy - halfCellY).coerceAtLeast(0),
                                (cx + halfCellX).coerceAtMost(width),
                                (cy + halfCellY).coerceAtMost(height)
                            )
                            if (cellRect.width() < 8 || cellRect.height() < 8) return@cellLoop
                            bitmapStage = "individual-cell-crop"
                            val cellBitmap = Bitmap.createBitmap(cropSourceBitmap, cellRect.left, cellRect.top, cellRect.width(), cellRect.height())
                            try {
                                val enlargedCell = Bitmap.createScaledBitmap(
                                    cellBitmap,
                                    (cellBitmap.width * 4).coerceAtMost(1024),
                                    (cellBitmap.height * 4).coerceAtMost(1024),
                                    true
                                )
                                try {
                                    // Run both the original enlarged crop and an adaptive
                                    // black/white version. Otsu thresholding adapts to the local
                                    // glyph/background contrast without changing cell geometry.
                                    val normalResult = Tasks.await(
                                        recognizer.process(InputImage.fromBitmap(enlargedCell, 0)),
                                        8, TimeUnit.SECONDS
                                    )
                                    val contrastCell = createAdaptiveContrastBitmap(enlargedCell)
                                    val contrastReads = try {
                                        val contrastResult = Tasks.await(
                                            recognizer.process(InputImage.fromBitmap(contrastCell, 0)),
                                            8, TimeUnit.SECONDS
                                        )
                                        contrastResult.textBlocks.flatMap { it.lines }.flatMap { it.elements }
                                            .mapNotNull { element ->
                                                val value = element.text.trim().uppercase()
                                                val confidence = element.confidence?.toDouble() ?: 0.0
                                                if (value.length == 1 && value[0] in 'A'..'Z') value to confidence else null
                                            }
                                    } finally {
                                        contrastCell.recycle()
                                    }
                                    // Keep only unambiguous A-Z results. If normal and
                                    // contrast passes disagree, the cell remains unread.
                                    val normalReads = normalResult.textBlocks.flatMap { it.lines }.flatMap { it.elements }
                                        .mapNotNull { element ->
                                            val value = element.text.trim().uppercase()
                                            val confidence = element.confidence?.toDouble() ?: 0.0
                                            if (value.length == 1 && value[0] in 'A'..'Z') value to confidence else null
                                        }
                                    val reads = normalReads + contrastReads
                                    val best = reads.maxByOrNull { it.second }
                                    if (best != null && reads.map { it.first }.distinct().size == 1) {
                                        val box = Rect(
                                            (cx - halfCellX / 2).coerceAtLeast(0),
                                            (cy - halfCellY / 2).coerceAtLeast(0),
                                            (cx + halfCellX / 2).coerceAtMost(width - 1),
                                            (cy + halfCellY / 2).coerceAtMost(height - 1)
                                        )
                                        elements.put(JSONObject()
                                            .put("text", best.first)
                                            .put("left", box.left.toDouble() / width)
                                            .put("top", box.top.toDouble() / height)
                                            .put("right", box.right.toDouble() / width)
                                            .put("bottom", box.bottom.toDouble() / height)
                                            .put("confidence", best.second)
                                            .put("contrast", estimateContrast(cropSourceBitmap, box)))
                                        singleLetterCount++
                                        cellCropAccepted++
                                    }
                                } finally {
                                    enlargedCell.recycle()
                                }
                            } catch (_: Exception) {
                                // An unreadable cell remains missing; solver safety checks stop play.
                            } finally {
                                cellBitmap.recycle()
                            }
                        }
                    }
                }
            }

            // Independently crop and OCR the target-word region located above
            // the board. The final payload keeps only grid letters and words
            // inside this target ROI; unrelated page/header text is discarded.
            val targetBox = targetRegion?.let { TargetBoxGeometry(Rect(it), 0) } ?: boardGeometry?.let { detectTargetBox(elements, it, width, height) }
            var targetBoxCropWords = 0
            if (targetBox != null && targetBox.rect.width() >= 40 && targetBox.rect.height() >= 20) {
                bitmapStage = "target-region-crop"
                val targetCrop = Bitmap.createBitmap(
                    bitmap, targetBox.rect.left, targetBox.rect.top,
                    targetBox.rect.width(), targetBox.rect.height()
                )
                try {
                    for (cropScale in listOf(2, 3)) {
                        val scaledWidth = (targetCrop.width * cropScale).coerceAtMost(4096)
                        val scaledHeight = (targetCrop.height * cropScale).coerceAtMost(4096)
                        val scaleX = scaledWidth.toDouble() / targetCrop.width
                        val scaleY = scaledHeight.toDouble() / targetCrop.height
                        val enlarged = Bitmap.createScaledBitmap(targetCrop, scaledWidth, scaledHeight, true)
                        try {
                            val targetResult = Tasks.await(
                                recognizer.process(InputImage.fromBitmap(enlarged, 0)),
                                12, TimeUnit.SECONDS
                            )
                            targetResult.textBlocks.forEach { block ->
                                block.lines.forEach { line ->
                                    line.elements.forEach wordLoop@ { element ->
                                        val box = element.boundingBox ?: return@wordLoop
                                        val rawValue = element.text.trim().uppercase()
                                        // Target-word OCR accepts alphabetic runs only.
                                        // Coins, compass icons, emoji and other symbols are
                                        // discarded; mixed OCR strings contribute only A-Z words.
                                        val alphabeticWords = Regex("[A-Z]{2,20}")
                                            .findAll(rawValue)
                                            .map { it.value }
                                            .distinct()
                                            .toList()
                                        if (alphabeticWords.isEmpty()) return@wordLoop
                                        val confidence = element.confidence?.toDouble() ?: 0.0
                                        if (confidence < 0.82) return@wordLoop
                                        val left = targetBox.rect.left + box.left / scaleX
                                        val top = targetBox.rect.top + box.top / scaleY
                                        val right = targetBox.rect.left + box.right / scaleX
                                        val bottom = targetBox.rect.top + box.bottom / scaleY
                                        val originalBox = Rect(
                                            left.toInt().coerceIn(0, width - 2),
                                            top.toInt().coerceIn(0, height - 2),
                                            right.toInt().coerceIn(1, width - 1),
                                            bottom.toInt().coerceIn(1, height - 1)
                                        )
                                        if (originalBox.width() < 1 || originalBox.height() < 1) return@wordLoop
                                        alphabeticWords.forEach { word ->
                                            elements.put(JSONObject()
                                                .put("text", word)
                                                .put("left", left / width)
                                                .put("top", top / height)
                                                .put("right", right / width)
                                                .put("bottom", bottom / height)
                                                .put("confidence", confidence)
                                                .put("contrast", estimateContrast(cropSourceBitmap, originalBox))
                                                .put("region", "target_box_crop"))
                                            targetBoxCropWords++
                                        }
                                    }
                                }
                            }
                        } finally {
                            enlarged.recycle()
                        }
                    }
                } finally {
                    targetCrop.recycle()
                }
            }

            // Keep only observations spatially inside the independently
            // detected puzzle grid or target-word crop. No page text, score,
            // level label, button, or unrelated UI token reaches the solver.
            val regionElements = JSONArray()
            for (index in 0 until elements.length()) {
                val item = elements.optJSONObject(index) ?: continue
                val value = item.optString("text").uppercase()
                val centerX = (item.optDouble("left") + item.optDouble("right")) / 2.0
                val centerY = (item.optDouble("top") + item.optDouble("bottom")) / 2.0
                val inGrid = boardGeometry?.rect?.let { rect ->
                    centerX >= rect.left.toDouble() / width && centerX <= rect.right.toDouble() / width &&
                        centerY >= rect.top.toDouble() / height && centerY <= rect.bottom.toDouble() / height
                } ?: false
                val inTargetBox = targetBox?.rect?.let { rect ->
                    centerX >= rect.left.toDouble() / width && centerX <= rect.right.toDouble() / width &&
                        centerY >= rect.top.toDouble() / height && centerY <= rect.bottom.toDouble() / height
                } ?: false
                val isAlphabeticTargetWord = value.matches(Regex("[A-Z]{2,20}"))
                if ((inGrid && value.any { it in 'A'..'Z' }) ||
                    (inTargetBox && isAlphabeticTargetWord)) {
                    regionElements.put(JSONObject(item.toString())
                        .put("region", if (inGrid) "puzzle_grid" else "target_words"))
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
                .put("cellCropAttempts", cellCropAttempts)
                .put("cellCropAccepted", cellCropAccepted)
                .put("boardGeometryDetected", boardGeometry != null)
                .put("boardGeometryRows", boardGeometry?.rows ?: 0)
                .put("boardGeometryColumns", boardGeometry?.columns ?: 0)
                .put("boardGeometrySource", when {
                    openCvGeometry != null && openCvGeometry.status == "opencv-refined" -> "opencv-refined-10x9"
                    gridRegion != null && boardGeometry?.rows == 10 && boardGeometry.columns == 9 -> "calibrated-10x9-fallback"
                    else -> "ocr-inferred"
                })
                .put("openCvStatus", openCvGeometry?.status ?: "not-run")
                .put("openCvAnchors", openCvGeometry?.anchors ?: 0)
                .put("boardGeometryCoverage", boardGeometry?.coverage ?: 0.0)
                .put("targetBoxDetected", targetBox != null)
                .put("targetBoxCandidateWords", targetBox?.wordCount ?: 0)
                .put("targetBoxCropPassWords", targetBoxCropWords)
                .put("targetBoxBounds", targetBox?.rect?.let { JSONObject()
                    .put("left", it.left.toDouble() / width).put("top", it.top.toDouble() / height)
                    .put("right", it.right.toDouble() / width).put("bottom", it.bottom.toDouble() / height)
                } ?: JSONObject.NULL)
                .put("twoRegionDetection", if (gridRegion != null && targetRegion != null && boardGeometry != null && targetBoxCropWords > 0) "independent-calibrated-crops" else if (boardGeometry != null && targetBox != null) "grid-and-target-spatial-crops" else "not verified")
                .put("deduplicatedGeometryLetters", if (boardGeometry != null) uniquePointsCount(singleLetterBoxes) else 0)
                .put("multiCharacterCount", multiCharacterCount)
                .put("lowConfidenceCount", lowConfidenceCount)
                .put("minimumConfidence", minConfidence)
                .put("levelDetected", level != null)
                .put("tokenPreview", tokenPreview)
            JSONObject()
                .put("width", width)
                .put("height", height)
                .put("level", level ?: JSONObject.NULL)
                .put("lines", regionElements)
                .put("diagnostics", diagnostics)
        } catch (error: Exception) {
            val bitmapState = "stage=$bitmapStage, decodedRecycled=${bitmap.isRecycled}, cropSourceRecycled=${cropSourceBitmap.isRecycled}"
            diagnosticOnly("ocr-error", width, height, 0, 0, 0, null,
                "${error.message ?: "ML Kit recognition failed."} [$bitmapState]")
        } finally {
            recognizer.close()
            if (!cropSourceBitmap.isRecycled) cropSourceBitmap.recycle()
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    /**
     * Finds the strongest approximately rectangular letter lattice. A few OCR
     * misses are allowed while estimating the crop, but missing cells are never
     * fabricated: LocalWordSearchEngine still requires a complete verified grid.
     */
    /**
     * Builds the expected 10x9 lattice from the user's calibrated outer grid
     * rectangle. This is used only when calibration is present; every cell
     * still requires OCR evidence and later multi-frame agreement.
     */
    private fun calibratedTenByNineGeometry(rect: Rect, width: Int, height: Int): BoardGeometry? {
        if (rect.left < 0 || rect.top < 0 || rect.right > width || rect.bottom > height ||
            rect.width() < 80 || rect.height() < 80) return null
        val rows = 10
        val columns = 9
        val cellWidthPx = rect.width().toDouble() / columns
        val cellHeightPx = rect.height().toDouble() / rows
        if (cellWidthPx < 8.0 || cellHeightPx < 8.0) return null
        val centersX = (0 until columns).map { index ->
            (rect.left + (index + 0.5) * cellWidthPx) / width
        }
        val centersY = (0 until rows).map { index ->
            (rect.top + (index + 0.5) * cellHeightPx) / height
        }
        return BoardGeometry(
            rect = Rect(rect),
            centersX = centersX,
            centersY = centersY,
            cellWidth = cellWidthPx / width,
            cellHeight = cellHeightPx / height,
            rows = rows,
            columns = columns,
            coverage = 0.0
        )
    }

    /**
     * Refines the calibrated 10x9 lattice using actual OCR glyph centres.
     * The white board has no visible cell borders and includes inner padding,
     * so equal divisions of the outer rectangle can place crops between glyphs.
     * Only rows/columns with enough independent letter observations are moved;
     * missing observations are never turned into guessed letters.
     */
    private fun refineCalibratedGeometry(
        base: BoardGeometry,
        points: List<Triple<Double, Double, Double>>
    ): BoardGeometry {
        if (points.size < 8) return base

        fun median(values: List<Double>): Double {
            val sorted = values.sorted()
            val middle = sorted.size / 2
            return if (sorted.size % 2 == 0) {
                (sorted[middle - 1] + sorted[middle]) / 2.0
            } else sorted[middle]
        }

        val rowAnchors = Array(base.rows) { mutableListOf<Double>() }
        val columnAnchors = Array(base.columns) { mutableListOf<Double>() }
        points.forEach { point ->
            val row = base.centersY.indices.minByOrNull { kotlin.math.abs(base.centersY[it] - point.first) }
                ?: return@forEach
            val column = base.centersX.indices.minByOrNull { kotlin.math.abs(base.centersX[it] - point.second) }
                ?: return@forEach
            val expectedY = base.centersY[row]
            val expectedX = base.centersX[column]
            // Reject OCR tokens too far from the expected lattice slot; this
            // prevents nearby UI text from pulling a row or column off-board.
            if (kotlin.math.abs(point.first - expectedY) <= base.cellHeight * 0.46 &&
                kotlin.math.abs(point.second - expectedX) <= base.cellWidth * 0.46) {
                rowAnchors[row].add(point.first)
                columnAnchors[column].add(point.second)
            }
        }

        val refinedY = base.centersY.mapIndexed { index, expected ->
            val anchors = rowAnchors[index]
            if (anchors.size >= 3) median(anchors) else expected
        }
        val refinedX = base.centersX.mapIndexed { index, expected ->
            val anchors = columnAnchors[index]
            if (anchors.size >= 3) median(anchors) else expected
        }
        return base.copy(centersX = refinedX, centersY = refinedY)
    }

    /**
     * Uses OpenCV thresholding and external contours to find visible glyph
     * components on a borderless board. Components only adjust cell centres;
     * they never supply letter values. The calibrated 10x9 lattice remains
     * the safety frame and ML Kit must still verify every cell independently.
     */
    private fun refineGeometryWithOpenCv(
        source: Bitmap,
        region: Rect,
        base: BoardGeometry
    ): OpenCvGeometryResult? {
        if (!OpenCVLoader.initLocal()) {
            return OpenCvGeometryResult(base, 0, "opencv-init-failed")
        }
        val cropBitmap = Bitmap.createBitmap(
            source, region.left, region.top, region.width(), region.height()
        )
        val rgba = Mat()
        val gray = Mat()
        val binary = Mat()
        val hierarchy = Mat()
        val contours = mutableListOf<MatOfPoint>()
        try {
            Utils.bitmapToMat(cropBitmap, rgba)
            Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            Imgproc.GaussianBlur(gray, gray, org.opencv.core.Size(3.0, 3.0), 0.0)
            Imgproc.adaptiveThreshold(
                gray, binary, 255.0,
                Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                Imgproc.THRESH_BINARY_INV, 31, 9.0
            )
            Imgproc.findContours(
                binary, contours, hierarchy,
                Imgproc.RETR_EXTERNAL, Imgproc.CHAIN_APPROX_SIMPLE
            )

            val minWidth = (region.width() * 0.012).toInt().coerceAtLeast(3)
            val maxWidth = (region.width() * 0.18).toInt().coerceAtLeast(minWidth + 1)
            val minHeight = (region.height() * 0.012).toInt().coerceAtLeast(3)
            val maxHeight = (region.height() * 0.16).toInt().coerceAtLeast(minHeight + 1)
            val minArea = (region.width().toDouble() * region.height() * 0.00008)
                .coerceAtLeast(8.0)
            val maxArea = region.width().toDouble() * region.height() * 0.035
            val centers = contours.mapNotNull { contour ->
                val bounds: CvRect = Imgproc.boundingRect(contour)
                val area = Imgproc.contourArea(contour)
                if (bounds.width !in minWidth..maxWidth ||
                    bounds.height !in minHeight..maxHeight ||
                    area !in minArea..maxArea) return@mapNotNull null
                val ratio = bounds.width.toDouble() / bounds.height
                if (ratio !in 0.12..1.65) return@mapNotNull null
                val x = (region.left + bounds.x + bounds.width / 2.0) / source.width
                val y = (region.top + bounds.y + bounds.height / 2.0) / source.height
                x to y
            }
            if (centers.size < 12) {
                return OpenCvGeometryResult(base, centers.size, "too-few-components")
            }

            // The calibrated rectangle often contains white padding around the
            // borderless letter matrix. Fitting only against equal divisions of
            // that rectangle can shift an entire edge row/column outside the
            // per-cell OCR crops. Fit pitch and origin independently on each axis
            // from the contour centres, while keeping the known 10x9 dimensions.
            data class AxisFit(
                val centers: List<Double>,
                val step: Double,
                val assigned: Int,
                val occupied: Int,
                val error: Double
            )
            fun median(values: List<Double>): Double {
                val sorted = values.sorted()
                val middle = sorted.size / 2
                return if (sorted.size % 2 == 0) {
                    (sorted[middle - 1] + sorted[middle]) / 2.0
                } else sorted[middle]
            }
            fun fitAxis(
                values: List<Double>,
                expectedFirst: Double,
                expectedStep: Double,
                count: Int
            ): AxisFit? {
                var best: AxisFit? = null
                var bestScore = Double.NEGATIVE_INFINITY
                for (scaleIndex in 82..118 step 2) {
                    val candidateStep = expectedStep * scaleIndex / 100.0
                    for (offsetIndex in -70..70 step 2) {
                        val origin = expectedFirst + expectedStep * offsetIndex / 100.0
                        val buckets = Array(count) { mutableListOf<Double>() }
                        values.forEach { value ->
                            val index = kotlin.math.round((value - origin) / candidateStep).toInt()
                            if (index in 0 until count) {
                                val residual = kotlin.math.abs(value - (origin + index * candidateStep))
                                if (residual <= candidateStep * 0.36) buckets[index].add(value)
                            }
                        }
                        val occupied = buckets.count { it.isNotEmpty() }
                        val assigned = buckets.sumOf { it.size }
                        if (occupied == 0 || assigned == 0) continue
                        val errors = buckets.flatMapIndexed { index, bucket ->
                            bucket.map { kotlin.math.abs(it - (origin + index * candidateStep)) / candidateStep }
                        }
                        val error = errors.average()
                        // Occupied cells dominate the score; residual and scale
                        // penalties break ties without favouring a compressed grid.
                        val score = occupied * 100.0 + assigned * 0.15 -
                            error * 18.0 - kotlin.math.abs(scaleIndex - 100) * 0.08
                        if (score > bestScore) {
                            val fittedCenters = buckets.mapIndexed { index, bucket ->
                                if (bucket.size >= 2) median(bucket) else origin + index * candidateStep
                            }
                            best = AxisFit(fittedCenters, candidateStep, assigned, occupied, error)
                            bestScore = score
                        }
                    }
                }
                return best
            }
            val xFit = fitAxis(centers.map { it.first }, base.centersX.first(), base.cellWidth, base.columns)
            val yFit = fitAxis(centers.map { it.second }, base.centersY.first(), base.cellHeight, base.rows)
            if (xFit == null || yFit == null ||
                xFit.occupied < (base.columns * 0.55).toInt() ||
                yFit.occupied < (base.rows * 0.55).toInt() ||
                xFit.assigned < 18 || yFit.assigned < 18) {
                return OpenCvGeometryResult(base, minOf(xFit?.assigned ?: 0, yFit?.assigned ?: 0),
                    "insufficient-lattice-anchors")
            }
            val anchors = minOf(xFit.assigned, yFit.assigned)
            val geometry = base.copy(
                centersX = xFit.centers,
                centersY = yFit.centers,
                cellWidth = xFit.step,
                cellHeight = yFit.step,
                coverage = minOf(xFit.occupied.toDouble() / base.columns, yFit.occupied.toDouble() / base.rows)
            )
            return OpenCvGeometryResult(geometry, anchors, "opencv-refined")
        } catch (_: Exception) {
            return OpenCvGeometryResult(base, 0, "opencv-processing-failed")
        } finally {
            contours.forEach { it.release() }
            hierarchy.release()
            binary.release()
            gray.release()
            rgba.release()
            // Android may return the original source when the crop spans
            // the full calibrated region. Do not recycle the shared scan bitmap.
            if (cropBitmap !== source && !cropBitmap.isRecycled) cropBitmap.recycle()
        }
    }

    /**
     * Creates a local adaptive black-on-white OCR image using Otsu's threshold.
     * This is only a recognition aid; original pixels remain the source for
     * geometry and contrast measurements.
     */
    private fun createAdaptiveContrastBitmap(source: Bitmap): Bitmap {
        val width = source.width
        val height = source.height
        val pixels = IntArray(width * height)
        source.getPixels(pixels, 0, width, 0, 0, width, height)
        val histogram = IntArray(256)
        val grayValues = IntArray(pixels.size)
        pixels.forEachIndexed { index, pixel ->
            val red = (pixel shr 16) and 0xFF
            val green = (pixel shr 8) and 0xFF
            val blue = pixel and 0xFF
            val gray = (0.299 * red + 0.587 * green + 0.114 * blue).toInt().coerceIn(0, 255)
            grayValues[index] = gray
            histogram[gray]++
        }
        val total = grayValues.size.toDouble()
        var sum = 0.0
        for (level in 0..255) sum += level * histogram[level]
        var backgroundWeight = 0.0
        var backgroundSum = 0.0
        var bestVariance = -1.0
        var threshold = 160
        for (level in 0..255) {
            backgroundWeight += histogram[level]
            if (backgroundWeight == 0.0) continue
            val foregroundWeight = total - backgroundWeight
            if (foregroundWeight == 0.0) break
            backgroundSum += level * histogram[level]
            val backgroundMean = backgroundSum / backgroundWeight
            val foregroundMean = (sum - backgroundSum) / foregroundWeight
            val variance = backgroundWeight * foregroundWeight *
                (backgroundMean - foregroundMean) * (backgroundMean - foregroundMean)
            if (variance > bestVariance) {
                bestVariance = variance
                threshold = level
            }
        }
        // Avoid an extreme threshold on nearly uniform/low-contrast cells.
        threshold = threshold.coerceIn(105, 220)
        val outputPixels = IntArray(grayValues.size) { index ->
            if (grayValues[index] < threshold) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            it.setPixels(outputPixels, 0, width, 0, 0, width, height)
        }
    }

    private fun uniquePointsCount(points: List<Triple<Double, Double, Double>>): Int {
        val unique = mutableListOf<Pair<Double, Double>>()
        points.sortedByDescending { it.third }.forEach { point ->
            if (unique.none { existing ->
                    kotlin.math.abs(existing.first - point.first) <= 0.012 &&
                        kotlin.math.abs(existing.second - point.second) <= 0.014
                }) unique.add(point.first to point.second)
        }
        return unique.size
    }

    private fun detectBoardGeometry(
        points: List<Triple<Double, Double, Double>>,
        width: Int,
        height: Int
    ): BoardGeometry? {
        if (points.size < 16) return null
        // Deduplicate full-screen, board-crop and cell-crop OCR reads by
        // physical position before estimating the board lattice.
        val uniquePoints = mutableListOf<Triple<Double, Double, Double>>()
        points.sortedByDescending { it.third }.forEach { point ->
            if (uniquePoints.none { existing ->
                    kotlin.math.abs(existing.first - point.first) <= 0.012 &&
                        kotlin.math.abs(existing.second - point.second) <= 0.014
                }) uniquePoints.add(point)
        }
        if (uniquePoints.size < 16) return null
        val medianHeight = uniquePoints.map { it.third }.sorted().let { it[it.size / 2] }
        val rowTolerance = max(0.004, medianHeight * 1.35)
        val rows = mutableListOf<MutableList<Triple<Double, Double, Double>>>()
        uniquePoints.sortedBy { it.first }.forEach { point ->
            val row = rows.firstOrNull {
                kotlin.math.abs(it.map { value -> value.first }.average() - point.first) <= rowTolerance
            }
            if (row == null) rows.add(mutableListOf(point)) else row.add(point)
        }
        rows.forEach { it.sortBy { point -> point.second } }

        data class Candidate(
            val score: Double,
            val matched: Int,
            val coverage: Double,
            val geometry: BoardGeometry
        )
        val candidates = mutableListOf<Candidate>()
        for (rowCount in 4..10) {
            if (rows.size < rowCount) continue
            for (start in 0..rows.size - rowCount) {
                val block = rows.subList(start, start + rowCount)
                val rowCenters = block.map { row -> row.map { it.first }.average() }
                val yGaps = rowCenters.zipWithNext { a, b -> b - a }
                if (yGaps.any { it <= 0.0 }) continue
                val yStep = yGaps.sorted()[yGaps.size / 2]
                if (yGaps.any { kotlin.math.abs(it - yStep) > yStep * 0.45 }) continue

                for (columns in 4..10) {
                    val allX = block.flatMap { row -> row.map { it.second } }.sorted()
                    if (allX.size < columns * 2) continue
                    var centers = (0 until columns).map { index ->
                        allX[((index.toDouble() * (allX.size - 1)) / (columns - 1)).toInt()]
                    }
                    repeat(16) {
                        val groups = Array(columns) { mutableListOf<Double>() }
                        allX.forEach { x ->
                            val nearest = centers.indices.minByOrNull { index ->
                                kotlin.math.abs(centers[index] - x)
                            } ?: return@forEach
                            groups[nearest].add(x)
                        }
                        val updated = groups.mapIndexed { index, group ->
                            if (group.isEmpty()) centers[index] else group.average()
                        }
                        centers = updated.sorted()
                    }
                    val xGaps = centers.zipWithNext { a, b -> b - a }
                    if (xGaps.any { it <= 0.0 }) continue
                    val xStep = xGaps.sorted()[xGaps.size / 2]
                    if (xGaps.any { kotlin.math.abs(it - xStep) > xStep * 0.38 }) continue

                    var matched = 0
                    var completeRows = 0
                    block.forEach { row ->
                        val used = mutableSetOf<Int>()
                        row.sortedBy { it.second }.forEach { point ->
                            val nearest = centers.indices.minByOrNull { index ->
                                kotlin.math.abs(centers[index] - point.second)
                            } ?: return@forEach
                            if (kotlin.math.abs(centers[nearest] - point.second) <= xStep * 0.34 &&
                                used.add(nearest)) matched++
                        }
                        if (used.size >= columns - 2) completeRows++
                    }
                    val total = rowCount * columns
                    val coverage = matched.toDouble() / total
                    if (coverage < 0.62 || completeRows < rowCount - 1) continue

                    val minX = centers.first() - xStep * 0.58
                    val maxX = centers.last() + xStep * 0.58
                    val minY = rowCenters.first() - yStep * 0.58
                    val maxY = rowCenters.last() + yStep * 0.58
                    val rect = Rect(
                        (minX * width).toInt().coerceIn(0, width - 2),
                        (minY * height).toInt().coerceIn(0, height - 2),
                        (maxX * width).toInt().coerceIn(1, width - 1),
                        (maxY * height).toInt().coerceIn(1, height - 1)
                    )
                    // Score only observed coverage and geometric regularity.
                    // Do not bias OCR toward a remembered board dimension.
                    val spacingError = xGaps.map { kotlin.math.abs(it - xStep) / xStep }.average() +
                        yGaps.map { kotlin.math.abs(it - yStep) / yStep }.average()
                    // Prefer the largest well-supported lattice when row evidence supports it;
                    // this prevents a partial 7x7 subset from beating an 8x7 board
                    // merely because its coverage ratio is slightly higher.
                    val score = matched + total * 1.0 + coverage * 12.0 - spacingError * 20.0
                    candidates.add(Candidate(score, matched, coverage, BoardGeometry(
                        rect = rect,
                        centersX = centers,
                        centersY = rowCenters,
                        cellWidth = xStep,
                        cellHeight = yStep,
                        rows = rowCount,
                        columns = columns,
                        coverage = coverage
                    )))
                }
            }
        }
        return candidates.maxByOrNull { it.score }?.geometry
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