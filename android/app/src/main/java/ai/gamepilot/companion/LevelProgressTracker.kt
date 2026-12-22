package ai.gamepilot.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Local evidence ledger for visually verified level completion and progression.
 * A completion is recorded only after the vision API explicitly reports level-complete.
 * A progression is recorded only after a different next-level label is observed.
 */
object LevelProgressTracker {
    private const val FILE_NAME = "verified-level-progression.json"
    private const val MAX_EVENTS = 250

    @Synchronized
    fun recordCompletion(context: Context, level: String?, confidence: Double, details: String): Boolean =
        append(context, JSONObject()
            .put("event", "level-completion-detected")
            .put("level", level ?: JSONObject.NULL)
            .put("confidence", confidence.coerceIn(0.0, 1.0))
            .put("details", details.take(400))
            .put("timestamp", System.currentTimeMillis()))

    @Synchronized
    fun recordVerifiedTransition(context: Context, fromLevel: String, toLevel: String, confidence: Double): Boolean {
        if (fromLevel.isBlank() || toLevel.isBlank() || fromLevel == toLevel) return false
        return append(context, JSONObject()
            .put("event", "next-level-verified")
            .put("fromLevel", fromLevel)
            .put("toLevel", toLevel)
            .put("confidence", confidence.coerceIn(0.0, 1.0))
            .put("timestamp", System.currentTimeMillis()))
    }

    @Synchronized
    fun recordFailure(context: Context, level: String?, reason: String): Boolean =
        append(context, JSONObject()
            .put("event", "level-failed-or-transition-unverified")
            .put("level", level ?: JSONObject.NULL)
            .put("details", reason.take(400))
            .put("timestamp", System.currentTimeMillis()))

    fun buildReport(context: Context): JSONObject {
        val events = readEvents(context)
        var completions = 0
        var transitions = 0
        var failures = 0
        val levels = linkedSetOf<String>()
        for (i in 0 until events.length()) {
            val item = events.optJSONObject(i) ?: continue
            when (item.optString("event")) {
                "level-completion-detected" -> {
                    completions += 1
                    item.optString("level").takeIf { it.isNotBlank() && it != "null" }?.let { levels.add(it) }
                }
                "next-level-verified" -> {
                    transitions += 1
                    item.optString("fromLevel").takeIf { it.isNotBlank() }?.let { levels.add(it) }
                    item.optString("toLevel").takeIf { it.isNotBlank() }?.let { levels.add(it) }
                }
                "level-failed-or-transition-unverified" -> failures += 1
            }
        }
        return JSONObject()
            .put("completionDetections", completions)
            .put("verifiedLevelTransitions", transitions)
            .put("failedOrUnverifiedTransitions", failures)
            .put("distinctLevelLabels", levels.size)
            .put("events", events)
            .put("verificationPolicy", "explicit-vision-completion-and-distinct-next-level-label")
            .put("automaticReplayAuthorized", false)
    }

    private fun append(context: Context, event: JSONObject): Boolean = try {
        val events = readEvents(context)
        events.put(event)
        while (events.length() > MAX_EVENTS) events.remove(0)
        val file = File(context.filesDir, FILE_NAME)
        val temporary = File(context.filesDir, FILE_NAME + ".tmp")
        temporary.writeText(JSONObject().put("schemaVersion", 1).put("events", events).toString(2))
        if (file.exists() && !file.delete()) {
            temporary.delete()
            false
        } else if (!temporary.renameTo(file)) {
            temporary.delete()
            false
        } else true
    } catch (_: Exception) {
        false
    }

    private fun readEvents(context: Context): JSONArray = try {
        val file = File(context.filesDir, FILE_NAME)
        if (!file.exists()) JSONArray()
        else JSONObject(file.readText()).optJSONArray("events") ?: JSONArray()
    } catch (_: Exception) {
        JSONArray()
    }
}
