package ai.gamepilot.companion

import org.json.JSONArray
import org.json.JSONObject

/**
 * Validates structured 6x6 parking-board observations.
 * This does not parse screenshots; a trusted vision parser must supply the observations.
 */
object ParkingBoardTransitionValidator {
    private const val SIZE = 6

    data class Car(
        val id: String,
        val orientation: String,
        val row: Int,
        val col: Int,
        val length: Int
    ) {
        fun cells(): List<Pair<Int, Int>> = (0 until length).map { offset ->
            if (orientation == "H") row to (col + offset) else (row + offset) to col
        }
    }

    fun validate(before: JSONObject, after: JSONObject, direction: String): JSONObject {
        return try {
            val first = parseBoard(before)
            val second = parseBoard(after)
            if (first.keys != second.keys) return failure("vehicle-set-changed")
            val changed = first.keys.filter { first[it] != second[it] }
            if (changed.size != 1) return failure("expected-exactly-one-vehicle-to-move")

            val id = changed.single()
            val oldCar = first.getValue(id)
            val newCar = second.getValue(id)
            if (oldCar.orientation != newCar.orientation || oldCar.length != newCar.length ||
                oldCar.row != newCar.row && oldCar.orientation == "H" ||
                oldCar.col != newCar.col && oldCar.orientation == "V"
            ) return failure("vehicle-shape-or-axis-changed")

            val delta = if (oldCar.orientation == "H") newCar.col - oldCar.col else newCar.row - oldCar.row
            val expected = when (direction) {
                "left" -> oldCar.orientation == "H" && delta < 0
                "right" -> oldCar.orientation == "H" && delta > 0
                "up" -> oldCar.orientation == "V" && delta < 0
                "down" -> oldCar.orientation == "V" && delta > 0
                else -> false
            }
            if (!expected) return failure("direction-does-not-match-transition")

            val occupiedByOthers = first.values.filter { it.id != id }.flatMap { it.cells() }.toSet()
            val step = if (delta > 0) 1 else -1
            val start = if (oldCar.orientation == "H") oldCar.col else oldCar.row
            val end = if (newCar.orientation == "H") newCar.col else newCar.row
            var position = start + step
            while (if (step > 0) position <= end else position >= end) {
                val candidate = if (oldCar.orientation == "H") oldCar.copy(col = position) else oldCar.copy(row = position)
                if (candidate.cells().any { it in occupiedByOthers }) return failure("path-blocked")
                position += step
            }

            JSONObject()
                .put("valid", true)
                .put("status", "verified-structured-transition")
                .put("movedVehicleId", id)
                .put("direction", direction)
                .put("distance", kotlin.math.abs(delta))
        } catch (error: Exception) {
            failure(error.message ?: "invalid-board-observation")
        }
    }

    private fun parseBoard(board: JSONObject): Map<String, Car> {
        require(board.optInt("size", 0) == SIZE) { "board-size-must-be-6" }
        val array = board.optJSONArray("cars") ?: throw IllegalArgumentException("cars-array-missing")
        require(array.length() in 2..12) { "vehicle-count-out-of-range" }
        val cars = linkedMapOf<String, Car>()
        val occupied = mutableSetOf<Pair<Int, Int>>()
        for (index in 0 until array.length()) {
            val item = array.optJSONObject(index) ?: throw IllegalArgumentException("invalid-vehicle-entry")
            val car = Car(
                item.optString("id"),
                item.optString("orientation"),
                item.optInt("row", -1),
                item.optInt("col", -1),
                item.optInt("length", -1)
            )
            require(car.id.matches(Regex("[A-Z0-9]{1,3}")) && !cars.containsKey(car.id)) { "invalid-or-duplicate-vehicle-id" }
            require(car.orientation == "H" || car.orientation == "V") { "invalid-vehicle-orientation" }
            require(car.length == 2 || car.length == 3) { "invalid-vehicle-length" }
            require(car.row >= 0 && car.col >= 0) { "negative-vehicle-position" }
            val cells = car.cells()
            require(cells.all { (row, col) -> row in 0 until SIZE && col in 0 until SIZE }) { "vehicle-outside-board" }
            require(cells.none { it in occupied }) { "vehicles-overlap" }
            occupied.addAll(cells)
            cars[car.id] = car
        }
        val target = cars["X"]
        require(target != null && target.orientation == "H" && target.row == 2) { "target-car-X-missing-or-invalid" }
        return cars
    }

    private fun failure(reason: String) = JSONObject()
        .put("valid", false)
        .put("status", "rejected")
        .put("reason", reason)
}
