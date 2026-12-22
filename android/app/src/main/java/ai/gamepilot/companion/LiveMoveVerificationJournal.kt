package ai.gamepilot.companion

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Keeps a bounded, device-private audit of live moves that the server verified.
 * This journal is feedback only; it never authorizes or replays an action.
 */
object LiveMoveVerificationJournal {
    private const val DIRECTORY = "verification-history"
    private const val FILE_NAME = "verified-live-moves.json"
    private const val MAX_RECORDS = 500

    fun buildReport(filesDir: File): JSONObject {
        val directory = File(filesDir, DIRECTORY)
        val file = File(directory, FILE_NAME)
        val history = try {
            if (file.isFile) JSONObject(file.readText(Charsets.UTF_8))
                .optJSONArray("verifiedMoves") ?: JSONArray()
            else JSONArray()
        } catch (_: Exception) {
            JSONArray()
        }

        val levelStats = linkedMapOf<String, MutableList<Double>>()
        var confidenceTotal = 0.0
        var confidenceCount = 0
        for (index in 0 until history.length()) {
            val record = history.optJSONObject(index) ?: continue
            val confidence = record.optDouble("boardConfidence", -1.0)
            if (confidence in 0.0..1.0) {
                confidenceTotal += confidence
                confidenceCount++
            }
            val level = if (record.isNull("level")) "Unspecified" else record.optString("level", "Unspecified")
            val values = levelStats.getOrPut(level) { mutableListOf() }
            if (confidence in 0.0..1.0) values.add(confidence)
        }

        val levels = JSONArray()
        levelStats.forEach { (level, values) ->
            levels.put(JSONObject()
                .put("level", level)
                .put("verifiedMoves", values.size)
                .put("averageBoardConfidence", if (values.isEmpty()) JSONObject.NULL else values.average()))
        }
        return JSONObject()
            .put("schemaVersion", 1)
            .put("verifiedMoveCount", history.length())
            .put("levelsTracked", levelStats.size)
            .put("averageBoardConfidence", if (confidenceCount == 0) JSONObject.NULL else confidenceTotal / confidenceCount)
            .put("perLevel", levels)
            .put("generatedAtEpochMs", System.currentTimeMillis())
            .put("interpretation", "Verified move audit only; not a learned policy or proof of level completion.")
            .put("automaticReplayAuthorized", false)
    }

    fun append(
        filesDir: File,
        expectedMove: JSONObject,
        observedBoard: JSONObject,
        level: String?,
        confidence: Double
    ): Boolean {
        val vehicleId = expectedMove.optString("vehicleId")
        val orientation = expectedMove.optString("orientation")
        val row = expectedMove.optInt("row", -1)
        val col = expectedMove.optInt("col", -1)
        val length = expectedMove.optInt("length", -1)
        val vehicles = observedBoard.optJSONArray("vehicles") ?: return false
        if (vehicleId.isBlank() || orientation !in setOf("H", "V") ||
            row < 0 || col < 0 || length !in 1..4) return false

        val observed = (0 until vehicles.length()).mapNotNull { vehicles.optJSONObject(it) }
            .firstOrNull { it.optString("id") == vehicleId } ?: return false
        if (observed.optString("orientation") != orientation ||
            observed.optInt("row", -1) != row ||
            observed.optInt("col", -1) != col ||
            observed.optInt("length", -1) != length) return false

        val directory = File(filesDir, DIRECTORY)
        if (!directory.exists() && !directory.mkdirs()) return false
        val file = File(directory, FILE_NAME)
        val history = try {
            if (file.isFile) JSONObject(file.readText(Charsets.UTF_8))
                .optJSONArray("verifiedMoves") ?: JSONArray()
            else JSONArray()
        } catch (_: Exception) {
            JSONArray()
        }
        history.put(JSONObject()
            .put("vehicleId", vehicleId)
            .put("orientation", orientation)
            .put("expectedRow", row)
            .put("expectedCol", col)
            .put("length", length)
            .put("observedBoard", JSONObject(observedBoard.toString()))
            .put("level", level ?: JSONObject.NULL)
            .put("boardConfidence", confidence.coerceIn(0.0, 1.0))
            .put("verificationStatus", "passed")
            .put("recordedAtEpochMs", System.currentTimeMillis())
            .put("executionAuthorized", false))
        while (history.length() > MAX_RECORDS) history.remove(0)

        val report = buildReport(filesDir)
        val reportFile = File(directory, "verification-performance-report.json")
        try {
            FileOutputStream(reportFile).use {
                it.write(report.toString(2).toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
        } catch (_: Exception) {
            android.util.Log.w("GamePilotVerification", "Could not persist performance report")
        }
        val document = JSONObject()
            .put("schemaVersion", 1)
            .put("storage", "device-private")
            .put("verifiedMoves", history)
            .put("recordCount", history.length())
            .put("performanceReport", report)
            .put("lastUpdatedEpochMs", System.currentTimeMillis())
            .put("policy", "audit-only-no-automatic-replay")
        val temporary = File(directory, "$FILE_NAME.tmp")
        return try {
            FileOutputStream(temporary).use {
                it.write(document.toString(2).toByteArray(Charsets.UTF_8))
                it.fd.sync()
            }
            if (file.exists() && !file.delete()) {
                temporary.delete()
                return false
            }
            if (!temporary.renameTo(file)) {
                temporary.delete()
                false
            } else true
        } catch (_: Exception) {
            temporary.delete()
            false
        }
    }
}
