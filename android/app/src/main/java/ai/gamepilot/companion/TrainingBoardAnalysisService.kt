package ai.gamepilot.companion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Uploads only user-marked before/after frames after an explicit user tap.
 * No continuous upload and no gameplay input is executed by this service.
 */
class TrainingBoardAnalysisService : Service() {
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        Thread({
            try {
                analyzeLatestSession()
            } catch (error: Exception) {
                status("Training analysis failed: " + (error.message ?: "unknown error"))
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "gamepilot-training-board-analysis").start()
        return START_NOT_STICKY
    }

    private fun analyzeLatestSession() {
        val root = File(filesDir, "training")
        val sessionDir = root.listFiles()?.filter { it.isDirectory && File(it, "training-session.json").isFile }
            ?.maxByOrNull { it.lastModified() }
        if (sessionDir == null) {
            status("No saved training session was found on this device.")
            return
        }

        val manifestFile = File(sessionDir, "training-session.json")
        val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val events = manifest.optJSONArray("manualActionEvents") ?: JSONArray()
        val frames = manifest.optJSONArray("frames") ?: JSONArray()
        if (events.length() == 0) {
            status("No direction-labeled moves found. Record a level and mark each manual move first.")
            return
        }

        var analyzed = 0
        var verified = 0
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            val beforeFrame = event.optInt("frameCountBefore", 0)
            val afterFrame = if (event.isNull("frameCountAfter")) 0 else event.optInt("frameCountAfter", 0)
            if (beforeFrame <= 0 || afterFrame <= beforeFrame) {
                event.put("boardAnalysisStatus", "missing-paired-frames")
                continue
            }
            if (analyzed >= MAX_LABELED_MOVES) {
                event.put("boardAnalysisStatus", "analysis-limit-reached")
                continue
            }

            val beforeFile = frameFile(frames, beforeFrame, sessionDir)
            val afterFile = frameFile(frames, afterFrame, sessionDir)
            if (beforeFile == null || afterFile == null) {
                event.put("boardAnalysisStatus", "paired-image-file-missing")
                continue
            }

            status("Analyzing labeled move " + (analyzed + 1) + " of up to " + MAX_LABELED_MOVES + "…")
            val before = requestBoard(beforeFile)
            val after = requestBoard(afterFile)
            analyzed++
            if (before == null || after == null) {
                event.put("boardAnalysisStatus", "vision-board-not-verified")
                continue
            }

            val beforeBoard = before.optJSONObject("boardState")
            if (beforeBoard == null) {
                event.put("boardAnalysisStatus", "before-board-state-missing")
                manifestFile.writeText(manifest.toString(2), Charsets.UTF_8)
                continue
            }
            val afterBoard = after.optJSONObject("boardState")
            if (afterBoard == null) {
                event.put("boardAnalysisStatus", "after-board-state-missing")
                manifestFile.writeText(manifest.toString(2), Charsets.UTF_8)
                continue
            }
            val beforeForValidator = toValidatorBoard(beforeBoard)
            val afterForValidator = toValidatorBoard(afterBoard)
            event.put("beforeBoard", beforeForValidator)
                .put("afterBoard", afterForValidator)
                .put("beforeBoardSource", "gemini-validated-boardState")
                .put("afterBoardSource", "gemini-validated-boardState")
            val validation = ParkingBoardTransitionValidator.validate(
                beforeForValidator, afterForValidator, event.optString("direction")
            )
            event.put("boardTransitionValidation", validation)
                .put("boardAnalysisStatus", validation.optString("status"))
            if (validation.optBoolean("valid")) {
                verified++
                val planner = before.optJSONObject("planner")
                val suggested = planner?.optJSONObject("firstMove")
                if (planner?.optString("status") == "planned" && suggested != null) {
                    val suggestedDirection = when {
                        suggested.optString("orientation") == "H" && suggested.optInt("to") < suggested.optInt("from") -> "left"
                        suggested.optString("orientation") == "H" && suggested.optInt("to") > suggested.optInt("from") -> "right"
                        suggested.optString("orientation") == "V" && suggested.optInt("to") < suggested.optInt("from") -> "up"
                        suggested.optString("orientation") == "V" && suggested.optInt("to") > suggested.optInt("from") -> "down"
                        else -> "unknown"
                    }
                    val sameVehicle = suggested.optString("vehicleId") == validation.optString("movedVehicleId")
                    val sameDirection = suggestedDirection == event.optString("direction")
                    event.put("solverRecommendation", suggested)
                        .put("solverComparison", if (sameVehicle && sameDirection) {
                            "same-as-solver-first-move"
                        } else {
                            "valid-alternative-to-solver-route"
                        })
                } else {
                    event.put("solverComparison", "planner-recommendation-unavailable")
                }
            }
            manifestFile.writeText(manifest.toString(2), Charsets.UTF_8)
        }

        val strategyProfile = TrainingStrategyProfileBuilder.build(sessionDir, events)
        val evidenceLibrarySummary = VerifiedLevelEvidenceLibrary.append(filesDir, sessionDir, events)
        manifest.put("trainingStrategyProfile", "training-strategy-profile.json")
        manifest.put("verifiedEvidenceLibrary", evidenceLibrarySummary)
        manifest.put("boardAnalysisSummary", JSONObject()
            .put("analyzedMoves", analyzed)
            .put("verifiedTransitions", verified)
            .put("solverAlignedMoves", strategyProfile.optInt("solverAlignedMoves"))
            .put("validAlternativeMoves", strategyProfile.optInt("validAlternativeMoves"))
            .put("evidenceLibraryEntriesAdded", evidenceLibrarySummary.optInt("addedEntries"))
            .put("evidenceLibraryTotalEntries", evidenceLibrarySummary.optInt("totalEntries"))
            .put("strategyReady", false)
            .put("note", "The local library stores only exact-board verified manual evidence. It does not learn a cross-level policy or authorize automatic gameplay."))
        manifestFile.writeText(manifest.toString(2), Charsets.UTF_8)
        try { TrainingProfileAnalyzer.analyze(sessionDir) } catch (_: Exception) { }
        status("Training analysis saved: " + analyzed + " moves scanned, " + verified + " structured transitions verified. Strategy reuse is not enabled yet.")
    }

    private fun frameFile(frames: JSONArray, number: Int, dir: File): File? {
        for (index in 0 until frames.length()) {
            val frame = frames.optJSONObject(index) ?: continue
            if (frame.optInt("frame") != number) continue
            val name = frame.optString("file")
            if (name.isBlank() || name.contains("/") || name.contains("\\\\")) return null
            return File(dir, name).takeIf { it.isFile }
        }
        return null
    }

    private fun requestBoard(file: File): JSONObject? {
        val bytes = file.readBytes()
        if (bytes.isEmpty() || bytes.size > MAX_IMAGE_BYTES) return null
        val request = JSONObject()
            .put("imageBase64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("mimeType", "image/jpeg")
            .put("autonomousMode", false)
        val connection = (URL(API_BASE_URL + "/api/game/analyze").openConnection() as HttpURLConnection)
        try {
            connection.requestMethod = "POST"
            connection.connectTimeout = 20000
            connection.readTimeout = 60000
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("Accept", "application/json")
            connection.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val responseText = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299 || !responseText.trimStart().startsWith("{")) return null
            val response = JSONObject(responseText)
            if (!response.optBoolean("success") || response.optDouble("confidence", 0.0) < MIN_BOARD_CONFIDENCE) return null
            if (response.optString("gamePhase") != "gameplay" || !response.optBoolean("isGameScreen")) return null
            if (response.optJSONObject("recognition")?.optBoolean("supportedForSolving") != true) return null
            return response
        } finally {
            connection.disconnect()
        }
    }

    private fun toValidatorBoard(board: JSONObject): JSONObject {
        val source = board.optJSONArray("vehicles") ?: throw IllegalArgumentException("Vision board has no vehicles array.")
        val cars = JSONArray()
        val targetId = board.optString("targetId", "X")
        for (index in 0 until source.length()) {
            val vehicle = source.optJSONObject(index) ?: continue
            val rawId = vehicle.optString("id")
            val id = if (rawId == targetId) "X" else rawId.uppercase().filter { it.isLetterOrDigit() }.take(3)
            if (id.isBlank()) throw IllegalArgumentException("Vision returned an invalid vehicle ID.")
            cars.put(JSONObject()
                .put("id", id)
                .put("orientation", vehicle.optString("orientation"))
                .put("row", vehicle.optInt("row", -1))
                .put("col", vehicle.optInt("col", -1))
                .put("length", vehicle.optInt("length", -1)))
        }
        return JSONObject().put("size", 6).put("cars", cars)
    }

    private fun startForegroundNotification() {
        val channel = "gamepilot_training_analysis"
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(channel, "GAMEPILOT training analysis", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, channel)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }.setContentTitle("GAMEPILOT AI")
            .setContentText("Analyzing only your selected training screenshots")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun status(message: String) {
        sendBroadcast(Intent(ScreenCaptureService.ACTION_ANALYSIS_RESULT)
            .setPackage(packageName)
            .putExtra(ScreenCaptureService.EXTRA_ANALYSIS_MESSAGE, message))
    }

    companion object {
        private const val API_BASE_URL = "https://gamepilot-ai-api.onrender.com"
        private const val NOTIFICATION_ID = 74
        private const val MAX_LABELED_MOVES = 5
        private const val MAX_IMAGE_BYTES = 3_800_000
        private const val MIN_BOARD_CONFIDENCE = 0.78
    }
}
