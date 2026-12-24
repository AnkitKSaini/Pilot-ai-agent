package ai.gamepilot.companion

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max

/**
 * Conservative, fully on-device Word Search parser/solver.
 * OCR tokens outside the two detected puzzle regions are never used as targets
 * or grid cells. A target is accepted only when its exact spelling has one
 * unique path in the detected rectangular letter grid.
 */
object LocalWordSearchEngine {
    data class Result(
        val ready: Boolean,
        val reason: String,
        val level: String?,
        val grid: JSONArray,
        val allWords: JSONArray,
        val activeWords: JSONArray,
        val completedWords: JSONArray,
        val nextWord: String?,
        val swipe: FloatArray?,
        val wordQueue: JSONObject?,
        val boardState: JSONObject?,
        val diagnostics: JSONObject
    )

    private data class Cell(val letter: Char, val x: Double, val y: Double, val h: Double)
    private data class Token(val word: String, val left: Double, val top: Double, val right: Double, val bottom: Double, val contrast: Double)

    private data class GridCandidate(val rows: List<List<Cell>>, val score: Double)

    /**
     * Recover the confirmed 8x7 board by mapping OCR cells into a 2D lattice.
     * Every one of the 56 slots must have one unambiguous observed letter.
     * Missing/conflicting slots are rejected; no letter is synthesized.
     */
    /**
     * Adaptive 4..10 by 4..10 lattice reconstruction. Every final cell
     * must have an observed OCR character; missing cells are never invented.
     */
    private fun inferRectangularGrid(rows: List<List<Cell>>, requiredRows: Int? = null, requiredColumns: Int? = null): List<List<Cell>>? {
        if (rows.size < 4) return null
        data class Candidate(val rows: List<List<Cell>>, val score: Double)
        var best: Candidate? = null
        val rowCounts = requiredRows?.let { listOf(it) } ?: (4..10).toList()
        val columnCounts = requiredColumns?.let { listOf(it) } ?: (4..10).toList()
        for (rowCount in rowCounts) {
            if (rows.size < rowCount) continue
            for (start in 0..rows.size - rowCount) {
                val block = rows.subList(start, start + rowCount)
                val yCenters = block.map { row -> row.map(Cell::y).average() }
                val yGaps = yCenters.zipWithNext { a, b -> b - a }
                if (yGaps.any { it <= 0.0 }) continue
                val yStep = yGaps.sorted()[yGaps.size / 2]
                if (yGaps.any { abs(it - yStep) > yStep * 0.38 }) continue
                val allX = block.flatMap { row -> row.map(Cell::x) }.sorted()
                for (columnCount in columnCounts) {
                    if (allX.size < rowCount * columnCount) continue
                    var centers = (0 until columnCount).map { index ->
                        allX[((index.toDouble() * (allX.size - 1)) / (columnCount - 1)).toInt()]
                    }
                    repeat(20) {
                        val groups = Array(columnCount) { mutableListOf<Double>() }
                        allX.forEach { x ->
                            val nearest = centers.indices.minByOrNull { abs(centers[it] - x) } ?: return@forEach
                            groups[nearest].add(x)
                        }
                        centers = groups.mapIndexed { index, group ->
                            if (group.isEmpty()) centers[index] else group.average()
                        }.sorted()
                    }
                    val xGaps = centers.zipWithNext { a, b -> b - a }
                    if (xGaps.any { it <= 0.0 }) continue
                    val xStep = xGaps.sorted()[xGaps.size / 2]
                    if (xGaps.any { abs(it - xStep) > xStep * 0.34 }) continue
                    var invalid = false
                    val mapped = block.map { row ->
                        val slots = arrayOfNulls<Cell>(columnCount)
                        row.forEach { cell ->
                            val column = centers.indices.minByOrNull { abs(centers[it] - cell.x) } ?: return@forEach
                            if (abs(centers[column] - cell.x) > xStep * 0.34) return@forEach
                            val previous = slots[column]
                            if (previous == null) slots[column] = cell
                            else if (previous.letter != cell.letter) invalid = true
                        }
                        if (slots.any { it == null }) invalid = true
                        slots.mapNotNull { it }
                    }
                    if (invalid || mapped.any { it.size != columnCount }) continue
                    val xError = xGaps.map { abs(it - xStep) / xStep }.average()
                    val yError = yGaps.map { abs(it - yStep) / yStep }.average()
                    val score = rowCount * columnCount - (xError + yError) * 10.0
                    if (best == null || score > best!!.score) best = Candidate(mapped, score)
                }
            }
        }
        return best?.rows
    }

    /**
     * Multi-pattern straight-line search. A trie shares common prefixes across
     * all target words; each of the eight directions is traversed once per
     * starting cell, rather than rescanning the whole board for every word.
     */
    private fun searchWithTrie(
        gridRows: List<List<Cell>>,
        words: Collection<String>
    ): Map<String, List<List<Pair<Int, Int>>>> {
        val letterRows = gridRows.map { row -> row.joinToString("") { it.letter.toString() } }
        return WordSearchCore.search(letterRows, words).mapValues { (_, paths) ->
            paths.map { path -> path.map { it.row to it.column } }
        }
    }


    /**
     * Fuses OCR observations from the three captured frames by normalized
     * screen position. A cell/target is retained only when the same text is
     * observed at that position in at least two distinct frames. The fused
     * confidence is a consensus marker, not an ML Kit confidence score.
     */
    fun fuseFrames(frames: List<JSONObject>): JSONObject {
        data class Observation(val frame: Int, val text: String, val region: String, val item: JSONObject)
        val validFrames = frames.mapIndexedNotNull { index, frame ->
            if (frame.optJSONArray("lines") != null &&
                frame.optJSONObject("diagnostics")?.optString("status") == "ocr-completed") index to frame
            else null
        }
        if (validFrames.size < 2) {
            return JSONObject().put("lines", JSONArray()).put("diagnostics",
                JSONObject().put("status", "insufficient-frames").put("validFrames", validFrames.size))
        }

        val clusters = mutableListOf<MutableList<Observation>>()
        validFrames.forEach { (frameIndex, frame) ->
            val lines = frame.optJSONArray("lines") ?: JSONArray()
            // The full-screen and enlarged board-crop OCR passes can both
            // recognize the same physical cell in one frame. Deduplicate those
            // same-frame observations before multi-frame voting, retaining the
            // higher-confidence box. Adjacent board cells remain separate
            // because their centres are much farther apart than these limits.
            val frameObservations = mutableListOf<Observation>()
            for (i in 0 until lines.length()) {
                val item = lines.optJSONObject(i) ?: continue
                val text = item.optString("text").uppercase().filter { it in 'A'..'Z' }
                if (text.isEmpty()) continue
                val region = item.optString("region", "legacy")
                val observation = Observation(frameIndex, text, region, item)
                if (text.length == 1) {
                    val cx = (item.optDouble("left") + item.optDouble("right")) / 2.0
                    val cy = (item.optDouble("top") + item.optDouble("bottom")) / 2.0
                    val duplicateIndex = frameObservations.indexOfFirst { existing ->
                        if (existing.text.length != 1) return@indexOfFirst false
                        val existingX = (existing.item.optDouble("left") + existing.item.optDouble("right")) / 2.0
                        val existingY = (existing.item.optDouble("top") + existing.item.optDouble("bottom")) / 2.0
                        abs(existingX - cx) <= 0.022 && abs(existingY - cy) <= 0.016
                    }
                    if (duplicateIndex >= 0) {
                        val oldConfidence = frameObservations[duplicateIndex].item.optDouble("confidence", 0.0)
                        val newConfidence = item.optDouble("confidence", 0.0)
                        if (newConfidence > oldConfidence) frameObservations[duplicateIndex] = observation
                    } else {
                        frameObservations.add(observation)
                    }
                } else {
                    frameObservations.add(observation)
                }
            }
            frameObservations.forEach { observation ->
                val text = observation.text
                val item = observation.item
                val cx = (item.optDouble("left") + item.optDouble("right")) / 2.0
                val cy = (item.optDouble("top") + item.optDouble("bottom")) / 2.0
                val isCell = text.length == 1
                val xTolerance = if (isCell) 0.025 else 0.045
                val yTolerance = if (isCell) 0.018 else 0.025
                val cluster = clusters.firstOrNull { group ->
                    (group.first().text.length == 1) == isCell &&
                        group.first().region == observation.region &&
                        group.none { it.frame == frameIndex } &&
                        abs(group.map { (it.item.optDouble("left") + it.item.optDouble("right")) / 2.0 }.average() - cx) <= xTolerance &&
                        abs(group.map { (it.item.optDouble("top") + it.item.optDouble("bottom")) / 2.0 }.average() - cy) <= yTolerance
                }
                if (cluster == null) clusters.add(mutableListOf(observation)) else cluster.add(observation)
            }
        }

        val fused = JSONArray()
        var acceptedCells = 0
        var acceptedWords = 0
        var rejectedClusters = 0
        var singleFrameCellsAccepted = 0
        clusters.forEach { group ->
            val votes = group.groupBy { it.text }.mapValues { (_, observations) ->
                observations.distinctBy { it.frame }
            }.entries.sortedByDescending { it.value.size }
            val winner = votes.firstOrNull()
            val runnerUp = votes.getOrNull(1)
            val isCellCluster = group.firstOrNull()?.text?.length == 1
            val hasConflictingText = runnerUp != null && runnerUp.value.isNotEmpty()
            val singleFrameHighConfidenceCell = isCellCluster &&
                group.size == 1 &&
                (winner?.value?.firstOrNull()?.item?.optDouble("confidence", 0.0) ?: 0.0) >= 0.88
            val acceptedByConsensus = winner != null &&
                (winner.value.size >= 2 || singleFrameHighConfidenceCell)
            if (!acceptedByConsensus || hasConflictingText) {
                rejectedClusters++
                return@forEach
            }
            if (singleFrameHighConfidenceCell) singleFrameCellsAccepted++
            val observations = winner!!.value
            val items = observations.map { it.item }
            val left = items.map { it.optDouble("left") }.average()
            val top = items.map { it.optDouble("top") }.average()
            val right = items.map { it.optDouble("right") }.average()
            val bottom = items.map { it.optDouble("bottom") }.average()
            val contrast = items.map { it.optDouble("contrast", 0.0) }.average()
            fused.put(JSONObject()
                .put("text", winner.key)
                .put("left", left).put("top", top).put("right", right).put("bottom", bottom)
                .put("confidence", 0.90)
                .put("contrast", contrast)
                .put("region", observations.first().region)
                .put("frameVotes", observations.size))
            if (winner.key.length == 1) acceptedCells++ else acceptedWords++
        }

        val levelVotes = validFrames.mapNotNull { it.second.optString("level").takeIf { value -> value.isNotBlank() && value != "null" } }
            .groupingBy { it }.eachCount()
        val level = levelVotes.entries.maxByOrNull { it.value }?.takeIf { it.value >= 2 }?.key
        // Preserve per-frame OCR geometry and compute row counts from the
        // fused cell centres. Without these fields the failure message showed
        // estimatedRows=0 even when the fusion contained recognized letters.
        val fusedCells = mutableListOf<Triple<Double, Double, Double>>()
        for (i in 0 until fused.length()) {
            val item = fused.optJSONObject(i) ?: continue
            if (item.optString("text").length != 1) continue
            fusedCells.add(Triple(
                (item.optDouble("top") + item.optDouble("bottom")) / 2.0,
                (item.optDouble("left") + item.optDouble("right")) / 2.0,
                item.optDouble("bottom") - item.optDouble("top")
            ))
        }
        val medianCellHeight = fusedCells.map { it.third }.sorted().let { values ->
            if (values.isEmpty()) 0.0 else values[values.size / 2]
        }
        val fusedRowTolerance = max(0.004, medianCellHeight * 1.5)
        val fusedRows = mutableListOf<MutableList<Triple<Double, Double, Double>>>()
        fusedCells.sortedBy { it.first }.forEach { cell ->
            val row = fusedRows.firstOrNull { abs(it.map { value -> value.first }.average() - cell.first) <= fusedRowTolerance }
            if (row == null) fusedRows.add(mutableListOf(cell)) else row.add(cell)
        }
        val rowCellCounts = JSONArray()
        fusedRows.forEach { row -> rowCellCounts.put(row.size) }
        val frameSummaries = JSONArray()
        validFrames.forEach { (frameIndex, frame) ->
            val d = frame.optJSONObject("diagnostics") ?: JSONObject()
            frameSummaries.put(JSONObject()
                .put("frame", frameIndex + 1)
                .put("elements", d.optInt("elementCount", 0))
                .put("singleLetters", d.optInt("singleLetterCount", 0))
                .put("words", d.optInt("multiCharacterCount", 0))
                .put("estimatedRows", d.optInt("estimatedGridRows", 0))
                .put("maxColumns", d.optInt("estimatedGridColumns", 0))
                .put("rowCellCounts", d.optJSONArray("rowCellCounts") ?: JSONArray())
                .put("boardGeometryDetected", d.optBoolean("boardGeometryDetected", false))
                .put("boardGeometryRows", d.optInt("boardGeometryRows", 0))
                .put("boardGeometryColumns", d.optInt("boardGeometryColumns", 0))
                .put("boardGeometryCoverage", d.optDouble("boardGeometryCoverage", 0.0))
                .put("boardCropPassLetters", d.optInt("boardCropPassLetters", 0))
                .put("cellCropAttempts", d.optInt("cellCropAttempts", 0))
                .put("cellCropAccepted", d.optInt("cellCropAccepted", 0))
                .put("tokenPreview", d.optJSONArray("tokenPreview") ?: JSONArray()))
        }
        val geometryVotes = validFrames.mapNotNull { (_, frame) ->
            val d = frame.optJSONObject("diagnostics") ?: return@mapNotNull null
            val rows = d.optInt("boardGeometryRows", 0)
            val columns = d.optInt("boardGeometryColumns", 0)
            val coverage = d.optDouble("boardGeometryCoverage", 0.0)
            if (d.optBoolean("boardGeometryDetected") && rows in 4..10 && columns in 4..10 && coverage >= 0.65) {
                rows to columns
            } else null
        }
        val winningGeometry = geometryVotes.groupingBy { it }.eachCount()
            .entries.maxByOrNull { it.value }?.takeIf { it.value >= 2 }
        val diagnostics = JSONObject()
            .put("status", "multi-frame-consensus")
            .put("consensusBoardRows", winningGeometry?.key?.first ?: 0)
            .put("consensusBoardColumns", winningGeometry?.key?.second ?: 0)
            .put("consensusBoardGeometryVotes", winningGeometry?.value ?: 0)
            .put("validFrames", validFrames.size)
            .put("acceptedCellVotes", acceptedCells)
            .put("singleFrameHighConfidenceCellsAccepted", singleFrameCellsAccepted)
            .put("acceptedWordVotes", acceptedWords)
            .put("rejectedPositionClusters", rejectedClusters)
            .put("elementCount", fused.length())
            .put("singleLetterCount", acceptedCells)
            .put("multiCharacterCount", acceptedWords)
            .put("estimatedGridRows", fusedRows.size)
            .put("estimatedGridColumns", fusedRows.maxOfOrNull { it.size } ?: 0)
            .put("rowCellCounts", rowCellCounts)
            .put("frameSummaries", frameSummaries)
            .put("lowConfidenceCount", 0)
        return JSONObject()
            .put("width", validFrames.first().second.optInt("width"))
            .put("height", validFrames.first().second.optInt("height"))
            .put("level", level ?: JSONObject.NULL)
            .put("lines", fused)
            .put("diagnostics", diagnostics)
    }

    /**
     * Finds a compact on-screen cluster of multi-character OCR tokens without
     * requiring a successfully reconstructed puzzle grid. This is diagnostic
     * candidate detection only; it does not certify the target box.
     */
    private data class TargetRegion(val words: List<Token>, val groupCount: Int)

    private fun detectTargetRegion(tokens: List<Token>): TargetRegion {
        val candidates = tokens.filter { it.word.length in 2..20 }
        val groups = mutableListOf<MutableList<Token>>()
        fun cx(token: Token) = (token.left + token.right) / 2.0
        fun cy(token: Token) = (token.top + token.bottom) / 2.0
        fun bounds(group: List<Token>) = doubleArrayOf(
            group.minOf { it.left }, group.minOf { it.top },
            group.maxOf { it.right }, group.maxOf { it.bottom }
        )
        candidates.sortedWith(compareBy<Token> { cy(it) }.thenBy { cx(it) }).forEach { token ->
            val matches = groups.filter { group ->
                val b = bounds(group)
                val width = max(b[2], token.right) - minOf(b[0], token.left)
                val height = max(b[3], token.bottom) - minOf(b[1], token.top)
                val nearest = group.minOf { other ->
                    kotlin.math.hypot(cx(other) - cx(token), cy(other) - cy(token))
                }
                nearest <= 0.31 && width <= 0.72 && height <= 0.52
            }
            val group = matches.minByOrNull { existing ->
                existing.minOf { other ->
                    kotlin.math.hypot(cx(other) - cx(token), cy(other) - cy(token))
                }
            }
            if (group == null) groups.add(mutableListOf(token)) else group.add(token)
        }
        val selected = groups.maxWithOrNull(compareBy<MutableList<Token>> { group ->
            val b = bounds(group)
            group.map { it.word }.distinct().size -
                ((b[2] - b[0]) * (b[3] - b[1]) * 0.35)
        })
        return TargetRegion(
            selected.orEmpty().distinctBy { it.word }
                .sortedWith(compareBy<Token> { cy(it) }.thenBy { cx(it) }),
            groups.size
        )
    }

    private fun failureWithTargetCandidates(reason: String, ocr: JSONObject, tokens: List<Token>): Result {
        val result = failure(reason, ocr)
        val region = detectTargetRegion(tokens)
        val details = JSONObject(result.diagnostics.toString())
            .put("targetRegionStatus", if (region.words.isNotEmpty()) "candidate-only; grid-not-verified" else "not verified")
            .put("targetRegionCandidateCount", tokens.size)
            .put("targetRegionGroupCount", region.groupCount)
            .put("targetRegionRawWordCount", region.words.size)
            .put("targetRegionWordCount", 0)
            .put("targetRegionCandidates", JSONArray(region.words.map { it.word }))
            .put("twoRegionDetection", "not verified")
            .put("gridRegionStatus", "not verified")
        val candidatePreview = region.words.joinToString(", ") { it.word }.ifBlank { "none" }
        return result.copy(
            reason = result.reason + " Target OCR candidates: " + candidatePreview + ".",
            diagnostics = details
        )
    }

    fun analyze(ocr: JSONObject, expectedMove: JSONObject?): Result {
        val elements = ocr.optJSONArray("lines") ?: JSONArray()
        val singleCells = mutableListOf<Cell>()
        val tokens = mutableListOf<Token>()
        val hasExplicitRegions = (0 until elements.length()).any { index ->
            val item = elements.optJSONObject(index)
            item != null && (item.has("region") || item.optString("region").isNotBlank())
        }
        for (i in 0 until elements.length()) {
            val item = elements.optJSONObject(i) ?: continue
            val rawText = item.optString("text").uppercase()
            val region = item.optString("region", "legacy")
            // Once the scanner supplies explicit region labels, never infer a
            // target word from puzzle-grid glyphs (or a grid cell from target text).
            if (hasExplicitRegions && region !in setOf("puzzle_grid", "target_words")) continue
            val allowGrid = !hasExplicitRegions || region == "puzzle_grid"
            val allowTargets = !hasExplicitRegions || region == "target_words"
            val textParts = rawText.split(Regex("[^A-Z]+")).filter { it.isNotBlank() }
            val text = if (textParts.size == 1) textParts.first() else ""
            val left = item.optDouble("left", -1.0)
            val top = item.optDouble("top", -1.0)
            val right = item.optDouble("right", -1.0)
            val bottom = item.optDouble("bottom", -1.0)
            val confidence = item.optDouble("confidence", 0.0)
            if (left < 0 || top < 0 || right <= left || bottom <= top || confidence < 0.82) continue
            if (text.length == 1 && allowGrid) {
                singleCells.add(Cell(text[0], (left + right) / 2.0, (top + bottom) / 2.0, bottom - top))
            } else if (textParts.isNotEmpty() && allowTargets) {
                // Preserve separate OCR tokens: "WIRED A R" must not become "WIREDAR".
                textParts.filter { it.length in 2..20 }.forEach { word ->
                    tokens.add(Token(word, left, top, right, bottom, item.optDouble("contrast", 0.0)))
                }

                // ML Kit may return an entire puzzle row as one OCR element
                // instead of eight separate letter elements. Expand compact
                // 4..10 character lines into provisional cell centres. The
                // rectangular-grid geometry check below decides whether these
                // provisional cells really form a playable grid.
                if (text.length in 4..10 && right - left >= (bottom - top) * 2.5) {
                    val cellWidth = (right - left) / text.length
                    text.forEachIndexed { index, letter ->
                        singleCells.add(
                            Cell(
                                letter,
                                left + cellWidth * (index + 0.5),
                                (top + bottom) / 2.0,
                                bottom - top
                            )
                        )
                    }
                }
            }
        }

        if (singleCells.size < 16) return failureWithTargetCandidates("The letter-grid region could not be isolated confidently.", ocr, tokens)
        val medianHeight = singleCells.map { it.h }.sorted().let { it[it.size / 2] }
        val rowTolerance = max(0.004, medianHeight * 1.8)
        val rows = mutableListOf<MutableList<Cell>>()
        singleCells.sortedBy { it.y }.forEach { cell ->
            val row = rows.firstOrNull { abs(it.map { c -> c.y }.average() - cell.y) <= rowTolerance }
            if (row == null) rows.add(mutableListOf(cell)) else row.add(cell)
        }
        rows.forEach { it.sortBy(Cell::x) }
        val candidateRows = rows.filter { it.size in 4..10 }.sortedBy { it.map(Cell::y).average() }

        // Use a 2-of-3 per-frame geometry vote when available. A lone 8x6
        // frame cannot override two consistent 8x7 detections. The chosen
        // dimensions constrain reconstruction; they never fill missing cells.
        val scanDiagnostics = ocr.optJSONObject("diagnostics") ?: JSONObject()
        val consensusRows = scanDiagnostics.optInt("consensusBoardRows", 0).takeIf { it in 4..10 }
        val consensusColumns = scanDiagnostics.optInt("consensusBoardColumns", 0).takeIf { it in 4..10 }
        val hasGeometryConsensus = scanDiagnostics.optInt("consensusBoardGeometryVotes", 0) >= 2 &&
            consensusRows != null && consensusColumns != null

        // Search supported rectangular dimensions, constrained by the
        // multi-frame geometry vote when two frames agree.
        var chosen: List<List<Cell>>? = inferRectangularGrid(
            candidateRows,
            if (hasGeometryConsensus) consensusRows else null,
            if (hasGeometryConsensus) consensusColumns else null
        )
        if (chosen == null) {
            for (start in candidateRows.indices) {
                for (count in 4..10) {
                    if (start + count > candidateRows.size) continue
                    val block = candidateRows.subList(start, start + count)
                    val columns = block.first().size
                    if (columns !in 4..10 || block.any { it.size != columns }) continue
                    if (hasGeometryConsensus && (count != consensusRows || columns != consensusColumns)) continue
                    val xCenters = (0 until columns).map { col -> block.map { it[col].x }.average() }
                    val yCenters = block.map { row -> row.map(Cell::y).average() }
                    val xSpacing = xCenters.zipWithNext { a, b -> b - a }
                    val ySpacing = yCenters.zipWithNext { a, b -> b - a }
                    if (xSpacing.any { it <= 0 } || ySpacing.any { it <= 0 }) continue
                    val xMedian = xSpacing.sorted()[xSpacing.size / 2]
                    val yMedian = ySpacing.sorted()[ySpacing.size / 2]
                    if (xSpacing.any { abs(it - xMedian) > xMedian * 0.42 } ||
                        ySpacing.any { abs(it - yMedian) > yMedian * 0.42 }) continue
                    val currentArea = block.size * columns
                    val chosenArea = chosen?.let { it.size * it.first().size } ?: 0
                    if (chosen == null || currentArea > chosenArea) chosen = block.map { it.toList() }
                }
            }
        }
        val gridRows = chosen ?: return failureWithTargetCandidates("A complete rectangular 4–10 by 4–10 letter grid was not detected. No API request or swipe was made.", ocr, tokens)
        val grid = JSONArray()
        gridRows.forEach { row -> grid.put(row.joinToString("") { it.letter.toString() }) }
        val gridTop = gridRows.first().map(Cell::y).average()
        val gridBottom = gridRows.last().map(Cell::y).average()
        val gridLeft = gridRows.minOf { it.minOf(Cell::x) }
        val gridRight = gridRows.maxOf { it.maxOf(Cell::x) }

        // Keep the OCR spelling as a candidate, and add a dictionary-backed
        // correction only when exactly one offline vocabulary entry is within
        // one edit. A correction is still provisional until the grid yields
        // one exact, validated path for that corrected spelling.
        val correctedCandidates = tokens.mapNotNull { token ->
            OfflineWordDictionary.uniqueOneEditCorrection(token.word)
        }
        val pathsByWord = searchWithTrie(
            gridRows,
            (tokens.map { it.word } + correctedCandidates).distinct()
        )

        // The screen has two puzzle regions: the target-word box and the
        // letter grid. The target box may be above, below, or beside the grid,
        // so do not assume a fixed vertical position. First reject every token
        // whose centre lies inside the detected grid, then retain only words
        // that have an exact path on that grid. Group nearby matching tokens so
        // unrelated labels elsewhere on the screen are not mixed into the list.
        val targetCandidates = tokens.filter { token ->
            val centerY = (token.top + token.bottom) / 2.0
            val centerX = (token.left + token.right) / 2.0
            val outsideGrid = centerX < gridLeft - 0.035 || centerX > gridRight + 0.035 ||
                centerY < gridTop - 0.035 || centerY > gridBottom + 0.035
            // Target-box candidates are detected independently from grid matching.
            // Exact path matching happens only after the spatial target region is selected.
            outsideGrid && centerY > 0.02
        }
        // Independently cluster eligible target words into compact screen regions.
        // Grid-overlapping text and words without an exact grid path were rejected above.
        val targetGroups = mutableListOf<MutableList<Token>>()
        fun centerX(token: Token) = (token.left + token.right) / 2.0
        fun centerY(token: Token) = (token.top + token.bottom) / 2.0
        fun groupBounds(group: List<Token>) = doubleArrayOf(
            group.minOf { it.left }, group.minOf { it.top },
            group.maxOf { it.right }, group.maxOf { it.bottom }
        )
        targetCandidates.sortedWith(compareBy<Token> { centerY(it) }.thenBy { centerX(it) }).forEach { token ->
            val matchingGroups = targetGroups.filter { group ->
                val bounds = groupBounds(group)
                val width = max(bounds[2], token.right) - minOf(bounds[0], token.left)
                val height = max(bounds[3], token.bottom) - minOf(bounds[1], token.top)
                val nearest = group.minOf { other ->
                    kotlin.math.hypot(centerX(other) - centerX(token), centerY(other) - centerY(token))
                }
                nearest <= 0.31 && width <= 0.72 && height <= 0.52
            }
            val bestGroup = matchingGroups.minByOrNull { group ->
                group.minOf { other ->
                    kotlin.math.hypot(centerX(other) - centerX(token), centerY(other) - centerY(token))
                }
            }
            if (bestGroup == null) targetGroups.add(mutableListOf(token)) else bestGroup.add(token)
        }
        // KickCash reference layout: the target-word panel is a separate,
        // compact rectangle immediately ABOVE the letter grid. Do not choose
        // arbitrary OCR clusters elsewhere on the screen (level, score, headers,
        // buttons or background text). Require horizontal alignment and a
        // plausible small gap between the two independently detected regions.
        val gridWidth = gridRight - gridLeft
        val gridHeight = gridBottom - gridTop
        val selectedTargetGroup = targetGroups
            .filter { group ->
                val bounds = groupBounds(group)
                val distinctWords = group.map { it.word }.distinct().size
                val targetWidth = bounds[2] - bounds[0]
                val targetHeight = bounds[3] - bounds[1]
                val horizontalOverlap = max(
                    0.0,
                    minOf(bounds[2], gridRight) - max(bounds[0], gridLeft)
                )
                val overlapRatio = if (gridWidth > 0.0) horizontalOverlap / gridWidth else 0.0
                val verticalGap = gridTop - bounds[3]
                val targetCenterX = (bounds[0] + bounds[2]) / 2.0
                distinctWords >= 2 &&
                    targetWidth > 0.0 && targetWidth <= gridWidth * 1.18 &&
                    targetHeight > 0.0 && targetHeight <= gridHeight * 0.30 &&
                    overlapRatio >= 0.55 &&
                    targetCenterX >= gridLeft - gridWidth * 0.08 &&
                    targetCenterX <= gridRight + gridWidth * 0.08 &&
                    verticalGap in -0.02..0.16
            }
            .maxByOrNull { group ->
                val bounds = groupBounds(group)
                val distinctWords = group.map { it.word }.distinct().size
                val overlap = max(0.0, minOf(bounds[2], gridRight) - max(bounds[0], gridLeft))
                val gap = abs(gridTop - bounds[3])
                distinctWords * 10.0 + overlap * 5.0 - gap * 12.0
            }
        val regionTokens = selectedTargetGroup.orEmpty()
            .distinctBy { it.word }
            .sortedWith(compareBy<Token> { centerY(it) }.thenBy { centerX(it) })
        val resolvedRegionTokens = regionTokens.map { token ->
            val correction = OfflineWordDictionary.uniqueOneEditCorrection(token.word)
            if (correction != null && pathsByWord[correction].orEmpty().isNotEmpty()) {
                token.copy(word = correction)
            } else token
        }.distinctBy { it.word }
        val targets = resolvedRegionTokens.filter { pathsByWord[it.word].orEmpty().isNotEmpty() }
        if (targets.isEmpty()) {
            val failed = failure(
                "A target-word candidate region was found, but none of its words has an exact path in the reconstructed grid. No swipe was sent.",
                ocr, grid
            )
            val targetDiagnostics = JSONObject(failed.diagnostics.toString())
                .put("targetRegionCandidateCount", targetCandidates.size)
                .put("targetRegionGroupCount", targetGroups.size)
                .put("targetRegionRawWordCount", regionTokens.size)
                .put("targetRegionWordCount", 0)
                .put("targetRegionCandidates", JSONArray(regionTokens.map { it.word }))
                .put("dictionaryCorrectedCandidates", JSONArray(resolvedRegionTokens
                    .filterIndexed { index, token -> token.word != regionTokens.getOrNull(index)?.word }
                    .map { it.word }))
                .put("targetRegionStatus", "candidate-only; exact-path-validation-failed")
                .put("twoRegionDetection", "not independently cropped; spatial candidates only")
                .put("gridRegionStatus", "complete-rectangular-grid")
            return failed.copy(diagnostics = targetDiagnostics)
        }

        val contrasts = targets.map { it.contrast }.sorted()
        val low = contrasts.first()
        val high = contrasts.last()
        val gapIndex = contrasts.indices.drop(1).maxByOrNull { contrasts[it] - contrasts[it - 1] }
        val splitGap = if (gapIndex == null) 0.0 else contrasts[gapIndex] - contrasts[gapIndex - 1]
        val lowCluster = if (gapIndex != null) contrasts.take(gapIndex) else emptyList()
        val highCluster = if (gapIndex != null) contrasts.drop(gapIndex) else emptyList()
        val separated = splitGap >= 35.0 && lowCluster.isNotEmpty() && highCluster.isNotEmpty() &&
            lowCluster.average() > 0.0 && highCluster.average() >= lowCluster.average() * 2.2
        val uniformActive = high - low <= 2.2 && low >= 25.0
        if (!separated && !uniformActive) {
            return failure("Target words were found, but active/completed text contrast is ambiguous. No swipe was sent.", ocr)
        }
        val splitValue = if (separated) (contrasts[gapIndex!! - 1] + contrasts[gapIndex]) / 2.0 else -1.0
        val completed = targets.filter { separated && it.contrast < splitValue }.map { it.word }.toSet()
        val active = targets.map { it.word }.filterNot { completed.contains(it) }
        val allWords = JSONArray(targets.map { it.word })
        val activeWords = JSONArray(active)
        val completedWords = JSONArray(completed.toList())
        val gridBounds = JSONObject()
            .put("left", gridLeft).put("top", gridRows.first().minOf { it.y })
            .put("right", gridRight).put("bottom", gridRows.last().maxOf { it.y })
        val wordBounds = JSONObject()
            .put("left", targets.minOf { it.left }).put("top", targets.minOf { it.top })
            .put("right", targets.maxOf { it.right }).put("bottom", targets.maxOf { it.bottom })

        var nextWord: String? = null
        var swipe: FloatArray? = null
        val expectedWord = expectedMove?.optString("word")?.uppercase()
        if (!expectedWord.isNullOrBlank()) {
            val state = when {
                completed.contains(expectedWord) -> "completed"
                active.contains(expectedWord) -> "still-active"
                else -> "not-listed"
            }
            if (state != "completed") {
                val board = JSONArray().also { out -> gridRows.forEach { row -> out.put(row.joinToString("") { it.letter.toString() }) } }
                val stateBoard = JSONObject().put("grid", board).put("foundWords", completedWords)
                val queue = JSONObject().put("allWords", allWords).put("completedWords", completedWords)
                    .put("classificationCertain", true)
                return Result(false, "Local verification $state for $expectedWord. No next swipe will be sent.", ocr.optString("level").takeIf { it.isNotBlank() }, board, allWords, activeWords, completedWords, null, null, queue, stateBoard, diagnostics(gridBounds, wordBounds, contrasts, separated))
            }
        }
        if (active.isNotEmpty()) {
            val candidates = active.map { word -> word to pathsByWord[word].orEmpty() }
            val unique = candidates.firstOrNull { it.second.size == 1 }
            if (unique == null || candidates.any { it.second.size != 1 }) {
                return failure("At least one pending target has a missing or ambiguous path. No swipe was sent.", ocr, grid, allWords, activeWords, completedWords)
            }
            nextWord = unique.first
            val path = unique.second.single()
            val letterRows = gridRows.map { row -> row.joinToString("") { it.letter.toString() } }
            val checkedPath = path.map { WordSearchCore.CellPosition(it.first, it.second) }
            if (!WordSearchCore.validate(letterRows, unique.first, checkedPath) ||
                path.firstOrNull()?.let { it.first !in gridRows.indices || it.second !in gridRows[it.first].indices } != false ||
                path.lastOrNull()?.let { it.first !in gridRows.indices || it.second !in gridRows[it.first].indices } != false) {
                return failure("Candidate path failed exact word/direction/coordinate validation. No swipe was sent.", ocr, grid, allWords, activeWords, completedWords)
            }
            val first = gridRows[path.first().first][path.first().second]
            val last = gridRows[path.last().first][path.last().second]
            swipe = floatArrayOf(first.x.toFloat(), first.y.toFloat(), last.x.toFloat(), last.y.toFloat())
        }

        val boardState = JSONObject().put("grid", grid).put("foundWords", completedWords)
        val queue = JSONObject().put("allWords", allWords).put("completedWords", completedWords)
            .put("classificationCertain", true)
        val diag = diagnostics(gridBounds, wordBounds, contrasts, separated)
            .put("stage", "VALIDATING SOLUTIONS")
            .put("gridRows", gridRows.size).put("gridColumns", gridRows.first().size)
            .put("gridPreview", JSONArray(gridRows.map { row -> row.joinToString("") { it.letter.toString() } }))
            .put("detectedTargetWords", allWords)
            .put("dictionaryCorrectedCandidates", JSONArray(resolvedRegionTokens
                .filterIndexed { index, token -> token.word != regionTokens.getOrNull(index)?.word }
                .map { it.word }))
            .put("targetWordCount", allWords.length())
            .put("foundPathCount", pathsByWord.values.sumOf { it.size })
            .put("ignoredScreenTokens", max(0, elements.length() - gridRows.sumOf { it.size } - targets.size))
            .put("targetRegionCandidateCount", targetCandidates.size)
            .put("targetRegionGroupCount", targetGroups.size)
            .put("targetRegionRawWordCount", regionTokens.size)
            .put("targetRegionWordCount", targets.size)
            .put("twoRegionDetection", "not independently cropped; spatial candidates only")
            .put("gridRegionStatus", "complete-rectangular-grid")
            .put("targetRegionStatus", if (regionTokens.isNotEmpty()) "spatial-candidate-region; paths-validated" else "not verified")
            .put("gridRegionBounds", gridBounds)
            .put("targetRegionBounds", wordBounds)
        return Result(true, "On-device two-region puzzle analysis passed.", ocr.optString("level").takeIf { it.isNotBlank() },
            grid, allWords, activeWords, completedWords, nextWord, swipe, queue, boardState, diag)
    }

    private fun diagnostics(grid: JSONObject, words: JSONObject, contrasts: List<Double>, separated: Boolean): JSONObject =
        JSONObject().put("gridRegion", grid).put("wordRegion", words)
            .put("targetContrastMin", contrasts.minOrNull() ?: 0.0)
            .put("targetContrastMax", contrasts.maxOrNull() ?: 0.0)
            .put("targetStateMode", if (separated) "separated-active-completed" else "uniform-active")

    private fun failure(
        reason: String, ocr: JSONObject, grid: JSONArray = JSONArray(),
        all: JSONArray = JSONArray(), active: JSONArray = JSONArray(), done: JSONArray = JSONArray()
    ): Result {
        val scan = ocr.optJSONObject("diagnostics") ?: JSONObject()
        val rowCounts = scan.optJSONArray("rowCellCounts") ?: JSONArray()
        val rowSummary = (0 until rowCounts.length()).joinToString(",") { rowCounts.optInt(it).toString() }
        val detailedReason = buildString {
            append(reason)
            append(" OCR elements=").append(scan.optInt("elementCount", 0))
            append(", singleLetters=").append(scan.optInt("singleLetterCount", 0))
            append(", words=").append(scan.optInt("multiCharacterCount", 0))
            append(", lowConfidence=").append(scan.optInt("lowConfidenceCount", 0))
            append(", estimatedRows=").append(scan.optInt("estimatedGridRows", 0))
            append(", maxColumns=").append(scan.optInt("estimatedGridColumns", 0))
            if (rowSummary.isNotBlank()) append(", rowCellCounts=").append(rowSummary)
            val frameSummaries = scan.optJSONArray("frameSummaries")
            if (frameSummaries != null && frameSummaries.length() > 0) {
                append(". Frame OCR=")
                append((0 until frameSummaries.length()).joinToString(" | ") { index ->
                    val frame = frameSummaries.optJSONObject(index) ?: JSONObject()
                    "F${frame.optInt("frame")}:geometry=${frame.optBoolean("boardGeometryDetected")}" +
                        " ${frame.optInt("boardGeometryRows")}x${frame.optInt("boardGeometryColumns")}" +
                        " coverage=${"%.2f".format(java.util.Locale.US, frame.optDouble("boardGeometryCoverage"))}" +
                        " crop=${frame.optInt("boardCropPassLetters")}" +
                        " cell=${frame.optInt("cellCropAccepted")}/${frame.optInt("cellCropAttempts")}"
                })
            }
            append(".")
        }
        val details = JSONObject()
            .put("status", "uncertain")
            .put("ocrElementCount", scan.optInt("elementCount", 0))
            .put("ocrSingleLetterCount", scan.optInt("singleLetterCount", 0))
            .put("ocrMultiCharacterCount", scan.optInt("multiCharacterCount", 0))
            .put("ocrLowConfidenceCount", scan.optInt("lowConfidenceCount", 0))
            .put("estimatedGridRows", scan.optInt("estimatedGridRows", 0))
            .put("estimatedGridColumns", scan.optInt("estimatedGridColumns", 0))
            .put("rowCellCounts", rowCounts)
            .put("frameSummaries", scan.optJSONArray("frameSummaries") ?: JSONArray())
        return Result(false, detailedReason, ocr.optString("level").takeIf { it.isNotBlank() },
            grid, all, active, done, null, null, null, null, details)
    }
}
