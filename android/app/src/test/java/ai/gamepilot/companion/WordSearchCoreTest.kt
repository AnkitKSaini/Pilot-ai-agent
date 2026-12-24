package ai.gamepilot.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WordSearchCoreTest {
    private val grid = listOf(
        "WKLPSFH",
        "ISNWAFR",
        "REOAYNB",
        "ERABIFA",
        "DKEYYLR",
        "ANCHORR",
        "REMMAHE",
        "KNIFELL"
    )

    private val expected = mapOf(
        "ANCHOR" to ((5 to 0) to (5 to 5)),
        "BARREL" to ((2 to 6) to (7 to 6)),
        "HAMMER" to ((6 to 5) to (6 to 0)),
        "KEY" to ((4 to 1) to (4 to 3)),
        "KNIFE" to ((7 to 0) to (7 to 4)),
        "NAIL" to ((1 to 2) to (4 to 5)),
        "PAN" to ((0 to 3) to (2 to 5)),
        "SWORD" to ((0 to 4) to (4 to 0)),
        "WIRE" to ((0 to 0) to (3 to 0))
    )

    @Test fun level20FindsAllNineWordsAtExactCoordinates() {
        val words = expected.keys
        val found = WordSearchCore.search(grid, words)
        assertEquals(9, found.keys.size)
        expected.forEach { (word, endpoints) ->
            val paths = found[word].orEmpty()
            assertEquals("Expected exactly one path for $word", 1, paths.size)
            val path = paths.single()
            assertEquals(endpoints.first, path.first().row to path.first().column)
            assertEquals(endpoints.second, path.last().row to path.last().column)
            assertTrue("Path validation failed for $word", WordSearchCore.validate(grid, word, path))
        }
    }

    // Transcribed from android/app/src/test/resources/wordsearch/kickcash-reference.png.
    // This protects the 8x7 board/target list used in the uploaded Level 34 example.
    @Test fun kickCashLevel34ReferenceFindsAllNineTargets() {
        val kickCashGrid = listOf(
            "QRFCBCU",
            "BQAKCHE",
            "YLWILIL",
            "FTNTACO",
            "CTRTRKP",
            "FUVEVID",
            "FNBNADA",
            "EAGLETT"
        )
        val kickCashTargets = listOf(
            "CALF", "CHICK", "CUB", "EAGLET", "FAWN",
            "KID", "KITTEN", "LARVA", "TADPOLE"
        )

        val found = WordSearchCore.search(kickCashGrid, kickCashTargets)
        assertEquals("Reference board must contain all 9 target words", 9, found.keys.size)
        kickCashTargets.forEach { word ->
            val paths = found[word].orEmpty()
            assertEquals("Expected one exact path for $word", 1, paths.size)
            assertTrue(
                "Path validation failed for $word",
                WordSearchCore.validate(kickCashGrid, word, paths.single())
            )
        }
    }

    @Test fun rejectsNonRectangularOrOutOfRangeGrid() {
        assertTrue(WordSearchCore.search(listOf("ABCD", "ABC"), listOf("AB")).isEmpty())
        assertTrue(WordSearchCore.search(listOf("ABC"), listOf("AB")).isEmpty())
    }

    @Test fun rejectsInvalidOrNonStraightCandidatePath() {
        val wrongWord = listOf(
            WordSearchCore.CellPosition(5, 0),
            WordSearchCore.CellPosition(5, 1),
            WordSearchCore.CellPosition(5, 2),
            WordSearchCore.CellPosition(5, 3),
            WordSearchCore.CellPosition(5, 4),
            WordSearchCore.CellPosition(5, 5)
        )
        assertTrue(WordSearchCore.validate(grid, "ANCHOR", wrongWord))
        val broken = wrongWord.toMutableList().also { it[3] = WordSearchCore.CellPosition(4, 3) }
        assertTrue(!WordSearchCore.validate(grid, "ANCHOR", broken))
    }
}
