package com.example.slsHrms.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/** Face attendance must land inside the spell's hours on the selected date. */
class SpellWindowTest {

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int = 0): Long =
        Calendar.getInstance().apply { clear(); set(y, mo - 1, d, h, mi) }.timeInMillis

    @Test
    fun daySpell_insideHoursOnSameDate() {
        assertTrue(SpellWindow.isWithin("2026-08-28", "6:00:00", "14:00:00", false, at(2026, 8, 28, 9)))
        assertFalse(SpellWindow.isWithin("2026-08-28", "6:00:00", "14:00:00", false, at(2026, 8, 28, 15)))
        // Same clock time, but the picker is on yesterday → outside.
        assertFalse(SpellWindow.isWithin("2026-08-27", "6:00:00", "14:00:00", false, at(2026, 8, 28, 9)))
    }

    @Test
    fun overnightSpell_runsIntoNextMorning_datedByStartDay() {
        val c = arrayOf("22:00:00", "06:00:00")
        assertTrue(SpellWindow.isWithin("2026-08-28", c[0], c[1], true, at(2026, 8, 28, 23)))
        assertTrue(SpellWindow.isWithin("2026-08-28", c[0], c[1], true, at(2026, 8, 29, 2)))
        // 02:00 on the 29th belongs to the 28th's C spell, not the 29th's.
        assertFalse(SpellWindow.isWithin("2026-08-29", c[0], c[1], true, at(2026, 8, 29, 2)))
        assertFalse(SpellWindow.isWithin("2026-08-28", c[0], c[1], true, at(2026, 8, 29, 7)))
        // Flag missing (old backend): end < start still means overnight.
        assertTrue(SpellWindow.isWithin("2026-08-28", c[0], c[1], false, at(2026, 8, 29, 2)))
    }

    @Test
    fun defaultSpell_followsTheClock_boundariesGoToTheNextSpell() {
        val spells = listOf(Triple("A", "6:00:00", "14:00:00"), Triple("B", "14:00:00", "22:00:00"),
            Triple("C", "22:00:00", "6:00:00"))
        fun running(h: Int, m: Int = 0) = spells.filter {
            SpellWindow.covers(it.second, it.third, it.first == "C", h * 60 + m)
        }.map { it.first }
        assertEquals(listOf("C"), running(5, 59))
        assertEquals(listOf("A"), running(6))
        assertEquals(listOf("B"), running(14))
        assertEquals(listOf("C"), running(22))
        assertEquals(listOf("C"), running(0))
        assertFalse(SpellWindow.covers(null, null, false, 600))
    }

    @Test
    fun cSpell_isTodayBeforeMidnight_yesterdayAfter() {
        fun c(h: Int, m: Int = 0) = SpellWindow.dayOffset("22:00:00", "6:00:00", true, h * 60 + m)
        assertEquals(0, c(22))
        assertEquals(0, c(23, 59))
        assertEquals(-1, c(0, 1))
        assertEquals(-1, c(5, 59))
        assertEquals(0, SpellWindow.dayOffset("6:00:00", "14:00:00", false, 7 * 60))
    }

    @Test
    fun noTimings_neverBlocks_andLabelFormats() {
        assertTrue(SpellWindow.isWithin("2026-08-28", null, null, false, at(2026, 8, 28, 3)))
        assertEquals("06:00 to 14:00", SpellWindow.label("6:00:00", "14:00:00", false))
        assertEquals("22:00 to 06:00 (next day)", SpellWindow.label("22:00:00", "6:00:00", true))
    }
}
