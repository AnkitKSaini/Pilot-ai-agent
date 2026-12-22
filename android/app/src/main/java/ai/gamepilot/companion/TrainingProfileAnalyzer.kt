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
        val labeledTransitions = JSONArray()
        val validatedBoardTransitions = JSONArray()
        val seen = mutableListOf<Pair<String, Long>>()
        val frameFingerprints = mutableMapOf<Int, String>()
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
            val frameNumber = frame.optInt("frame")
            frameFingerprints[frameNumber] = hash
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

        for (index in 0 until actionEvents.length()) {
            val event = actionEvents.optJSONObject(index) ?: continue
            val beforeFrame = event.optInt("frameCountBefore", 0)
            val afterFrame = if (event.isNull("frameCountAfter")) 0 else event.optInt("frameCountAfter", 0)
            val beforeBoard = event.optJSONObject("beforeBoard")
            val afterBoard = event.optJSONObject("afterBoard")
            if (beforeBoard != null && afterBoard != null) {
                val validation = ParkingBoardTransitionValidator.validate(
                    beforeBoard,
                    afterBoard,
                    event.optString("direction")
                )
                validatedBoardTransitions.put(JSONObject()
                    .put("eventIndex", index)
                    .put("validation", validation))
            }
            if (beforeFrame > 0 && afterFrame > beforeFrame) {
                val beforeHash = frameFingerprints[beforeFrame]
                val afterHash = frameFingerprints[afterFrame]
                val hashesAvailable = beforeHash != null && afterHash != null
                val distance = if (hashesAvailable) hammingDistance(beforeHash!!, afterHash!!) else -1
                val visualChangeObserved = hashesAvailable && distance > HASH_DISTANCE_THRESHOLD
                labeledTransitions.put(JSONObject()
                    .put("direction", event.optString("direction"))
                    .put("beforeFrame", beforeFrame)
                    .put("afterFrame", afterFrame)
                    .put("pairAvailable", true)
                    .put("beforeFingerprint", beforeHash ?: JSONObject.NULL)
                    .put("afterFingerprint", afterHash ?: JSONObject.NULL)
                    .put("fingerprintDistance", distance)
                    .put("visualChangeObserved", visualChangeObserved)
                    .put("transitionStatus", when {
                        !hashesAvailable -> "missing-frame-fingerprint"
                        visualChangeObserved -> "visual-change-candidate"
                        else -> "no-clear-visual-change"
                    })
                    .put("directionSemanticsVerified", false)
                    .put("labelSource", event.optString("labelSource", "user-confirmed")))
            }
        }

        val profile = JSONObject()
            .put("schemaVersion", 4)
            .put("sessionId", sessionDir.name)
            .put("analysisType", "offline-visual-state-summary")
            .put("frameCount", validFrames)
            .put("distinctVisualStates", seen.size)
            .put("visuallyRepeatedFrames", repeatedFrames)
            .put("manualMoveMarkers", actionEvents.length())
            .put("manualActionEvents", actionEvents)
            .put("labeledTransitionPairs", labeledTransitions)
            .put("labeledTransitionPairCount", labeledTransitions.length())
            .put("validatedBoardTransitions", validatedBoardTransitions)
            .put("validatedBoardTransitionCount", validatedBoardTransitions.length())
            .put("verifiedBoardTransitionCount", (0 until validatedBoardTransitions.length()).count {
                validatedBoardTransitions.optJSONObject(it)?.optJSONObject("validation")?.optBoolean("valid", false) == true
            })
            .put("visualChangeCandidateCount", (0 until labeledTransitions.length()).count { labeledTransitions.optJSONObject(it)?.optBoolean("visualChangeObserved", false) == true })
            .put("timeline", states)
            .put("strategyReady", false)
            .put("missingTrainingSignal", "Per-frame visual fingerprints can indicate that a paired screenshot changed, but they cannot identify vehicles, board coordinates, or prove that the selected direction caused the expected transition.")
            .put("nextRequirement", "Connect a reliable screenshot-to-board parser that supplies beforeBoard and afterBoard observations for each labeled move; structured transition validation alone does not read pixels or enable strategy reuse.")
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
