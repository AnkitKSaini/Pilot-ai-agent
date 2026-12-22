package ai.gamepilot.companion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Crash/interruption checkpoint. It deliberately never stores or restores a swipe command.
 * A new capture and fresh board analysis are required before any action can be considered.
 */
object SessionRecoveryStore {
    private const val FILE_NAME = "session-recovery-checkpoint.json"
    private const val REVALIDATED_PHASE = "recovery-revalidated"

    @Synchronized
    fun save(context: Context, level: String?, actionCount: Int, phase: String, details: String): Boolean = try {
        val checkpoint = JSONObject()
            .put("schemaVersion", 1)
            .put("level", level ?: JSONObject.NULL)
            .put("actionCount", actionCount.coerceAtLeast(0))
            .put("phase", phase.take(80))
            .put("details", details.take(400))
            .put("savedAt", System.currentTimeMillis())
            .put("resumePolicy", "fresh-screen-capture-and-board-reanalysis-required")
            .put("pendingSwipeRestored", false)
        val target = File(context.filesDir, FILE_NAME)
        val temporary = File(context.filesDir, FILE_NAME + ".tmp")
        temporary.writeText(checkpoint.toString(2))
        if (target.exists() && !target.delete()) {
            temporary.delete()
            false
        } else if (!temporary.renameTo(target)) {
            temporary.delete()
            false
        } else true
    } catch (_: Exception) {
        false
    }

    @Synchronized
    fun requiresFreshValidation(context: Context): Boolean {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return false
            JSONObject(file.readText()).optString("phase") != REVALIDATED_PHASE
        } catch (_: Exception) {
            true
        }
    }


    /**
     * Persists only verified word progress, never a pending swipe or an unverified suggestion.
     * This lets a new capture resume the queue after a temporary provider outage.
     */
    @Synchronized
    fun saveWordProgress(context: Context, level: String?, allWords: List<String>, completedWords: List<String>): Boolean = try {
        val progress = JSONObject()
            .put("schemaVersion", 1)
            .put("level", level ?: JSONObject.NULL)
            .put("allWords", JSONArray(allWords.distinct()))
            .put("completedWords", JSONArray(completedWords.distinct()))
            .put("savedAt", System.currentTimeMillis())
        val target = File(context.filesDir, "word-progress.json")
        val temporary = File(context.filesDir, "word-progress.json.tmp")
        temporary.writeText(progress.toString(2))
        if (target.exists() && !target.delete()) {
            temporary.delete()
            false
        } else if (!temporary.renameTo(target)) {
            temporary.delete()
            false
        } else true
    } catch (_: Exception) {
        false
    }

    @Synchronized
    fun loadWordProgress(context: Context): JSONObject? = try {
        val target = File(context.filesDir, "word-progress.json")
        if (!target.exists()) null else JSONObject(target.readText()).takeIf {
            it.optInt("schemaVersion", 0) == 1 &&
                it.optJSONArray("allWords") != null &&
                it.optJSONArray("completedWords") != null
        }
    } catch (_: Exception) {
        null
    }

    fun summary(context: Context): String {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.exists()) return "No saved GAMEPILOT session checkpoint was found."
            val item = JSONObject(file.readText())
            val level = item.optString("level").takeIf { it.isNotBlank() && it != "null" } ?: "unknown"
            val ageMs = (System.currentTimeMillis() - item.optLong("savedAt", 0L)).coerceAtLeast(0L)
            val ageMinutes = ageMs / 60000L
            "Saved checkpoint: level $level, ${item.optInt("actionCount", 0)} actions, phase ${item.optString("phase")}, saved ${ageMinutes} minute(s) ago. ${item.optString("details")} To continue, start a fresh screen capture and let the board be re-analysed; no old swipe is replayed."
        } catch (_: Exception) {
            "Saved session checkpoint could not be read safely. Start a fresh capture; no previous move will be replayed."
        }
    }
}
