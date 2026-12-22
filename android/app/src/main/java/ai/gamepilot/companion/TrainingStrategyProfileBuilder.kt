package ai.gamepilot.companion

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * Summarizes only verified manual transitions and compares them with the
 * deterministic planner's suggested first move. It does not authorize replay.
 */
object TrainingStrategyProfileBuilder {
    fun build(sessionDir: File, events: JSONArray): JSONObject {
        val patterns = linkedMapOf<String, JSONObject>()
        var verified = 0
        var aligned = 0
        var alternative = 0
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            val validation = event.optJSONObject("boardTransitionValidation") ?: continue
            if (!validation.optBoolean("valid")) continue
            verified++
            val direction = event.optString("direction")
            val orientation = when (direction) {
                "left", "right" -> "H"
                "up", "down" -> "V"
                else -> "unknown"
            }
            val distance = validation.optInt("distance", 0)
            val key = "$orientation:$direction"
            val pattern = patterns.getOrPut(key) {
                JSONObject()
                    .put("orientation", orientation)
                    .put("direction", direction)
                    .put("verifiedCount", 0)
                    .put("distanceCounts", JSONObject())
            }
            pattern.put("verifiedCount", pattern.optInt("verifiedCount") + 1)
            val distances = pattern.getJSONObject("distanceCounts")
            val distanceKey = distance.toString()
            distances.put(distanceKey, distances.optInt(distanceKey) + 1)

            when (event.optString("solverComparison")) {
                "same-as-solver-first-move" -> aligned++
                "valid-alternative-to-solver-route" -> alternative++
            }
        }

        val patternArray = JSONArray()
        patterns.values.forEach { patternArray.put(pattern) }
        val profile = JSONObject()
            .put("schemaVersion", 1)
            .put("source", "verified-manual-training")
            .put("verifiedManualMoves", verified)
            .put("solverAlignedMoves", aligned)
            .put("validAlternativeMoves", alternative)
            .put("movePatterns", patternArray)
            .put("strategyReady", false)
            .put("reusePolicy", "disabled-until-cross-level-validation")
            .put("note", "This is descriptive training evidence, not a learned policy. Every new level must be parsed and solved from its current verified board.")
        FileOutputStream(File(sessionDir, "training-strategy-profile.json")).use {
            it.write(profile.toString(2).toByteArray(Charsets.UTF_8))
        }
        return profile
    }
}
