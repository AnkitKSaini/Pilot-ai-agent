package ai.gamepilot.companion

/**
 * Pure decision gate for interruption recovery. It never performs actions;
 * it only decides whether a fresh observation is sufficiently complete.
 */
object RecoverySafetyGate {
    enum class Decision { REJECT, REVALIDATED }

    fun evaluate(
        gamePhase: String,
        confidence: Double,
        hasBoardState: Boolean,
        hasSwipe: Boolean,
        hasNextExpectedMove: Boolean,
        isAdScreen: Boolean
    ): Decision {
        val verified = gamePhase == "gameplay" &&
            confidence.isFinite() &&
            confidence >= 0.78 &&
            hasBoardState &&
            hasSwipe &&
            hasNextExpectedMove &&
            !isAdScreen
        return if (verified) Decision.REVALIDATED else Decision.REJECT
    }
}
