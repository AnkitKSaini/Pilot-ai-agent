package ai.gamepilot.companion

import org.junit.Assert.assertEquals
import org.junit.Test

class RecoverySafetyGateTest {
    private fun evaluate(
        phase: String = "gameplay",
        confidence: Double = 0.90,
        board: Boolean = true,
        swipe: Boolean = true,
        nextMove: Boolean = true,
        ad: Boolean = false
    ) = RecoverySafetyGate.evaluate(phase, confidence, board, swipe, nextMove, ad)

    @Test fun acceptsOnlyCompleteFreshGameplayObservation() {
        assertEquals(RecoverySafetyGate.Decision.REVALIDATED, evaluate())
    }

    @Test fun rejectsLowConfidenceObservation() {
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(confidence = 0.779))
    }

    @Test fun rejectsNonFiniteConfidence() {
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(confidence = Double.NaN))
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(confidence = Double.POSITIVE_INFINITY))
    }

    @Test fun rejectsMissingStructuredBoard() {
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(board = false))
    }

    @Test fun rejectsMissingSwipePlan() {
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(swipe = false))
    }

    @Test fun rejectsMissingExpectedMove() {
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(nextMove = false))
    }

    @Test fun rejectsAdsAndNonGameplayScreens() {
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(ad = true))
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(phase = "menu"))
        assertEquals(RecoverySafetyGate.Decision.REJECT, evaluate(phase = "loading"))
    }
}
