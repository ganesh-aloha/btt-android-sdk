package com.bluetriangle.analytics.jank

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the grading ramps, rounding and escalation so a change here has to be a deliberate one - the same
 * numbers live in iOS's `ResponsivenessGrade` and the two are only comparable while they agree.
 */
class ResponsivenessGradeTest {

    private fun grade(severity: Double = 0.0, hangs: Long = 0, longestHangMs: Long = 0) =
        ResponsivenessGrade.grade(severity, hangs, longestHangMs)

    @Test
    fun `a screen with no jank and no hangs grades 0`() {
        assertEquals(0, grade())
    }

    @Test
    fun `jank severity up to 70 passes through the ramp unchanged`() {
        assertEquals(6, grade(severity = 6.5))   // 6.5 truncates to 6
        assertEquals(30, grade(severity = 30.0)) // good
        assertEquals(70, grade(severity = 70.0)) // bad
    }

    @Test
    fun `jank severity past 70 is compressed into the last 30 points and reaches 100 at 1000`() {
        assertEquals(70, grade(severity = 90.0))    // 70 + 20/930 * 30 = 70.6
        assertEquals(100, grade(severity = 1_000.0))
        assertEquals(100, grade(severity = 5_000.0))
    }

    @Test
    fun `any badness above 0 grades at least 1`() {
        assertEquals(1, grade(severity = 0.25))
        assertEquals(1, grade(severity = 1.99))
    }

    @Test
    fun `hang count ramps 30 at good, 70 at bad, and 100 at the cap`() {
        assertEquals(30, grade(hangs = 2))    // good
        assertEquals(70, grade(hangs = 5))    // bad
        assertEquals(100, grade(hangs = 100)) // cap
        assertEquals(100, grade(hangs = 4_000))
    }

    @Test
    fun `hang count below good scales linearly into the first 30 points`() {
        assertEquals(15, grade(hangs = 1))
    }

    @Test
    fun `longest hang ramps 30 at 1500ms, 70 at 2500ms, and 100 at the cap`() {
        assertEquals(30, grade(longestHangMs = 1_500))
        assertEquals(70, grade(longestHangMs = 2_500))
        assertEquals(100, grade(longestHangMs = 100_000))
        assertEquals(100, grade(longestHangMs = 600_000))
    }

    @Test
    fun `the two hang signals do not compound - the worse one wins`() {
        val manyShort = grade(hangs = 5, longestHangMs = 800)      // count 70, duration ~16
        val oneLong = grade(hangs = 1, longestHangMs = 2_500)      // count 15, duration 70

        assertEquals(70, manyShort)
        assertEquals(70, oneLong)
        // both signals at once still scores the worse of the two, not their sum
        assertEquals(70, grade(hangs = 5, longestHangMs = 2_500))
    }

    @Test
    fun `jank and hangs together escalate past either one alone`() {
        val jankOnly = grade(severity = 40.0)
        val hangOnly = grade(hangs = 5)
        val both = grade(severity = 40.0, hangs = 5)

        assertEquals(40, jankOnly)
        assertEquals(70, hangOnly)
        // worse 70 + (1 - 40/100) * 40 * (70/100) = 70 + 16.8 = 86.8, truncated
        assertEquals(86, both)
        assertTrue(both > jankOnly && both > hangOnly)
    }

    @Test
    fun `a mild second signal adds nearly all of itself, a severe one adds little`() {
        // secondary 5 on top of 70: 70 + 0.95 * 5 * 0.7 = 73.3
        assertEquals(73, grade(severity = 5.0, hangs = 5))
        // secondary 70 on top of 70: 70 + 0.3 * 70 * 0.7 = 84.7, truncated
        assertEquals(84, grade(severity = 70.0, hangs = 5))
    }

    @Test
    fun `the worst case on both signals grades 100`() {
        assertEquals(100, grade(severity = 10_000.0, hangs = 10_000, longestHangMs = 600_000))
    }

    /**
     * Shared with iOS's `ResponsivenessGradeTests.swift` (SDK-432) - the same rows must pass on both
     * platforms, so the two formulas cannot drift apart again without a test failing.
     */
    @Test
    fun `shared cross-platform grade table matches iOS`() {
        data class Row(val severity: Double, val hangs: Long, val longestHangMs: Long, val expected: Int)

        val table = listOf(
            Row(0.0, 0, 0, 0),
            Row(0.25, 0, 0, 1),
            Row(30.0, 0, 0, 30),
            Row(50.0, 0, 0, 50),
            Row(100.0, 0, 0, 70),
            Row(200.0, 0, 0, 74),
            Row(1000.0, 0, 0, 100),
            Row(0.0, 3, 800, 43),
            Row(40.0, 3, 800, 53),
            Row(0.0, 10, 3000, 71),
            Row(1000.0, 100, 100_000, 100),
        )

        table.forEach { row ->
            assertEquals(
                "severity=${row.severity} hangs=${row.hangs} longestHangMs=${row.longestHangMs}",
                row.expected,
                grade(row.severity, row.hangs, row.longestHangMs)
            )
        }
    }

    @Test
    fun `grade reads the metrics snapshot's own jank and hang fields`() {
        val metrics = JankMetrics(
            totalFrames = 600,
            jankFrameCount = 12,
            totalJankDurationMs = 400,
            longestJankMs = 90,
            hangFrameCount = 5,
            totalHangDurationMs = 4_000,
            longestHangMs = 2_500,
            jankHistogram = "[{50, 8}, {150, 4}]",
            jankSeverity = 8.0
        )

        assertEquals(
            ResponsivenessGrade.grade(
                jankSeverity = 8.0,
                hangCount = 5,
                longestHangMs = 2_500
            ),
            metrics.responsivenessGrade
        )
    }
}
