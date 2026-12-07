package com.bluetriangle.analytics.jank

import kotlin.math.max
import kotlin.math.min

/**
 * Scores a screen's frame health as a single **badness** number, 0 (smooth) to 100 (worst), from its
 * jank severity and its hangs.
 *
 * Mirrors iOS's `ResponsivenessGrade` - the ramps, weights and caps here must stay in step with it
 * or the same screen grades differently per platform.
 *
 * Pure Kotlin, no Android dependencies, so it stays unit-testable without Robolectric.
 */
internal object ResponsivenessGrade {

    /**
     * The screen's overall badness, 0 (best) to 100 (worst).
     *
     * Rounded the same way as iOS's `ResponsivenessGradeCalculator`: the fractional badness is
     * truncated, and any badness above 0 is reported as at least 1, so a screen with even one tiny
     * hitch never reads as a perfect 0. Either signal can reach 100 on its own.
     */
    fun grade(jankSeverity: Double, hangCount: Long, longestHangMs: Long): Int {
        val jank = jankScore(jankSeverity)
        val hang = hangScore(hangCount, longestHangMs)
        val badness = combine(jank, hang).coerceIn(0f, 100f)
        return if (badness > 0f) max(1, badness.toInt()) else 0
    }

    /**
     * Maps one raw measurement onto a 0-100 ramp with three linear segments, so that the interesting
     * range gets most of the resolution: `0..good` spends the first 30 points, `good..bad` the next
     * 40, and `bad..cap` the last 30. Anything past [cap] is a flat 100.
     */
    private fun severity(value: Float, good: Float, bad: Float, cap: Float): Float {
        if (value <= 0f) return 0f
        if (value <= good) return (value / good) * 30f
        if (value <= bad) {
            val t = (value - good) / (bad - good)
            return 30f + t * 40f
        }
        if (value <= cap) {
            val t = (value - bad) / (cap - bad)
            return 70f + t * 30f
        }
        return 100f
    }

    /**
     * Merges two badness scores so that two bad signals escalate past either one alone, without a
     * plain sum's runaway: the worse score sets the floor, and the better one adds a fraction of
     * itself scaled by how bad *both* already are. A mild secondary signal adds nearly its whole
     * self, a severe one adds little (it is already reflected in the floor).
     */
    private fun combine(a: Float, b: Float): Float {
        val worse = max(a, b)
        val better = min(a, b)
        val weight = 1f - (better / 100f)
        return min(worse + weight * better * (worse / 100f), 100f)
    }

    /**
     * Ramps [JankMetrics.jankSeverity] - the jank-duration histogram's weighted total, where
     * longer-hitch bins weigh more - on the 30 / 70 / 1000 curve, like iOS: severity up to 70 passes
     * through unchanged, and 70..1000 is compressed into the last 30 points.
     */
    private fun jankScore(jankSeverity: Double): Float =
        severity(jankSeverity.toFloat(), good = 30f, bad = 70f, cap = 1000f)

    /**
     * Worst-of the two hang signals, so a screen is graded on whichever is more damning: a handful
     * of hangs at all, or one very long one. They do not compound with each other - [combine] is
     * only used between jank and hangs.
     */
    private fun hangScore(hangCount: Long, longestHangMs: Long): Float {
        val countScore = severity(hangCount.toFloat(), good = 2f, bad = 5f, cap = 100f)
        val durationScore =
            severity(longestHangMs.toFloat(), good = 1500f, bad = 2500f, cap = 100_000f)
        return max(countScore, durationScore) // severity() already tops out at 100
    }
}