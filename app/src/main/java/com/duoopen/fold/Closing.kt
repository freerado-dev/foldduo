package com.duoopen.fold

/**
 * Which way the hinge is going, from plain angles. Turns only after
 * [HYSTERESIS_DEG] against the current direction: Samsung's two hinge sensors
 * disagree by a degree or two, and that is not a change of mind.
 */
class TurnDetector {
    private var pivot = Float.NaN

    /** +1 opening, -1 closing, 0 unknown. */
    var direction = 0
        private set

    fun add(angle: Float) {
        if (!angle.isFinite()) return
        if (!pivot.isFinite()) pivot = angle
        when {
            angle <= pivot - HYSTERESIS_DEG -> { direction = -1; pivot = angle }
            angle >= pivot + HYSTERESIS_DEG -> { direction = 1; pivot = angle }
            direction > 0 -> pivot = maxOf(pivot, angle)
            direction < 0 -> pivot = minOf(pivot, angle)
        }
    }

    private companion object {
        const val HYSTERESIS_DEG = 4f
    }
}

/**
 * Share of the full frost (0..1) on the inner panel while the phone closes.
 *
 * Runs ahead of the hand on purpose: the first news of a close comes only
 * after the hinge has moved some 10°, and the panel goes dark at the end, so a
 * frost that merely kept pace would be seen for a fraction of the fold.
 */
fun closingFrost(hingeDegrees: Float): Float {
    if (!hingeDegrees.isFinite() || hingeDegrees >= CLOSING_REST_HINGE) return 0f
    val p = ((180f - hingeDegrees) / (180f - CLOSING_FULL_HINGE)).coerceIn(0f, 1f)
    return 1f - (1f - p) * (1f - p)
}

/** Reopened to here: the close was called off. */
const val CLOSING_REST_HINGE = 174f
private const val CLOSING_FULL_HINGE = 100f
