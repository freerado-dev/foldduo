package com.duoopen.fold

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClosingTest {
    private fun ms(v: Long) = v * 1_000_000L

    @Test
    fun `a close is noticed even when the opening's last reading fell short of flat`() {
        val d = TurnDetector()
        listOf(90f, 101f, 112f, 134f, 156f, 168f).forEach(d::add)
        assertEquals(1, d.direction)
        d.add(157f)
        assertEquals(-1, d.direction)
    }

    @Test
    fun `sensors disagreeing by two degrees are not a turn`() {
        val d = TurnDetector()
        listOf(150f, 160f, 158f, 166f, 164f, 175f, 173f).forEach(d::add)
        assertEquals(1, d.direction)
    }

    @Test
    fun `slow one degree readings still turn`() {
        val d = TurnDetector()
        d.add(170f); d.add(180f)
        for (a in 179 downTo 176) d.add(a.toFloat())
        assertEquals(-1, d.direction)
    }

    @Test
    fun `closing frost is ahead of the hand and never goes back`() {
        assertEquals(0f, closingFrost(178f), 0f)
        assertTrue(closingFrost(165f) > 0.3f)
        assertEquals(1f, closingFrost(90f), 0f)
        for (a in 172 downTo 20) assertTrue(closingFrost(a - 1f) >= closingFrost(a.toFloat()))
    }

    @Test
    fun `the first reading of a close already moves the estimate`() {
        val t = HingeTracker()
        t.add(155f, ms(0), HingeTracker.SOURCE_FOLDING)
        t.add(166f, ms(200), HingeTracker.SOURCE_FOLDING)
        t.add(155f, ms(9_000), HingeTracker.SOURCE_FOLDING)
        assertEquals(-1, t.heading)
        val e = t.estimate(ms(9_080))
        assertTrue("glides at once: $e", e < 151f && e > 143f)
    }

    @Test
    fun `also when the feed was restarted in between`() {
        val t = HingeTracker()
        t.add(166f, ms(200), HingeTracker.SOURCE_FOLDING)
        t.reset(166f, ms(9_010))
        t.add(155f, ms(9_000), HingeTracker.SOURCE_FOLDING)
        assertTrue(t.estimate(ms(9_080)) < 151f)
    }
}
