package ai.gamepilot.companion

/**
 * Pure Kotlin, offline Word Search core shared by production solver and JVM regression tests.
 * Coordinates are zero-based internally; UI/debug output can convert to one-based.
 */
object WordSearchCore {
    data class CellPosition(val row: Int, val column: Int)

    private class TrieNode {
        val children = mutableMapOf<Char, TrieNode>()
        val terminal = mutableSetOf<String>()
    }

    private val directions = listOf(
        -1 to -1, -1 to 0, -1 to 1,
        0 to -1,            0 to 1,
        1 to -1,  1 to 0,   1 to 1
    )

    fun search(grid: List<String>, targetWords: Collection<String>): Map<String, List<List<CellPosition>>> {
        if (grid.isEmpty()) return emptyMap()
        val columns = grid.first().length
        if (columns == 0 || grid.any { it.length != columns }) return emptyMap()
        val rows = grid.size
        if (rows !in 4..10 || columns !in 4..10) return emptyMap()

        val root = TrieNode()
        targetWords.map { it.trim().uppercase() }
            .filter { it.length in 2..20 && it.all { ch -> ch in 'A'..'Z' } }
            .distinct()
            .forEach { word ->
                var node = root
                word.forEach { ch -> node = node.children.getOrPut(ch) { TrieNode() } }
                node.terminal.add(word)
            }

        val found = mutableMapOf<String, MutableList<List<CellPosition>>>()
        for (r0 in 0 until rows) for (c0 in 0 until columns) {
            for ((dr, dc) in directions) {
                var r = r0
                var c = c0
                var node = root
                val path = ArrayList<CellPosition>()
                while (r in 0 until rows && c in 0 until columns) {
                    node = node.children[grid[r][c]] ?: break
                    path.add(CellPosition(r, c))
                    node.terminal.forEach { word -> found.getOrPut(word) { mutableListOf() }.add(path.toList()) }
                    r += dr
                    c += dc
                }
            }
        }
        return found.mapValues { it.value.toList() }
    }

    /** Validates exact word, straight direction, bounds, and every path letter. */
    fun validate(grid: List<String>, word: String, path: List<CellPosition>): Boolean {
        val target = word.trim().uppercase()
        if (grid.isEmpty() || target.length !in 2..20 || path.size != target.length) return false
        val columns = grid.first().length
        if (columns == 0 || grid.any { it.length != columns }) return false
        if (path.any { it.row !in grid.indices || it.column !in 0 until columns }) return false
        val dr = path[1].row - path[0].row
        val dc = path[1].column - path[0].column
        if (dr !in -1..1 || dc !in -1..1 || (dr == 0 && dc == 0)) return false
        return path.indices.all { index ->
            val expected = CellPosition(path[0].row + dr * index, path[0].column + dc * index)
            path[index] == expected && grid[path[index].row][path[index].column] == target[index]
        }
    }
}
