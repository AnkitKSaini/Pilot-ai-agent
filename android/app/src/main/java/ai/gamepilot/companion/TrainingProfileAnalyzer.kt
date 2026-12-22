package ai.gamepilot.companion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Builds an offline visual-state summary from a saved training session.
 * It deliberately does not infer player actions or claim a reusable strategy.
 */
object TrainingProfileAnalyzer {
    fun analyze(sessionDir: File): JSONObject {
        val manifestFile = File(sessionDir, "training-session.json")
        val manifest = JSONObject(manifestFile.readText(Charsets.UTF_8))
        val frames = manifest.optJSONArray("frames") ?: JSONArray()
        val actionEvents = manifest.optJSONArray("manualActionEvents") ?: JSONArray()
        val states = JSONArray()
        val seen = mutableListOf<Pair<String, Long>>()
        var validFrames = 0
        var repeatedFrames = 0

        for (index in 0 until frames.length()) {
            val frame = frames.optJSONObject(index) ?: continue
            val name = frame.optString("file")
            if (name.isBlank() || name.contains("/") || name.contains("\\\\")) continue
            val imageFile = File(sessionDir, name)
            if (!imageFile.isFile) continue
            val bitmap = BitmapFactory.decodeFile(imageFile.absolutePath) ?: continue
            val hash = try { averageHash(bitmap) } finally { bitmap.recycle() }
            val elapsed = frame.optLong("elapsedMs", 0L)
            validFrames++

            val nearest = seen.firstOrNull { hammingDistance(it.first, hash) <= HASH_DISTANCE_THRESHOLD }
            if (nearest != null) {
                repeatedFrames++
                states.put(JSONObject()
                    .put("frame", frame.optInt("frame"))
                    .put("elapsedMs", elapsed)
                    .put("state", "visually-similar")
                    .put("matchedHash", nearest.first))
            } else {
                seen.add(hash to elapsed)
                states.put(JSONObject()
                    .put("frame", frame.optInt("frame"))
                    .put("elapsedMs", elapsed)
                    .put("state", "new-visual-state")
                    .put("visualFingerprint", hash))
            }
        }

        val profile = JSONObject()
            .put("schemaVersion", 1)
            .put("sessionId", sessionDir.name)
            .put("analysisType", "offline-visual-state-summary")
            .put("frameCount", validFrames)
            .put("distinctVisualStates", seen.size)
            .put("visuallyRepeatedFrames", repeatedFrames)
            .put("manualMoveMarkers", actionEvents.length())
            .put("manualActionEvents", actionEvents)
            .put("timeline", states)
            .put("strategyReady", false)
            .put("missingTrainingSignal", "Markers identify when the user says a move happened, but do not contain its direction, coordinates, or before/after board-state transition.")
            .put("nextRequirement", "Capture user-confirmed move direction or supported game-specific action data, then validate a transition model before enabling strategy reuse.")
        FileOutputStream(File(sessionDir, "training-profile.json")).use {
            it.write(profile.toString(2).toByteArray(Charsets.UTF_8))
        }
        return profile
    }

    private fun averageHash(bitmap: Bitmap): String {
        val small = Bitmap.createScaledBitmap(bitmap, HASH_SIZE, HASH_SIZE, true)
        try {
            val pixels = IntArray(HASH_SIZE * HASH_SIZE)
            small.getPixels(pixels, 0, HASH_SIZE, 0, 0, HASH_SIZE, HASH_SIZE)
            val luminance = pixels.map { pixel ->
                val r = (pixel shr 16) and 0xff
                val g = (pixel shr 8) and 0xff
                val b = pixel and 0xff
                0.299 * r + 0.587 * g + 0.114 * b
            }
            val average = luminance.average()
            return luminance.joinToString("") { if (it >= average) "1" else "0" }
        } finally {
            small.recycle()
        }
    }

    private fun hammingDistance(first: String, second: String): Int {
        if (first.length != second.length) return Int.MAX_VALUE
        return first.indices.count { first[it] != second[it] }
    }

    private const val HASH_SIZE = 8
    private const val HASH_DISTANCE_THRESHOLD = 6
}
