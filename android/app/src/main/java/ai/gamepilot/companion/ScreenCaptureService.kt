package ai.gamepilot.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

class ScreenCaptureService : Service() {
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var worker: HandlerThread? = null
    private var captureHandler: Handler? = null
    private var captureReady = false
    private var lastFrameAt = 0L
    private var autonomousMode = false
    private var targetWordsOnlyMode = false
    private var puzzleGridOnlyMode = false
    private var recoveryValidationPending = false
    private var verificationRetryCount = 0
    private var visionProviderRetryCount = 0
    private var localOcrRetryCount = 0
    private var currentDebugDetails = "Waiting for local scan diagnostics."
    private var actionCount = 0
    private val wordQueueWords = linkedSetOf<String>()
    private val completedWordSet = linkedSetOf<String>()
    private var wordQueueLevel: String? = null
    private var expectedMove: JSONObject? = null
    private var awaitingGestureResult = false
    private var pendingExpectedMove: JSONObject? = null
    private var pendingMoveLevel: String? = null
    private val gestureResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != GamePilotAccessibilityService.ACTION_GESTURE_RESULT || !awaitingGestureResult) return
            awaitingGestureResult = false
            val succeeded = intent.getBooleanExtra(GamePilotAccessibilityService.EXTRA_GESTURE_SUCCESS, false)
            val message = intent.getStringExtra(GamePilotAccessibilityService.EXTRA_GESTURE_MESSAGE) ?: "Touch Bridge returned no details."
            if (!succeeded) {
                pendingExpectedMove = null
                sendStatus("Safety stop: automatic swipe was not completed. " + message)
                stopCapture()
                return
            }
            actionCount += 1
            expectedMove = pendingExpectedMove
            pendingExpectedMove = null
            SessionRecoveryStore.save(this@ScreenCaptureService, pendingMoveLevel, actionCount, "move-sent", "Touch Bridge completed the swipe; a fresh board scan must verify the selected word before another action.")
            recordProgress("move-sent", pendingMoveLevel, message)
            pendingMoveLevel = null
            sendStatus("Swipe dispatched by Touch Bridge. Checking the fresh board to verify the selected word before continuing.")
            scheduleNextScan()
        }
    }
    private var sessionStartedAt = 0L
    private var pendingLevelTransition = false
    private var completedLevelBeforeTransition: String? = null
    private var adStartedAt = 0L
    private var adCloseTapSent = false
    private val capturedFrames = mutableListOf<ByteArray>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SESSION) {
            stopCapture()
            return START_NOT_STICKY
        }

        startCaptureNotification()
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(
                gestureResultReceiver,
                IntentFilter(GamePilotAccessibilityService.ACTION_GESTURE_RESULT),
                Context.RECEIVER_NOT_EXPORTED
            ) else {
                @Suppress("DEPRECATION")
                registerReceiver(gestureResultReceiver, IntentFilter(GamePilotAccessibilityService.ACTION_GESTURE_RESULT))
            }
        } catch (error: Exception) {
            android.util.Log.w("GamePilotTouch", "Gesture result receiver registration failed", error)
        }
        autonomousMode = intent?.getBooleanExtra(EXTRA_AUTONOMOUS, false) == true
        targetWordsOnlyMode = intent?.getBooleanExtra(EXTRA_TARGET_WORDS_ONLY, false) == true
        puzzleGridOnlyMode = intent?.getBooleanExtra(EXTRA_PUZZLE_GRID_ONLY, false) == true
        recoveryValidationPending = autonomousMode && SessionRecoveryStore.requiresFreshValidation(this)
        verificationRetryCount = 0
        visionProviderRetryCount = 0
        localOcrRetryCount = 0
        currentDebugDetails = "Waiting for local scan diagnostics."
        actionCount = 0
        synchronized(wordQueueWords) { wordQueueWords.clear(); wordQueueLevel = null }
        synchronized(completedWordSet) { completedWordSet.clear() }
        // Do not restore an old level's word checks into a new capture.
        // A fresh server scan is the only source allowed to populate this queue.
        expectedMove = null
        pendingLevelTransition = false
        completedLevelBeforeTransition = null
        adStartedAt = 0L
        adCloseTapSent = false
        sessionStartedAt = SystemClock.elapsedRealtime()

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, 0) ?: 0
        val resultData = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultData == null) {
            sendAnalysisResult("Screen-capture permission data is missing.", null)
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val manager = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, resultData)
            worker = HandlerThread("gamepilot-screen-capture").also { it.start() }
            val handler = Handler(worker!!.looper)
            captureHandler = handler
            val metrics = resources.displayMetrics
            val width = metrics.widthPixels.coerceAtLeast(1)
            val height = metrics.heightPixels.coerceAtLeast(1)
            reader = ImageReader.newInstance(width, height, android.graphics.PixelFormat.RGBA_8888, 3)

            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { cleanup() }
            }, handler)

            reader?.setOnImageAvailableListener({ imageReader ->
                val image = imageReader.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    if (!captureReady || capturedFrames.size >= FRAME_COUNT) return@setOnImageAvailableListener
                    val now = SystemClock.elapsedRealtime()
                    if (lastFrameAt != 0L && now - lastFrameAt < FRAME_INTERVAL_MS) return@setOnImageAvailableListener
                    lastFrameAt = now

                    val plane = image.planes[0]
                    val pixelStride = plane.pixelStride
                    val rowPadding = plane.rowStride - pixelStride * width
                    val padded = Bitmap.createBitmap(width + rowPadding / pixelStride, height, Bitmap.Config.ARGB_8888)
                    plane.buffer.rewind()
                    padded.copyPixelsFromBuffer(plane.buffer)
                    val fullBitmap = Bitmap.createBitmap(padded, 0, 0, width, height)
                    padded.recycle()

                    if (capturedFrames.isEmpty()) {
                        FileOutputStream(File(cacheDir, SCREENSHOT_NAME)).use {
                            fullBitmap.compress(Bitmap.CompressFormat.PNG, 90, it)
                        }
                    }

                    val scale = minOf(1f, MAX_IMAGE_DIMENSION.toFloat() / maxOf(width, height))
                    val bitmap = if (scale < 1f) {
                        Bitmap.createScaledBitmap(
                            fullBitmap,
                            (width * scale).toInt().coerceAtLeast(1),
                            (height * scale).toInt().coerceAtLeast(1),
                            true
                        ).also { fullBitmap.recycle() }
                    } else fullBitmap

                    val calibratedBitmap = createCalibrationMask(bitmap)
                    bitmap.recycle()
                    if (calibratedBitmap == null) {
                        sendStatus("Calibration is missing or invalid. Mark both Target Words and Puzzle Grid boxes, then Save. No swipe was sent.")
                        stopCapture()
                        return@setOnImageAvailableListener
                    }
                    val bytes = try {
                        ByteArrayOutputStream().use { output ->
                            calibratedBitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, output)
                            output.toByteArray()
                        }
                    } finally {
                        calibratedBitmap.recycle()
                    }
                    if (bytes.size > MAX_FRAME_BYTES) {
                        android.util.Log.w("GamePilotCapture", "Skipped oversized screenshot frame: ${bytes.size} bytes")
                    } else {
                        capturedFrames.add(bytes)
                    }

                    if (capturedFrames.size == FRAME_COUNT) {
                        captureReady = false
                        val framesForAnalysis = capturedFrames.toList()
                        if (targetWordsOnlyMode || puzzleGridOnlyMode) {
                            Thread {
                                val report = if (targetWordsOnlyMode) analyzeTargetWordsOnly(framesForAnalysis)
                                    else analyzePuzzleGridOnly(framesForAnalysis)
                                handler.post {
                                    currentDebugDetails = report.second
                                    sendStatus(report.first)
                                    stopCapture()
                                }
                            }.start()
                        } else {
                            val expectedForAnalysis = expectedMove?.let { JSONObject(it.toString()) }
                            Thread {
                                val outcome = analyzeFrames(framesForAnalysis, expectedForAnalysis)
                                handler.post { handleAnalysisOutcome(outcome) }
                            }.start()
                        }
                    }
                } catch (error: Exception) {
                    android.util.Log.e("GamePilotCapture", "Screenshot processing failed", error)
                    sendAnalysisResult("Screenshot processing failed: " + error.message, null)
                    stopCapture()
                } finally {
                    image.close()
                }
            }, handler)

            display = projection?.createVirtualDisplay(
                "GAMEPILOT_SCREEN", width, height, metrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, handler
            )
            handler.postDelayed({
                if (sessionIsWithinLimits()) {
                    captureReady = true
                    sendStatus(if (autonomousMode) "Autonomous session started. Scanning the game..." else "Scanning game screenshots...")
                } else stopForLimit()
            }, INITIAL_CAPTURE_DELAY_MS)
        } catch (error: Exception) {
            android.util.Log.e("GamePilotCapture", "Screen capture failed", error)
            sendAnalysisResult("Screen capture failed: " + error.message, null)
            stopCapture()
        }
        return START_NOT_STICKY
    }

    private data class AnalysisOutcome(
        val message: String,
        val swipe: FloatArray? = null,
        val nextExpectedMove: JSONObject? = null,
        val verificationStatus: String = "not-required",
        val gamePhase: String = "unknown",
        val level: String? = null,
        val nextLevelButton: FloatArray? = null,
        val confidence: Double = 0.0,
        val plannerReason: String? = null,
        val isAdScreen: Boolean = false,
        val adCloseButton: FloatArray? = null,
        val adCloseConfidence: Double = 0.0,
        val error: Boolean = false,
        val exactEvidenceMatches: Int = 0,
        val evidenceHint: String? = null,
        val evidenceRecommendationStatus: String = "unavailable",
        val observedBoardState: JSONObject? = null,
        val plannerStatus: String = "unknown",
        val wordQueue: JSONObject? = null,
        val debugDetails: String = ""
    )

    /**
     * Keeps only the two user-calibrated puzzle regions in the analysis frame.
     * Crops are pasted back at their original screen coordinates on a blank
     * canvas, preserving the real display coordinates used for touch gestures.
     * Missing, invalid or overlapping boxes fail closed.
     */
    private fun createCalibrationMask(source: Bitmap): Bitmap? {
        val prefs = getSharedPreferences(FloatingAssistantService.CALIBRATION_PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(FloatingAssistantService.CALIBRATION_READY, false)) return null

        fun calibratedRect(prefix: String): Rect? {
            val left = prefs.getFloat("${prefix}_left", Float.NaN)
            val top = prefs.getFloat("${prefix}_top", Float.NaN)
            val right = prefs.getFloat("${prefix}_right", Float.NaN)
            val bottom = prefs.getFloat("${prefix}_bottom", Float.NaN)
            if (listOf(left, top, right, bottom).any { !it.isFinite() || it < 0f || it > 1f }) return null
            val l = (left * source.width).toInt().coerceIn(0, source.width - 1)
            val t = (top * source.height).toInt().coerceIn(0, source.height - 1)
            val r = (right * source.width).toInt().coerceIn(l + 1, source.width)
            val b = (bottom * source.height).toInt().coerceIn(t + 1, source.height)
            return Rect(l, t, r, b)
        }

        val targetRect = calibratedRect("target") ?: return null
        val gridRect = calibratedRect("grid") ?: return null
        if (targetRect.width() < 40 || targetRect.height() < 20 ||
            gridRect.width() < 100 || gridRect.height() < 100 ||
            Rect.intersects(targetRect, gridRect)) return null

        var targetCrop: Bitmap? = null
        var gridCrop: Bitmap? = null
        var masked: Bitmap? = null
        return try {
            targetCrop = Bitmap.createBitmap(source, targetRect.left, targetRect.top, targetRect.width(), targetRect.height())
            gridCrop = Bitmap.createBitmap(source, gridRect.left, gridRect.top, gridRect.width(), gridRect.height())
            masked = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(masked)
            canvas.drawColor(Color.BLACK)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            canvas.drawBitmap(targetCrop, targetRect.left.toFloat(), targetRect.top.toFloat(), paint)
            canvas.drawBitmap(gridCrop, gridRect.left.toFloat(), gridRect.top.toFloat(), paint)
            masked
        } catch (error: Exception) {
            android.util.Log.w("GamePilotCalibration", "Could not crop calibrated puzzle regions.", error)
            masked?.recycle()
            null
        } finally {
            targetCrop?.recycle()
            gridCrop?.recycle()
        }
    }

    /**
     * Resolves saved calibration against each JPEG's actual dimensions.
     * Invalid or overlapping boxes fail closed instead of falling back to screen-wide OCR.
     */
    private fun calibratedRegionsForFrame(frame: ByteArray): Pair<Rect, Rect>? {
        val prefs = getSharedPreferences(FloatingAssistantService.CALIBRATION_PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(FloatingAssistantService.CALIBRATION_READY, false)) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frame, 0, frame.size, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return null

        fun rect(prefix: String): Rect? {
            val left = prefs.getFloat("${prefix}_left", Float.NaN)
            val top = prefs.getFloat("${prefix}_top", Float.NaN)
            val right = prefs.getFloat("${prefix}_right", Float.NaN)
            val bottom = prefs.getFloat("${prefix}_bottom", Float.NaN)
            if (listOf(left, top, right, bottom).any { !it.isFinite() || it < 0f || it > 1f } ||
                right <= left || bottom <= top) return null
            val l = (left * width).toInt().coerceIn(0, width - 1)
            val t = (top * height).toInt().coerceIn(0, height - 1)
            val r = (right * width).toInt().coerceIn(l + 1, width)
            val b = (bottom * height).toInt().coerceIn(t + 1, height)
            return Rect(l, t, r, b)
        }

        val target = rect("target") ?: return null
        val grid = rect("grid") ?: return null
        if (target.width() < 40 || target.height() < 20 ||
            grid.width() < 100 || grid.height() < 100 ||
            Rect.intersects(target, grid)) return null
        return target to grid
    }

    /**
     * Stage 1: independently OCR only the calibrated Target Words crop.
     * Puzzle-grid OCR, solving, backend requests and gestures are intentionally
     * bypassed. A word is accepted only when the same token appears in at
     * least two captured frames.
     */
    private fun analyzeTargetWordsOnly(frames: List<ByteArray>): Pair<String, String> {
        val observations = linkedMapOf<String, MutableList<Double>>()
        var failedFrames = 0
        frames.forEach { frame ->
            val regions = calibratedRegionsForFrame(frame)
            if (regions == null) { failedFrames++; return@forEach }
            val result = runCatching { WordSearchOcrScanner.scanTargetBox(frame, regions.first) }
                .getOrElse {
                    failedFrames++
                    android.util.Log.w("GamePilotTargetOCR", "Target-only OCR failed for a frame.", it)
                    return@forEach
                }
            val words = result.optJSONArray("words") ?: JSONArray()
            for (index in 0 until words.length()) {
                val item = words.optJSONObject(index) ?: continue
                val word = item.optString("text").uppercase()
                val confidence = item.optDouble("confidence", 0.0)
                if (word.matches(Regex("[A-Z]{2,20}")) && confidence >= 0.82) {
                    observations.getOrPut(word) { mutableListOf() }.add(confidence)
                }
            }
        }
        val stableWords = observations.filterValues { it.size >= 2 }
        val averageConfidence = stableWords.values.flatMap { it }.average().takeIf { it.isFinite() } ?: 0.0
        val verified = stableWords.size >= 2 && averageConfidence >= 0.82 && failedFrames == 0
        val wordList = stableWords.keys.sorted()
        val prefs = getSharedPreferences(FloatingAssistantService.CALIBRATION_PREFS, MODE_PRIVATE)
        prefs.edit()
            .putString(EXTRA_VERIFIED_TARGET_WORDS, if (verified) JSONArray(wordList).toString() else "[]")
            .putBoolean(EXTRA_TARGET_WORDS_VERIFIED, verified)
            .apply()
        val debug = buildString {
            append("SCAN STAGE: TARGET WORDS ONLY\\n")
            append("Target crop: ").append(if (verified) "verified" else "needs review").append("\\n")
            append("Stable words (>=2/3 frames): ").append(wordList.joinToString(", ").ifBlank { "none" }).append("\\n")
            append("Average confidence: ").append(String.format(java.util.Locale.US, "%.2f", averageConfidence)).append("\\n")
            append("Frames: ").append(frames.size - failedFrames).append("/").append(frames.size).append(" valid\\n")
            append("Puzzle Grid OCR: NOT RUN\\n")
            append("Word matching / swipe: NOT RUN")
        }
        val message = if (verified) {
            "TARGET WORDS SCAN SUCCESSFUL. ${wordList.size} stable words saved. Puzzle Grid has not been scanned; tap the separate grid-scan step next."
        } else {
            "TARGET WORDS SCAN NEEDS REVIEW. The Target Words crop did not produce at least two stable words across two frames. Puzzle Grid was not scanned. No swipe was sent."
        }
        return message to debug
    }
    /**
     * Stage 2: independently OCR only the calibrated Puzzle Grid crop.
     * Requires a previously verified Target Words scan. Never matches or swipes.
     */
    private fun analyzePuzzleGridOnly(frames: List<ByteArray>): Pair<String, String> {
        val prefs = getSharedPreferences(FloatingAssistantService.CALIBRATION_PREFS, MODE_PRIVATE)
        if (!prefs.getBoolean(EXTRA_TARGET_WORDS_VERIFIED, false)) {
            return "PUZZLE GRID SCAN BLOCKED. Run and verify Target Words Scan first. No swipe was sent." to
                "SCAN STAGE: PUZZLE GRID ONLY\\nTarget Words verification: missing\\nGrid OCR: NOT RUN\\nWord matching / swipe: NOT RUN"
        }
        val votes = linkedMapOf<Int, MutableMap<Char, Int>>()
        var validFrames = 0
        var rows = 0
        var columns = 0
        var cropWidth = 0
        var cropHeight = 0
        val frameReports = mutableListOf<String>()
        var calibrationFailures = 0
        frames.forEachIndexed { frameIndex, frame ->
            val regions = calibratedRegionsForFrame(frame)
            if (regions == null) {
                calibrationFailures++
                frameReports.add("F${frameIndex + 1}: calibration-invalid")
                return@forEachIndexed
            }
            val result = runCatching { WordSearchOcrScanner.scanGridBox(frame, regions.second) }
                .getOrElse {
                    android.util.Log.w("GamePilotGridOCR", "Grid-only OCR failed for a frame.", it)
                    frameReports.add("F${frameIndex + 1}: exception")
                    return@forEachIndexed
                }
            cropWidth = maxOf(cropWidth, result.optInt("gridCropWidth", 0))
            cropHeight = maxOf(cropHeight, result.optInt("gridCropHeight", 0))
            val diagnostics = result.optJSONObject("diagnostics") ?: JSONObject()
            val frameRows = diagnostics.optInt("boardGeometryRows", 0)
            val frameColumns = diagnostics.optInt("boardGeometryColumns", 0)
            val ocrStatus = diagnostics.optString("status", result.optString("status", "unknown"))
            val detected = diagnostics.optBoolean("boardGeometryDetected", false)
            val elementCount = diagnostics.optInt("elementCount", 0)
            val letterCount = diagnostics.optInt("singleLetterCount", 0)
            val errorReason = diagnostics.optString("reason", "").take(180)
            val boardCropPassLetters = diagnostics.optInt("boardCropPassLetters", 0)
            val cellCropAttempts = diagnostics.optInt("cellCropAttempts", 0)
            val cellCropAccepted = diagnostics.optInt("cellCropAccepted", 0)
            frameReports.add("F${frameIndex + 1}: ${ocrStatus}, crop=${result.optInt("gridCropWidth", 0)}x${result.optInt("gridCropHeight", 0)}, geometry=${frameRows}x${frameColumns}, detected=${detected}, letters=${letterCount}/elements=${elementCount}, boardCropLetters=${boardCropPassLetters}, cellCrop=${cellCropAccepted}/${cellCropAttempts}, reason=${errorReason.ifBlank { "none" }}")
            if (frameRows <= 0 || frameColumns <= 0) return@forEachIndexed
            if (rows != 0 && (rows != frameRows || columns != frameColumns)) return@forEachIndexed
            rows = frameRows
            columns = frameColumns
            val lines = result.optJSONArray("lines") ?: JSONArray()
            // Several OCR passes can report the same physical cell (full-frame,
            // grid-crop and isolated-cell OCR). Keep the strongest observation for
            // each cell instead of allowing a later, weaker duplicate to overwrite it.
            val frameCells = mutableMapOf<Int, Pair<Char, Double>>()
            for (i in 0 until lines.length()) {
                val item = lines.optJSONObject(i) ?: continue
                val token = item.optString("text").uppercase()
                if (token.length != 1 || token[0] !in 'A'..'Z') continue
                val centerX = (item.optDouble("left") + item.optDouble("right")) / 2.0
                val centerY = (item.optDouble("top") + item.optDouble("bottom")) / 2.0
                if (centerX !in 0.0..1.0 || centerY !in 0.0..1.0) continue
                val x = (centerX * columns).toInt().coerceIn(0, columns - 1)
                val y = (centerY * rows).toInt().coerceIn(0, rows - 1)
                val cell = y * columns + x
                val confidence = item.optDouble("confidence", 0.0)
                val previous = frameCells[cell]
                if (previous == null || confidence > previous.second) {
                    frameCells[cell] = token[0] to confidence
                }
            }
            val frameTotalCells = frameRows * frameColumns
            val frameMissingCells = (0 until frameTotalCells)
                .filterNot { frameCells.containsKey(it) }
                .joinToString(",") { cell ->
                    "R${cell / frameColumns + 1}C${cell % frameColumns + 1}"
                }
            if (frameReports.isNotEmpty()) {
                frameReports[frameReports.lastIndex] = frameReports.last() +
                    ", mappedCells=${frameCells.size}/${frameTotalCells}, missing=${frameMissingCells.ifBlank { "none" }}"
            }
            if (frameCells.isEmpty()) return@forEachIndexed
            validFrames++
            frameCells.forEach { (cell, observation) ->
                val letter = observation.first
                val byLetter = votes.getOrPut(cell) { mutableMapOf() }
                byLetter[letter] = (byLetter[letter] ?: 0) + 1
            }
        }
        val total = rows * columns
        val stable = votes.mapNotNull { (cell, byLetter) ->
            val winner = byLetter.maxByOrNull { it.value } ?: return@mapNotNull null
            if (winner.value >= 2) cell to winner.key else null
        }.toMap()
        val verified = rows > 0 && columns > 0 && total > 0 && stable.size == total && validFrames >= 2
        val stableMissingCells = if (total > 0) {
            (0 until total).filterNot { stable.containsKey(it) }.joinToString(",") { cell ->
                "R${cell / columns + 1}C${cell % columns + 1}"
            }
        } else "unknown"
        val gridText = if (verified) (0 until rows).joinToString("/") { row ->
            (0 until columns).mapNotNull { col -> stable[row * columns + col] }.joinToString("")
        } else "incomplete"
        val debug = buildString {
            append("SCAN STAGE: PUZZLE GRID ONLY\\n")
            append("Grid crop: ").append(if (verified) "verified" else "needs review").append("\\n")
            append("Grid dimensions: ").append(rows).append(" x ").append(columns).append("\\n")
            append("Stable cells: ").append(stable.size).append("/").append(total).append("\\n")
            append("Missing stable cells: ").append(stableMissingCells.ifBlank { "none" }).append("\\n")
            append("Valid frames: ").append(validFrames).append("/").append(frames.size).append("\\n")
            append("Calibration failures: ").append(calibrationFailures).append("\\n")
            append("Crop size: ").append(cropWidth).append(" x ").append(cropHeight).append("\\n")
            append("Frame diagnostics: ").append(frameReports.joinToString(" | ")).append("\\n")
            append("Grid rows: ").append(gridText).append("\\n")
            append("Target Words OCR: NOT RUN\\n")
            append("Word matching / swipe: NOT RUN")
        }
        val message = if (verified) {
            "PUZZLE GRID SCAN SUCCESSFUL. $rows x $columns grid verified. Word matching is still disabled; no swipe was sent."
        } else {
            "PUZZLE GRID SCAN NEEDS REVIEW. Only ${stable.size}/$total stable cells were verified across frames. No word matching or swipe was performed."
        }
        return message to debug
    }

    private fun analyzeFrames(frames: List<ByteArray>, expected: JSONObject?): AnalysisOutcome {
        var connection: HttpURLConnection? = null
        try {
            val frameArray = JSONArray()
            frames.forEach { bytes ->
                frameArray.put(JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("imageBase64", Base64.encodeToString(bytes, Base64.NO_WRAP)))
            }
            val request = JSONObject()
                .put("frames", frameArray)
                .put("autonomousMode", autonomousMode)
            val activePackage = GamePilotAccessibilityService.foregroundPackageName.orEmpty()
            request.put("packageName", activePackage)
            // Capture is explicitly initiated from GAMEPILOT's game workflow. Do not
            // gate on Accessibility's foreground package: OEM game spaces can report
            // their own package (for example com.oplus.games) while the puzzle is visible.
            // The backend accepts local OCR only after strict board/target validation.
            // Word Search Explorer runs through the local-only pipeline. Each frame is
            // parsed on-device; at least two frames must agree on the complete target
            // state before a swipe can be planned or a previous swipe verified.
            val calibrationPrefs = getSharedPreferences(FloatingAssistantService.CALIBRATION_PREFS, MODE_PRIVATE)
            val calibratedMode = calibrationPrefs.getBoolean(FloatingAssistantService.CALIBRATION_READY, false)
            val frameOcrResults = frames.mapNotNull { frame ->
                val regions = if (calibratedMode) calibratedRegionsForFrame(frame) else null
                if (calibratedMode && regions == null) {
                    android.util.Log.w("GamePilotLocalOCR", "Saved target/grid calibration is invalid for this frame; skipping OCR.")
                    null
                } else {
                    runCatching {
                        if (regions != null) WordSearchOcrScanner.scan(frame, regions.first, regions.second)
                        else WordSearchOcrScanner.scan(frame)
                    }.onFailure { error ->
                        android.util.Log.w("GamePilotLocalOCR", "Local frame OCR failed closed.", error)
                    }.getOrNull()
                }
            }
            // Merge corresponding OCR positions across the three frames. A
            // letter/target is retained only with matching text in >=2 frames.
            val fusedOcr = LocalWordSearchEngine.fuseFrames(frameOcrResults)
            val consensus = LocalWordSearchEngine.analyze(fusedOcr, expected)
            val localDebug = localDebugDetails(consensus)
            if (!consensus.ready) {
                val reason = consensus.reason
                val verification = if (expected != null) "uncertain" else "not-required"
                val board = consensus.boardState
                val queue = consensus.wordQueue
                return AnalysisOutcome(
                    message = "LOCAL-ONLY MODE: $reason No cloud/API request was made and no swipe was sent.",
                    verificationStatus = verification,
                    gamePhase = if (board != null) "gameplay" else "unknown",
                    level = consensus.level,
                    confidence = if (board != null) 0.99 else 0.0,
                    plannerReason = reason,
                    observedBoardState = board,
                    plannerStatus = "local-uncertain",
                    wordQueue = queue,
                    debugDetails = localDebug
                )
            }
            val expectedWord = expected?.optString("word")?.uppercase()
            val verified = expectedWord.isNullOrBlank() || (0 until consensus.completedWords.length())
                .any { consensus.completedWords.optString(it).equals(expectedWord, true) }
            val localNextExpected = consensus.nextWord?.let {
                JSONObject().put("type", "word-search-selection").put("word", it)
            }
            val localStatus = buildString {
                append("LOCAL-ONLY MODE: ").append(consensus.reason)
                append(" Grid ").append(consensus.diagnostics.optInt("gridRows"))
                    .append("x").append(consensus.diagnostics.optInt("gridColumns")).append(".")
                append(" Targets ").append(consensus.completedWords.length()).append("/")
                    .append(consensus.allWords.length()).append(" completed.")
                if (expectedWord != null) append(" Previous move ").append(expectedWord)
                    .append(if (verified) " verified locally." else " not verified locally.")
            }
            return AnalysisOutcome(
                message = localStatus,
                swipe = consensus.swipe,
                nextExpectedMove = localNextExpected,
                verificationStatus = if (expectedWord == null) "not-required" else if (verified) "passed" else "failed",
                gamePhase = "gameplay",
                level = consensus.level,
                confidence = 0.99,
                plannerReason = consensus.reason,
                observedBoardState = consensus.boardState,
                plannerStatus = if (consensus.activeWords.length() == 0) "all-words-found-awaiting-completion" else if (consensus.swipe != null) "planned" else "local-uncertain",
                wordQueue = consensus.wordQueue,
                debugDetails = localDebug
            )

            val completedSnapshot = synchronized(completedWordSet) { completedWordSet.toList() }
            request.put("completedWords", JSONArray(completedSnapshot))
            val body = request.toString()
            connection = (URL(API_BASE_URL + "/api/game/analyze").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 20000
                readTimeout = 60000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
            }
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val responseCode = connection.responseCode
            val contentType = connection.contentType.orEmpty()
            val stream = if (responseCode in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (responseText.isBlank()) {
                return AnalysisOutcome(
                    "Vision API returned an empty response (HTTP " + responseCode + "). Please retry after the server is available.",
                    error = true
                )
            }
            if (!contentType.contains("json", ignoreCase = true) || !responseText.trimStart().startsWith("{")) {
                android.util.Log.e(
                    "GamePilotVision",
                    "Vision API returned non-JSON response. HTTP " + responseCode + ", content type: " + contentType
                )
                return AnalysisOutcome(
                    "Vision API server returned a web page instead of JSON (HTTP " + responseCode +
                        "). The server may be restarting or unavailable. Please wait a moment and try again.",
                    error = true
                )
            }
            val json = try {
                JSONObject(responseText)
            } catch (parseError: Exception) {
                android.util.Log.e("GamePilotVision", "Vision API returned malformed JSON", parseError)
                return AnalysisOutcome("Vision API returned invalid JSON. Please retry in a moment.", error = true)
            }
            if (responseCode !in 200..299 || !json.optBoolean("success")) {
                return AnalysisOutcome(
                    json.optString("message", "Vision analysis is temporarily unavailable (HTTP " + responseCode + ")."),
                    error = true
                )
            }

            val confidence = json.optDouble("confidence", 0.0)
            val action = json.optJSONObject("action")
            val swipe = if (json.optBoolean("isGameScreen") &&
                action?.optString("type") == "swipe" && confidence >= MIN_CONFIDENCE) {
                floatArrayOf(
                    action.getDouble("startX").toFloat(),
                    action.getDouble("startY").toFloat(),
                    action.getDouble("endX").toFloat(),
                    action.getDouble("endY").toFloat()
                )
            } else null

            val verificationObject = json.optJSONObject("verification")
            val verification = verificationObject?.optString("status") ?: "not-required"
            val verificationDetail = if (verificationObject != null && verification != "not-required") {
                val checkedWord = verificationObject.optString("word").takeIf { it.isNotBlank() }
                val observedState = verificationObject.optString("observedState").takeIf { it.isNotBlank() }
                val pending = verificationObject.optJSONArray("observedPendingWords")
                val found = verificationObject.optJSONArray("observedFoundWords")
                buildString {
                    if (checkedWord != null) append("WORD CHECK: ").append(checkedWord).append("\n")
                    if (observedState != null) append("OBSERVED STATE: ").append(observedState.uppercase()).append("\n")
                    if (pending != null) append("ACTIVE: ").append((0 until pending.length()).joinToString(", ") { pending.optString(it) }).append("\n")
                    if (found != null) append("COMPLETED: ").append((0 until found.length()).joinToString(", ") { found.optString(it) })
                }.trim()
            } else ""
            val nextExpected = json.optJSONObject("expectedMove")
            val observedBoardState = json.optJSONObject("boardState")?.let { JSONObject(it.toString()) }
            val gamePhase = json.optString("gamePhase", "unknown")
            val isAdScreen = json.optBoolean("isAdScreen") || gamePhase == "ad"
            val adButton = json.optJSONObject("adCloseButton")
            val adCloseButton = if (adButton != null && adButton.has("x") && adButton.has("y")) floatArrayOf(adButton.optDouble("x", -1.0).toFloat(), adButton.optDouble("y", -1.0).toFloat()).takeIf { it.all { value -> value in 0f..1f } } else null
            val adCloseConfidence = json.optDouble("adCloseConfidence", 0.0)
            val plannerReason = json.optJSONObject("planner")?.optString("reason")?.takeIf { it.isNotBlank() }
            val level = if (json.isNull("level")) null else json.optString("level").takeIf { it.isNotBlank() }
            val button = json.optJSONObject("nextLevelButton")
            val nextLevelButton = if (button != null && button.has("x") && button.has("y")) floatArrayOf(button.optDouble("x", -1.0).toFloat(), button.optDouble("y", -1.0).toFloat()).takeIf { it.all { value -> value in 0f..1f } } else null
            val observation = json.optString("observation", "No observation.")
            val plannerObject = json.optJSONObject("planner")
            val plannerStatus = plannerObject?.optString("status") ?: "unknown"
            val wordQueue = json.optJSONObject("wordQueue")?.let { JSONObject(it.toString()) }
            val captureDiagnostics = json.optJSONObject("captureDiagnostics")
            val localOcrDiagnostics = captureDiagnostics?.optJSONObject("localOcr")
            val diagnosticDetails = buildString {
                if (captureDiagnostics != null) {
                    append("CAPTURE CHECK\n")
                    append("Frames: ").append(captureDiagnostics.optInt("framesReceived", 0))
                        .append(" | Package: ").append(captureDiagnostics.optString("packageName", "unknown")).append("\n")
                    val frameBytes = captureDiagnostics.optJSONArray("frameBytes")
                    if (frameBytes != null) append("Frame sizes: ").append((0 until frameBytes.length()).joinToString(", ") { (frameBytes.optLong(it) / 1024).toString() + " KB" }).append("\n")
                }
                if (localOcrDiagnostics != null) {
                    append("LOCAL OCR CHECK\n")
                    append("Status: ").append(localOcrDiagnostics.optString("status", "unknown"))
                        .append(" | Image: ").append(localOcrDiagnostics.optInt("width", 0)).append("x").append(localOcrDiagnostics.optInt("height", 0)).append("\n")
                    append("Tokens: ").append(localOcrDiagnostics.optInt("elementCount", 0))
                        .append(" | Single letters: ").append(localOcrDiagnostics.optInt("singleLetterCount", 0))
                        .append(" | Words: ").append(localOcrDiagnostics.optInt("multiCharacterCount", 0))
                        .append(" | Low confidence: ").append(localOcrDiagnostics.optInt("lowConfidenceCount", 0)).append("\n")
                    append("Level label: ").append(if (localOcrDiagnostics.optBoolean("levelDetected")) "found" else "not found")
                        .append(" | Parser: ").append(if (localOcrDiagnostics.optBoolean("accepted")) "accepted" else "fallback").append("\n")
                    val estimatedRows = localOcrDiagnostics.optInt("estimatedGridRows", 0)
                    val estimatedColumns = localOcrDiagnostics.optInt("estimatedGridColumns", 0)
                    if (estimatedRows > 0 || estimatedColumns > 0) {
                        append("Estimated grid: ").append(estimatedRows).append("x").append(estimatedColumns)
                        val rowCounts = localOcrDiagnostics.optJSONArray("rowCellCounts")
                        if (rowCounts != null) append(" | Row cells: ").append((0 until rowCounts.length()).joinToString(", ") { rowCounts.optInt(it).toString() })
                        append("\n")
                    }
                    val scannerReason = localOcrDiagnostics.optString("scannerReason").takeIf { it.isNotBlank() }
                    if (scannerReason != null) append("SCANNER NOTE: ").append(scannerReason).append("\n")
                    val preview = localOcrDiagnostics.optJSONArray("tokenPreview")
                    if (preview != null && preview.length() > 0) append("OCR TEXT: ").append((0 until preview.length()).joinToString(" / ") { preview.optString(it) }).append("\n")
                    val reason = localOcrDiagnostics.optString("reason").takeIf { it.isNotBlank() }
                    if (reason != null) append("OCR REASON: ").append(reason).append("\n")
                    val parserDiagnostics = localOcrDiagnostics.optJSONObject("parserDiagnostics")
                    if (parserDiagnostics != null && parserDiagnostics.has("targetContrastMedian")) {
                        append("TARGET CONTRAST: median ")
                            .append(parserDiagnostics.optInt("targetContrastMedian"))
                            .append(" | range ")
                        val contrastRange = parserDiagnostics.optJSONArray("targetContrastRange")
                        if (contrastRange != null && contrastRange.length() >= 2) {
                            append(contrastRange.optInt(0)).append("-").append(contrastRange.optInt(1))
                        } else append("n/a")
                        append(" | mode ").append(parserDiagnostics.optString("targetContrastMode", "unknown")).append("\n")
                    }
                }
                val grid = observedBoardState?.optJSONArray("grid")
                if (grid != null && grid.length() > 0) {
                    val rows = (0 until grid.length()).mapNotNull { rowIndex ->
                        val row = grid.optJSONArray(rowIndex)
                        if (row != null) {
                            (0 until row.length()).joinToString("") { colIndex -> row.optString(colIndex, "?") }
                        } else grid.optString(rowIndex).filter { it.isLetter() }
                    }
                    val cols = rows.firstOrNull()?.length ?: 0
                    append("GRID ").append(rows.size).append("x").append(cols).append("\n")
                    rows.forEachIndexed { index, row -> append(String.format("%02d", index + 1)).append("  ").append(row).append("\n") }
                }
                val wordDiagnostics = plannerObject?.optJSONArray("wordDiagnostics")
                if (wordDiagnostics != null && wordDiagnostics.length() > 0) {
                    append("WORD MATCH CHECK\n")
                    for (index in 0 until wordDiagnostics.length()) {
                        val item = wordDiagnostics.optJSONObject(index) ?: continue
                        val status = item.optString("status", "unknown")
                        val mark = when (status) { "unique" -> "✓"; "ambiguous" -> "?"; else -> "✕" }
                        append(mark).append(" ").append(item.optString("word"))
                            .append(" — ").append(status)
                            .append(" (").append(item.optInt("matchCount", 0)).append(" path(s))\n")
                    }
                }
                val unresolved = plannerObject?.optJSONArray("unresolvedWordList")
                if (unresolved != null && unresolved.length() > 0) {
                    append("UNRESOLVED: ")
                    append((0 until unresolved.length()).joinToString(", ") { unresolved.optString(it) })
                }
            }.trim()
            var exactEvidenceMatches = 0
            var evidenceHint: String? = null
            var evidenceRecommendationStatus = "unavailable"
            if (gamePhase == "gameplay" && json.optBoolean("isGameScreen") &&
                confidence >= MIN_CONFIDENCE) {
                val boardState = json.optJSONObject("boardState")
                val evidenceBoard = boardState?.let { toEvidenceBoard(it) }
                if (evidenceBoard != null) {
                    try {
                        val matches = VerifiedLevelEvidenceLibrary.findExactStateEvidence(filesDir, evidenceBoard)
                        exactEvidenceMatches = matches.length()
                        if (exactEvidenceMatches > 0) {
                            val recommendations = mutableSetOf<String>()
                            var sample: JSONObject? = null
                            for (index in 0 until matches.length()) {
                                val item = matches.optJSONObject(index) ?: continue
                                val vehicle = item.optString("movedVehicleId")
                                val direction = item.optString("direction")
                                val distance = item.optInt("distance", 0)
                                if (vehicle.isNotBlank() && direction in setOf("left", "right", "up", "down") && distance > 0) {
                                    recommendations.add(vehicle + "|" + direction + "|" + distance)
                                    if (sample == null) sample = item
                                }
                            }
                            if (recommendations.size == 1 && sample != null) {
                                val recordedVehicle = sample.optString("movedVehicleId")
                                val recordedDirection = sample.optString("direction")
                                val recordedDistance = sample.optInt("distance", 0)
                                val liveFirstMove = json.optJSONObject("planner")?.optJSONObject("firstMove")
                                val liveVehicle = liveFirstMove?.optString("vehicleId").orEmpty()
                                val liveDirection = liveFirstMove?.optString("direction").orEmpty()
                                val liveDistance = liveFirstMove?.optInt("distance", 0) ?: 0
                                evidenceRecommendationStatus = if (liveVehicle == recordedVehicle &&
                                    liveDirection == recordedDirection && liveDistance == recordedDistance) {
                                    "evidence-and-planner-agree"
                                } else "evidence-planner-differ"
                                evidenceHint = "Exact-state training evidence (" + exactEvidenceMatches +
                                    " record(s)): vehicle " + recordedVehicle + " was previously moved " +
                                    recordedDirection + " by " + recordedDistance + " cell(s). " +
                                    if (evidenceRecommendationStatus == "evidence-and-planner-agree") {
                                        "The current planner independently recommends the same move."
                                    } else {
                                        "The current planner differs or has no comparable first move; keep the live planner authoritative."
                                    } + " Training evidence is advisory only and never authorizes a swipe."
                            } else if (recommendations.size > 1) {
                                evidenceRecommendationStatus = "conflicting-evidence"
                                evidenceHint = "Exact-state training records conflict. No training recommendation will be used; the live planner remains authoritative."
                            }
                        }
                    } catch (error: Exception) {
                        android.util.Log.w("GamePilotEvidence", "Could not evaluate exact-state evidence", error)
                    }
                }
            }
            val recognition = json.optJSONObject("recognition")
            val gameName = recognition?.optString("displayName", "Unknown game") ?: "Unknown game"
            val recognitionConfidence = (recognition?.optDouble("confidence", 0.0) ?: 0.0)
                .coerceIn(0.0, 1.0)
            val recognitionStatus = if (recognition?.optBoolean("recognized") == true) {
                "recognized " + (recognitionConfidence * 100).toInt() + "%"
            } else {
                "not verified"
            }
            val message = "Game: " + gameName + " (" + recognitionStatus + "). " +
                observation + " (" + frames.size + " frames, board confidence: " +
                (confidence * 100).toInt() + "%, planner: " + plannerStatus + ")." +
                (plannerReason?.let { " Reason: " + it } ?: "") +
                (if (verificationDetail.isNotBlank()) "\n\n" + verificationDetail else "") +
                (if (diagnosticDetails.isNotBlank()) "\n\n" + diagnosticDetails else "") +
                (evidenceHint?.let { " " + it } ?: "")

            return AnalysisOutcome(
                message, swipe, nextExpected, verification, gamePhase, level, nextLevelButton,
                confidence, plannerReason, isAdScreen, adCloseButton, adCloseConfidence,
                exactEvidenceMatches = exactEvidenceMatches,
                evidenceHint = evidenceHint,
                evidenceRecommendationStatus = evidenceRecommendationStatus,
                observedBoardState = observedBoardState,
                plannerStatus = plannerStatus,
                wordQueue = wordQueue
            )
        } catch (error: Exception) {
            android.util.Log.e("GamePilotVision", "Multi-frame analysis request failed", error)
            return AnalysisOutcome("Could not reach GAMEPILOT vision API: " + error.message, error = true)
        } finally {
            connection?.disconnect()
        }
    }

    private fun handleAnalysisOutcome(outcome: AnalysisOutcome) {
        if (outcome.debugDetails.isNotBlank()) currentDebugDetails = outcome.debugDetails
        if (!autonomousMode) {
            // Manual analysis must refresh the visible queue from this same fresh
            // server scan; previously this branch returned before updateWordQueue().
            if (!outcome.error) {
                updateWordQueue(outcome)
            }
            sendAnalysisResult(
                outcome.message + if (outcome.swipe == null) " No safe move was suggested." else " A move is ready for your confirmation.",
                outcome.swipe,
                outcome.nextExpectedMove?.optString("word")?.takeIf { it.isNotBlank() }
            )
            stopCapture()
            return
        }

        if (!sessionTimeWithinLimits()) {
            stopForLimit()
            return
        }
        if (outcome.error) {
            if (visionProviderRetryCount < MAX_VISION_PROVIDER_RETRIES && sessionTimeWithinLimits()) {
                visionProviderRetryCount += 1
                val retryDelay = VISION_PROVIDER_RETRY_BASE_MS * visionProviderRetryCount
                recordProgress("vision-provider-retry", wordQueueLevel, outcome.message)
                sendStatus("Vision provider temporarily unavailable. Auto Play is still active; retrying automatically " +
                    visionProviderRetryCount + "/" + MAX_VISION_PROVIDER_RETRIES + " in " + (retryDelay / 1000) + "s. Verified words are preserved; no swipe is repeated.")
                scheduleNextScan(retryDelay)
                return
            }
            SessionRecoveryStore.save(this, wordQueueLevel, actionCount, "vision-error-paused", "Vision provider remained unavailable after bounded automatic retries. Verified word progress is saved; a fresh board scan is required before resuming.")
            persistWordProgress()
            sendStatus("Autonomous session paused safely: vision provider is still unavailable after " + MAX_VISION_PROVIDER_RETRIES + " automatic retries. Verified words are saved. Wait, then start Auto Play again; the app will re-check the board before continuing.")
            stopCapture()
            return
        }
        visionProviderRetryCount = 0
        if (outcome.plannerStatus == "local-uncertain") {
            if (localOcrRetryCount < MAX_LOCAL_OCR_RETRIES && sessionTimeWithinLimits()) {
                localOcrRetryCount += 1
                val delay = LOCAL_OCR_RETRY_BASE_MS * localOcrRetryCount
                recordProgress("local-ocr-retry", outcome.level, outcome.message)
                sendStatus("Local OCR recovery: puzzle regions/grid are not verified yet. Taking a fresh multi-frame scan " +
                    localOcrRetryCount + "/" + MAX_LOCAL_OCR_RETRIES + ". No swipe will be sent during recovery.")
                scheduleNextScan(delay)
                return
            }
            sendStatus("Safety stop: local OCR recovery attempts are exhausted. Both puzzle regions and a complete grid must be verified before any swipe. " + outcome.message)
            stopCapture()
            return
        }
        localOcrRetryCount = 0
        updateWordQueue(outcome)

        if (recoveryValidationPending) {
            val recoveryDecision = RecoverySafetyGate.evaluate(
                gamePhase = outcome.gamePhase,
                confidence = outcome.confidence,
                hasBoardState = outcome.observedBoardState != null,
                hasSwipe = outcome.swipe != null,
                hasNextExpectedMove = outcome.nextExpectedMove != null,
                isAdScreen = outcome.isAdScreen
            )
            if (recoveryDecision != RecoverySafetyGate.Decision.REVALIDATED) {
                sendStatus("Recovery safety stop: the fresh screen did not produce a high-confidence playable board and verified plan. No move was sent. Check the game manually, then start a new capture.")
                stopCapture()
                return
            }
            val saved = SessionRecoveryStore.save(
                this,
                outcome.level,
                actionCount,
                "recovery-revalidated",
                "Fresh gameplay board, confidence threshold, structured board state and solver move were verified. The active Auto Play session is continuing."
            )
            recoveryValidationPending = false
            if (!saved) {
                sendStatus("Recovery check passed, but the checkpoint could not be updated. Safety stop: no move was executed.")
                stopCapture()
                return
            }
            sendStatus("Recovery check passed: fresh board and solver plan verified. Continuing the same Auto Play session automatically.")
        }

        if (outcome.isAdScreen || outcome.gamePhase == "ad") {
            if (adStartedAt == 0L) adStartedAt = SystemClock.elapsedRealtime()
            if (SystemClock.elapsedRealtime() - adStartedAt > MAX_AD_WAIT_MS) {
                sendStatus("Safety stop: advertisement did not finish within the wait limit. No ad content was clicked.")
                stopCapture()
                return
            }
            val closeButton = outcome.adCloseButton
            if (!adCloseTapSent && closeButton != null && outcome.adCloseConfidence >= AD_CLOSE_CONFIDENCE) {
                val closeIntent = Intent(GamePilotAccessibilityService.ACTION_EXECUTE_TAP)
                    .setPackage(packageName)
                    .putExtra(GamePilotAccessibilityService.EXTRA_X, closeButton[0])
                    .putExtra(GamePilotAccessibilityService.EXTRA_Y, closeButton[1])
                sendBroadcast(closeIntent)
                adCloseTapSent = true
                actionCount += 1
                recordProgress("verified-ad-close-tap", outcome.level, "Tapped only the clearly detected ad close X; did not interact with ad content.")
                sendStatus("Ad close X verified and tapped. Checking that the ad has closed before resuming the game.")
                scheduleNextScan()
            } else {
                sendStatus(if (adCloseTapSent) "Waiting for the advertisement to close..." else "Advertisement detected. Waiting for its close X to become clearly visible; no ad content will be clicked.")
                captureHandler?.postDelayed({ if (sessionTimeWithinLimits()) { capturedFrames.clear(); lastFrameAt = 0L; captureReady = true } else stopForLimit() }, AD_POLL_INTERVAL_MS)
            }
            return
        } else if (adStartedAt != 0L) {
            adStartedAt = 0L
            adCloseTapSent = false
            sendStatus("Advertisement closed. Rescanning the game board before continuing.")
        }

        if (pendingLevelTransition) {
            if (outcome.gamePhase == "loading") {
                scheduleNextScan()
                sendStatus("Level transition is loading. Waiting for the next level screen.")
                return
            }
            if (outcome.gamePhase != "gameplay" ||
                completedLevelBeforeTransition == null ||
                outcome.level == null ||
                outcome.level == completedLevelBeforeTransition) {
                LevelProgressTracker.recordFailure(
                    this, completedLevelBeforeTransition,
                    "The next level did not present a distinct, verified gameplay level label."
                )
                sendStatus("Safety stop: the next level could not be verified after the completion button was tapped.")
                stopCapture()
                return
            }
            val fromLevel = completedLevelBeforeTransition.orEmpty()
            val transitionSaved = LevelProgressTracker.recordVerifiedTransition(
                this, fromLevel, outcome.level.orEmpty(), outcome.confidence
            )
            recordProgress(
                if (transitionSaved) "level-progression-verified" else "level-progression-journal-save-failed",
                fromLevel,
                "Next gameplay level verified as " + outcome.level + ". Local progression record saved=" + transitionSaved
            )
            SessionRecoveryStore.save(this, outcome.level, actionCount, "next-level-verified", "Previous level " + fromLevel + " completed; next level independently detected.")
            pendingLevelTransition = false
            completedLevelBeforeTransition = null
            expectedMove = null
            sendStatus("Level completed. Next gameplay screen verified. Continuing autonomous play.")
        }

        if (outcome.plannerStatus == "all-words-found-awaiting-completion") {
            expectedMove = null
            sendStatus("All target words are marked found. Waiting for the game to confirm level completion.")
            scheduleNextScan()
            return
        }

        if (outcome.gamePhase == "level-complete") {
            val completionSaved = LevelProgressTracker.recordCompletion(
                this, outcome.level, outcome.confidence, outcome.message
            )
            recordProgress(
                if (completionSaved) "level-completion-recorded" else "level-completion-record-save-failed",
                outcome.level,
                "Explicit level-complete popup detected. Local evidence saved=" + completionSaved
            )
            SessionRecoveryStore.save(
                this,
                outcome.level,
                actionCount,
                "level-complete-paused",
                "Level completion popup verified. Auto Play paused for the user."
            )
            sendStatus("LEVEL COMPLETE! Victory popup verified. Auto Play is paused. No next-level button was tapped.")
            stopCapture()
            return
        }

        if (outcome.gamePhase == "level-failed") {
            LevelProgressTracker.recordFailure(this, outcome.level, outcome.message)
            SessionRecoveryStore.save(this, outcome.level, actionCount, "level-failed", "Automatic retry is disabled; inspect the game manually before starting a fresh session.")
            recordProgress("level-failed", outcome.level, outcome.message)
            sendStatus("Game reports a failed level. Automatic retry is disabled; session stopped safely.")
            stopCapture()
            return
        }

        if (outcome.gamePhase == "loading") {
            sendStatus("Game is loading. Waiting before the next observation.")
            scheduleNextScan()
            return
        }

        if (expectedMove != null && outcome.verificationStatus != "passed") {
            val boardStillClear = outcome.gamePhase == "gameplay" &&
                outcome.observedBoardState != null &&
                outcome.confidence >= MIN_CONFIDENCE &&
                !outcome.isAdScreen
            if (boardStillClear && verificationRetryCount < MAX_VERIFICATION_RETRIES) {
                verificationRetryCount += 1
                recordProgress("move-verification-retry", outcome.level, outcome.message)
                sendStatus("The word is not confirmed yet. Keeping Auto Play active and rescanning in " +
                    (verificationRetryCount) + "/" + MAX_VERIFICATION_RETRIES +
                    ". No duplicate swipe will be sent.")
                scheduleNextScan(VERIFICATION_RETRY_DELAY_MS)
                return
            }
            recordProgress("move-verification-failed", outcome.level, outcome.message)
            sendStatus("Safety stop: the previous move remained unverified after " +
                verificationRetryCount + " retry scan(s). " + outcome.message)
            stopCapture()
            return
        }
        if (expectedMove != null && outcome.verificationStatus == "passed") {
            verificationRetryCount = 0
            val verifiedMove = expectedMove ?: return
            val verifiedWord = verifiedMove.optString("word").uppercase().takeIf { it.matches(Regex("[A-Z]{2,20}")) }
            if (verifiedWord != null) {
                synchronized(completedWordSet) { completedWordSet.add(verifiedWord) }
                persistWordProgress()
                sendStatus("Verified word $verifiedWord. Updating the queue and selecting the next pending word.")
            }
            val isWordSearchMove = verifiedMove.optString("type") == "word-search-selection"
            val observedBoard = outcome.observedBoardState
            val saved = isWordSearchMove || (observedBoard != null && LiveMoveVerificationJournal.append(
                filesDir,
                verifiedMove,
                observedBoard,
                outcome.level,
                outcome.confidence
            ))
            expectedMove = null
            SessionRecoveryStore.save(this, outcome.level, actionCount, "move-verified", "Last move passed server verification. A fresh scan is required before the next action.")
            recordProgress(
                if (isWordSearchMove) "word-search-word-verified" else if (saved) "move-verified-and-recorded" else "move-verified-journal-save-failed",
                outcome.level,
                if (isWordSearchMove) "The selected word was explicitly detected in the game's found-word list."
                else if (saved) "Server verification passed; expected vehicle position matched and local audit record was saved."
                else "Server verification passed, but the local audit record could not be saved. No action authority was granted."
            )
        }
        if (actionCount >= MAX_AUTONOMOUS_ACTIONS) {
            stopForLimit()
            return
        }
        val move = outcome.swipe
        val nextExpected = outcome.nextExpectedMove
        if (move == null || nextExpected == null) {
            sendStatus("Autonomous session stopped: no verified next move is available. " + outcome.message)
            stopCapture()
            return
        }

        if (awaitingGestureResult) {
            sendStatus("Waiting for the previous Touch Bridge gesture result. No additional swipe will be sent.")
            return
        }
        if (move.size != 4 || move.any { it !in 0f..1f }) {
            pendingExpectedMove = null
            pendingMoveLevel = null
            awaitingGestureResult = false
            sendStatus("Safety stop: the automatic swipe coordinates are invalid. No gesture was sent.")
            stopCapture()
            return
        }

        pendingExpectedMove = JSONObject(nextExpected.toString())
        pendingMoveLevel = outcome.level
        awaitingGestureResult = true
        sendStatus("Verified move ready. Hiding the floating panel and icon before the swipe...")
        // Remove BOTH overlay windows before Touch Bridge injects the gesture.
        // The 350 ms handoff gives WindowManager time to detach them so the
        // game receives the swipe rather than the assistant overlay.
        sendBroadcast(Intent(FloatingAssistantService.ACTION_HIDE_OVERLAYS).setPackage(packageName))
        captureHandler?.postDelayed({
            if (!awaitingGestureResult) return@postDelayed
            val executeIntent = Intent(GamePilotAccessibilityService.ACTION_EXECUTE_SWIPE)
                .setPackage(packageName)
                .putExtra(GamePilotAccessibilityService.EXTRA_START_X, move[0])
                .putExtra(GamePilotAccessibilityService.EXTRA_START_Y, move[1])
                .putExtra(GamePilotAccessibilityService.EXTRA_END_X, move[2])
                .putExtra(GamePilotAccessibilityService.EXTRA_END_Y, move[3])
            sendBroadcast(executeIntent)
            sendStatus("Swipe sent with assistant overlays hidden. Waiting for Touch Bridge, then a fresh capture + analysis...")
            captureHandler?.postDelayed({
                if (awaitingGestureResult) {
                    awaitingGestureResult = false
                    pendingExpectedMove = null
                    pendingMoveLevel = null
                    sendStatus("Safety stop: Touch Bridge did not report a result in time. No further move will be attempted.")
                    stopCapture()
                }
            }, GESTURE_RESULT_TIMEOUT_MS)
        }, 350L)
    }

    private fun localDebugDetails(result: LocalWordSearchEngine.Result): String = buildString {
        val d = result.diagnostics
        append("LOCAL WORD SEARCH DEBUG\n")
        append("Stage: ").append(d.optString("stage", if (result.ready) "VALIDATED" else "RECOVERY NEEDED")).append("\n")
        append("Two regions: ").append(d.optString("twoRegionDetection", "not verified")).append("\n")
        append("Grid: ").append(d.optInt("gridRows", d.optInt("estimatedGridRows", 0)))
            .append(" x ").append(d.optInt("gridColumns", d.optInt("estimatedGridColumns", 0)))
            .append(" | status: ").append(d.optString("gridRegionStatus", "not verified")).append("\n")
        append("Target box: ").append(d.optString("targetRegionStatus", "not verified"))
            .append(" | candidates: ").append(d.optInt("targetRegionCandidateCount", 0))
            .append(" | groups: ").append(d.optInt("targetRegionGroupCount", 0)).append("\n")
        val targets = (0 until result.allWords.length()).joinToString(", ") { result.allWords.optString(it) }
        val pending = (0 until result.activeWords.length()).joinToString(", ") { result.activeWords.optString(it) }
        val completed = (0 until result.completedWords.length()).joinToString(", ") { result.completedWords.optString(it) }
        append("Target words: ").append(targets.ifBlank { "none detected" }).append("\n")
        append("Pending: ").append(pending.ifBlank { "none" }).append("\n")
        append("Completed: ").append(completed.ifBlank { "none" }).append("\n")
        append("Found paths: ").append(d.optInt("foundPathCount", 0))
        val preview = d.optJSONArray("gridPreview")
        if (preview != null && preview.length() > 0) {
            append("\nGRID PREVIEW\n")
            for (i in 0 until preview.length()) append(preview.optString(i)).append("\n")
        }
        append("Decision: ").append(if (result.ready && result.swipe != null) "verified candidate available" else "NO SWIPE — verification incomplete")
    }

    private fun toEvidenceBoard(board: JSONObject): JSONObject? {
        if (board.optInt("width", 0) != 6 || board.optInt("height", 0) != 6) return null
        val vehicles = board.optJSONArray("vehicles") ?: return null
        val targetId = board.optString("targetId", "X")
        val cars = JSONArray()
        for (index in 0 until vehicles.length()) {
            val vehicle = vehicles.optJSONObject(index) ?: return null
            val rawId = vehicle.optString("id")
            val id = if (rawId == targetId) "X" else rawId.uppercase().filter { it.isLetterOrDigit() }.take(3)
            if (id.isBlank()) return null
            cars.put(JSONObject()
                .put("id", id)
                .put("orientation", vehicle.optString("orientation"))
                .put("row", vehicle.optInt("row", -1))
                .put("col", vehicle.optInt("col", -1))
                .put("length", vehicle.optInt("length", -1)))
        }
        return JSONObject().put("size", 6).put("cars", cars)
    }

    private fun updateWordQueue(outcome: AnalysisOutcome) {
        val queue = outcome.wordQueue ?: return
        val allWords = queue.optJSONArray("allWords") ?: JSONArray()
        val serverCompleted = queue.optJSONArray("completedWords") ?: JSONArray()
        val boardFound = outcome.observedBoardState?.optJSONArray("foundWords") ?: JSONArray()
        // Completion is trusted only when the server explicitly confirms that
        // every target tile was independently classified on this fresh scan.
        val classificationCertain = queue.optBoolean("classificationCertain", false)

        // Replace the queue from this fresh board scan instead of appending to
        // old state. This removes stale entries and prevents already-faded
        // words from being treated as pending after a level/board refresh.
        val scannedWords = LinkedHashSet<String>()
        for (index in 0 until allWords.length()) {
            val word = allWords.optString(index).uppercase()
            if (word.matches(Regex("[A-Z]{2,20}"))) scannedWords.add(word)
        }

        val scannedCompleted = LinkedHashSet<String>()
        if (classificationCertain) {
            for (index in 0 until serverCompleted.length()) {
                val word = serverCompleted.optString(index).uppercase()
                if (word.matches(Regex("[A-Z]{2,20}")) && scannedWords.contains(word)) {
                    scannedCompleted.add(word)
                }
            }
            for (index in 0 until boardFound.length()) {
                val word = boardFound.optString(index).uppercase()
                if (word.matches(Regex("[A-Z]{2,20}")) && scannedWords.contains(word)) {
                    scannedCompleted.add(word)
                }
            }
        }

        synchronized(wordQueueWords) {
            if (outcome.level != null) wordQueueLevel = outcome.level
            wordQueueWords.clear()
            wordQueueWords.addAll(scannedWords)
            synchronized(completedWordSet) {
                completedWordSet.clear()
                completedWordSet.addAll(scannedCompleted)
            }
        }
        persistWordProgress()
        sendWordQueueUpdate()
    }

    private fun persistWordProgress() {
        val allWords = synchronized(wordQueueWords) { wordQueueWords.toList() }
        val completed = synchronized(completedWordSet) { completedWordSet.toList() }
        SessionRecoveryStore.saveWordProgress(this, wordQueueLevel, allWords, completed)
    }

    private fun sendWordQueueUpdate() {
        val display = synchronized(wordQueueWords) {
            val completed = synchronized(completedWordSet) { completedWordSet.toSet() }
            val total = wordQueueWords.size
            val done = wordQueueWords.count { completed.contains(it) }
            val rows = wordQueueWords.map { word ->
                (if (completed.contains(word)) "✓ " else "○ ") + word
            }
            "WORD QUEUE  $done/$total\n" + if (rows.isEmpty()) "Waiting for target words..." else rows.joinToString("   ")
        }
        sendBroadcast(Intent(ACTION_ANALYSIS_RESULT).setPackage(packageName)
            .putExtra(EXTRA_WORD_QUEUE, display))
    }

    private fun scheduleNextScan(delayMs: Long = VERIFY_DELAY_MS) {
        capturedFrames.clear()
        lastFrameAt = 0L
        captureHandler?.postDelayed({
            if (sessionTimeWithinLimits()) captureReady = true else stopForLimit()
        }, delayMs)
    }

    private fun recordProgress(event: String, level: String?, details: String) {
        try {
            val preferences = getSharedPreferences(PROGRESS_PREFS, MODE_PRIVATE)
            val history = try { JSONArray(preferences.getString(PROGRESS_HISTORY, "[]") ?: "[]") } catch (_: Exception) { JSONArray() }
            history.put(JSONObject()
                .put("event", event)
                .put("level", level ?: JSONObject.NULL)
                .put("details", details.take(500))
                .put("actionCount", actionCount)
                .put("elapsedMs", (SystemClock.elapsedRealtime() - sessionStartedAt).coerceAtLeast(0L))
                .put("timestamp", System.currentTimeMillis()))
            while (history.length() > MAX_PROGRESS_EVENTS) history.remove(0)
            preferences.edit().putString(PROGRESS_HISTORY, history.toString()).apply()
        } catch (error: Exception) {
            android.util.Log.w("GamePilotMemory", "Could not persist gameplay history", error)
        }
    }

    private fun sessionIsWithinLimits(): Boolean =
        actionCount < MAX_AUTONOMOUS_ACTIONS && sessionTimeWithinLimits()

    private fun sessionTimeWithinLimits(): Boolean =
        sessionStartedAt == 0L || SystemClock.elapsedRealtime() - sessionStartedAt < MAX_SESSION_DURATION_MS

    private fun stopForLimit() {
        sendStatus("Autonomous session stopped at its safety limit. You can start a new session when ready.")
        stopCapture()
    }

    private fun sessionMetricsDisplay(): String {
        val total = synchronized(wordQueueWords) { wordQueueWords.size }
        val verified = synchronized(completedWordSet) { completedWordSet.size }
        val elapsedSeconds = if (sessionStartedAt == 0L) 0L
            else ((SystemClock.elapsedRealtime() - sessionStartedAt).coerceAtLeast(0L) / 1000L)
        val minutes = elapsedSeconds / 60L
        val seconds = elapsedSeconds % 60L
        return "SESSION  •  MOVES $actionCount  •  WORDS $verified/$total  •  TIME ${minutes}m ${seconds}s"
    }

    private fun sendAnalysisResult(message: String, swipe: FloatArray?, moveLabel: String? = null) {
        val intent = Intent(ACTION_ANALYSIS_RESULT).setPackage(packageName)
            .putExtra(EXTRA_ANALYSIS_MESSAGE, message)
            .putExtra(EXTRA_SESSION_METRICS, sessionMetricsDisplay())
            .putExtra(EXTRA_DEBUG_DETAILS, currentDebugDetails)
            .putExtra(EXTRA_HAS_MOVE, swipe != null)
        if (swipe != null) {
            intent.putExtra(EXTRA_START_X, swipe[0]).putExtra(EXTRA_START_Y, swipe[1])
                .putExtra(EXTRA_END_X, swipe[2]).putExtra(EXTRA_END_Y, swipe[3])
            if (!moveLabel.isNullOrBlank()) intent.putExtra(EXTRA_MOVE_LABEL, moveLabel)
        }
        sendBroadcast(intent)
    }

    private fun sendStatus(message: String) {
        sendBroadcast(Intent(ACTION_ANALYSIS_RESULT).setPackage(packageName)
            .putExtra(EXTRA_ANALYSIS_MESSAGE, message)
            .putExtra(EXTRA_WORD_QUEUE, currentWordQueueDisplay())
            .putExtra(EXTRA_SESSION_METRICS, sessionMetricsDisplay())
            .putExtra(EXTRA_DEBUG_DETAILS, currentDebugDetails))
    }

    private fun currentWordQueueDisplay(): String = synchronized(wordQueueWords) {
        val completed = synchronized(completedWordSet) { completedWordSet.toSet() }
        val total = wordQueueWords.size
        val done = wordQueueWords.count { completed.contains(it) }
        val rows = wordQueueWords.map { word -> (if (completed.contains(word)) "✓ " else "○ ") + word }
        "WORD QUEUE  $done/$total\n" + if (rows.isEmpty()) "Waiting for target words..." else rows.joinToString("   ")
    }

    private fun startCaptureNotification() {
        val channelId = "gamepilot_capture"
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(
            NotificationChannel(channelId, "GAMEPILOT screen capture", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = Notification.Builder(this, channelId)
            .setContentTitle("GAMEPILOT AI")
            .setContentText("Capturing gameplay with your permission")
            .setSmallIcon(android.R.drawable.ic_menu_camera).build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(72, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else startForeground(72, notification)
    }

    private fun stopCapture() {
        captureReady = false
        display?.release(); display = null
        reader?.close(); reader = null
        projection?.stop(); projection = null
        worker?.quitSafely(); worker = null
        captureHandler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cleanup() {
        captureReady = false
        display?.release(); display = null
        reader?.close(); reader = null
        projection = null
        worker?.quitSafely(); worker = null
        captureHandler = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        try { unregisterReceiver(gestureResultReceiver) } catch (_: IllegalArgumentException) { }
        cleanup()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_RESULT_CODE = "capture_result_code"
        const val EXTRA_RESULT_DATA = "capture_result_data"
        const val EXTRA_AUTONOMOUS = "autonomous_mode"
        const val EXTRA_TARGET_WORDS_ONLY = "target_words_only"
        const val EXTRA_PUZZLE_GRID_ONLY = "puzzle_grid_only"
        const val EXTRA_VERIFIED_TARGET_WORDS = "verified_target_words"
        const val EXTRA_TARGET_WORDS_VERIFIED = "target_words_verified"
        const val ACTION_STOP_SESSION = "ai.gamepilot.companion.STOP_SESSION"
        const val SCREENSHOT_NAME = "gamepilot-latest-screen.png"
        const val ACTION_ANALYSIS_RESULT = "ai.gamepilot.companion.ANALYSIS_RESULT"
        const val EXTRA_ANALYSIS_MESSAGE = "analysis_message"
        const val EXTRA_HAS_MOVE = "has_move"
        const val EXTRA_MOVE_LABEL = "move_label"
        const val EXTRA_WORD_QUEUE = "word_queue"
        const val EXTRA_SESSION_METRICS = "session_metrics"
        const val EXTRA_DEBUG_DETAILS = "debug_details"
        const val EXTRA_START_X = "start_x"
        const val EXTRA_START_Y = "start_y"
        const val EXTRA_END_X = "end_x"
        const val EXTRA_END_Y = "end_y"
        private const val API_BASE_URL = "https://gamepilot-ai-api.onrender.com"
        private const val PROGRESS_PREFS = "gamepilot_progress"
        private const val PROGRESS_HISTORY = "events"
        private const val MAX_PROGRESS_EVENTS = 100
        private const val LEVEL_BUTTON_CONFIDENCE = 0.90
        private const val AD_CLOSE_CONFIDENCE = 0.95
        private const val MAX_AD_WAIT_MS = 120_000L
        private const val AD_POLL_INTERVAL_MS = 3_500L
        private const val FRAME_COUNT = 3
        private const val FRAME_INTERVAL_MS = 250L
        private const val INITIAL_CAPTURE_DELAY_MS = 1500L
        private const val VERIFY_DELAY_MS = 250L
        private const val VERIFICATION_RETRY_DELAY_MS = 400L
        private const val MAX_VERIFICATION_RETRIES = 2
        private const val MAX_LOCAL_OCR_RETRIES = 2
        private const val LOCAL_OCR_RETRY_BASE_MS = 900L
        private const val MAX_VISION_PROVIDER_RETRIES = 3
        private const val VISION_PROVIDER_RETRY_BASE_MS = 2_000L
        private const val GESTURE_RESULT_TIMEOUT_MS = 7000L
        private const val MAX_AUTONOMOUS_ACTIONS = 40
        private const val MAX_SESSION_DURATION_MS = 20 * 60 * 1000L
        private const val MAX_IMAGE_DIMENSION = 2560
        private const val MAX_FRAME_BYTES = 6_000_000
        private const val JPEG_QUALITY = 88
        private const val MIN_CONFIDENCE = 0.78
    }
}
