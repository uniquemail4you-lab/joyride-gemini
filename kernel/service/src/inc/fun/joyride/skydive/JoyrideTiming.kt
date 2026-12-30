package inc.`fun`.joyride.skydive

/** Shared timing constants matching Joyride's gesture, handshake, and overlay behavior. */
internal object JoyrideTiming {
    const val HOLD_LIMIT_MS = 10_000L
    const val HANDSHAKE_TIMEOUT_MS = 15_000L
    const val ANNOUNCEMENT_MS = 6_500L
    const val SCREEN_FRAME_INTERVAL_MS = 1_000L
    const val POST_ACTION_FRAME_DELAY_MS = 450L
    const val MAX_CAPTURE_LONG_EDGE = 768
}
