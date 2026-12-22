package ai.gamepilot.companion

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Stores locally only transitions that passed structured board validation.
 * Exact-state evidence is informational and never authorizes a gameplay action.
 */
object VerifiedLevelEvidenceLibrary {
    private const val LIBRARY_DIR = "training-library"
    private const val LIBRARY_FILE = "verified-level-evidence.json"
    private const val MAX_ENTRIES = 250

    fun append(filesDir: File, sessionDir: File, events: JSONArray): JSONObject {
        val directory = File(filesDir, LIBRARY_DIR)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Could not create local training library.")
        }
        val libraryFile = File(directory, LIBRARY_FILE)
        val library = if (libraryFile.isFile) {
            try { JSONObject(libraryFile.readText(Charsets.UTF_8)) }
            catch (_: Exception) { JSONObject() }
        } else {
            JSONObject()
        }
        val entries = library.optJSONArray("verifiedTransitions") ?: JSONArray()
        val known = mutableSetOf<String>()
        for (index in 0 until entries.length()) {
            val item = entries.optJSONObject(index) ?: continue
            known.add(item.optString("evidenceKey"))
        }

        var added = 0
        var skipped = 0
        for (index in 0 until events.length()) {
            val event = events.optJSONObject(index) ?: continue
            val validation = event.optJSONObject("boardTransitionValidation")
            if (validation?.optBoolean("valid") != true) {
                skipped++
                continue
            }
            val beforeBoard = event.optJSONObject("beforeBoard")
            val afterBoard = event.optJSONObject("afterBoard")
            if (beforeBoard == null || afterBoard == null) {
                skipped++
                continue
            }
            val beforeSignature = boardSignature(beforeBoard)
            val afterSignature = boardSignature(afterBoard)
            val direction = event.optString("direction")
            val vehicleId = validation.optString("movedVehicleId")
            if (direction !in setOf("left", "right", "up", "down") || vehicleId.isBlank()) {
                skipped++
                continue
            }
            val evidenceKey = "$beforeSignature:$afterSignature:$direction"
            if (!known.add(evidenceKey)) {
                skipped++
                continue
            }
            entries.put(JSONObject()
                .put("evidenceKey", evidenceKey)
                .put("beforeStateSignature", beforeSignature)
                .put("afterStateSignature", afterSignature)
                .put("movedVehicleId", vehicleId)
                .put("direction", direction)
                .put("distance", validation.optInt("distance", 0))
                .put("solverComparison", event.optString("solverComparison", "unavailable"))
                .put("sourceSession", sessionDir.name)
                .put("sourceEventIndex", index)
                .put("recordedAtEpochMs", System.currentTimeMillis())
                .put("evidenceStatus", "verified-manual-transition")
                .put("executionAuthorized", false))
            added++
        }

        while (entries.length() > MAX_ENTRIES) entries.remove(0)
        library.put("schemaVersion", 1)
            .put("storage", "device-private")
            .put("verifiedTransitions", entries)
            .put("entryCount", entries.length())
            .put("lastUpdatedEpochMs", System.currentTimeMillis())
            .put("reusePolicy", "exact-state-evidence-only-no-automatic-execution")
        val temporary = File(directory, "$LIBRARY_FILE.tmp")
        FileOutputStream(temporary).use {
            it.write(library.toString(2).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        if (libraryFile.exists() && !libraryFile.delete()) {
            temporary.delete()
            throw IllegalStateException("Could not replace local training library.")
        }
        if (!temporary.renameTo(libraryFile)) {
            temporary.delete()
            throw IllegalStateException("Could not save local training library.")
        }

        return JSONObject()
            .put("addedEntries", added)
            .put("skippedEntries", skipped)
            .put("totalEntries", entries.length())
            .put("libraryFile", LIBRARY_FILE)
            .put("reusePolicy", "exact-state-evidence-only-no-automatic-execution")
    }

    fun findExactStateEvidence(filesDir: File, board: JSONObject): JSONArray {
        val libraryFile = File(File(filesDir, LIBRARY_DIR), LIBRARY_FILE)
        if (!libraryFile.isFile) return JSONArray()
        val signature = try { boardSignature(board) } catch (_: Exception) { return JSONArray() }
        val entries = try {
            JSONObject(libraryFile.readText(Charsets.UTF_8))
                .optJSONArray("verifiedTransitions") ?: return JSONArray()
        } catch (_: Exception) {
            return JSONArray()
        }
        val matches = JSONArray()
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            if (entry.optString("beforeStateSignature") == signature) {
                matches.put(entry)
            }
        }
        return matches
    }

    private fun boardSignature(board: JSONObject): String {
        val source = board.optJSONArray("cars")
            ?: throw IllegalArgumentException("Board has no normalized cars array.")
        val vehicles = mutableListOf<String>()
        for (index in 0 until source.length()) {
            val car = source.optJSONObject(index)
                ?: throw IllegalArgumentException("Board contains an invalid vehicle.")
            vehicles.add(listOf(
                car.optString("id"),
                car.optString("orientation"),
                car.optInt("row", -1).toString(),
                car.optInt("col", -1).toString(),
                car.optInt("length", -1).toString()
            ).joinToString(":"))
        }
        val canonical = "size=${board.optInt("size", 0)}|" + vehicles.sorted().joinToString("|")
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
