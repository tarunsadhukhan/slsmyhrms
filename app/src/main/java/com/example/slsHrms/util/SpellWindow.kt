package com.example.slsHrms.util

import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Time-window rule for face attendance: the punch must happen inside the
 * selected spell's hours on the selected date. An overnight spell
 * (e.g. C 22:00→06:00) ends the next calendar day, so its window is
 * date@start .. date+1@end — which also pins the record to the shift's
 * START date, the convention the backend uses for overnight rows.
 */
object SpellWindow {

    /** "6:00:00" / "06:00" / "22:00:00" → minutes since midnight; null if unparsable. */
    fun minutes(t: String?): Int? {
        val p = t?.trim()?.split(":") ?: return null
        val h = p.getOrNull(0)?.toIntOrNull() ?: return null
        val m = p.getOrNull(1)?.toIntOrNull() ?: 0
        return h * 60 + m
    }

    fun isOvernight(start: String?, end: String?, flag: Boolean): Boolean {
        val s = minutes(start) ?: return flag
        val e = minutes(end) ?: return flag
        // ponytail: end <= start is overnight even if the master flag is 0 —
        // covers a backend that has not been redeployed with is_overnight yet.
        return flag || e <= s
    }

    /**
     * @param date      selected attendance date, yyyy-MM-dd (local)
     * @param overnight spell_mst.is_overnight == 1
     * @param now       device clock, epoch millis
     * @return true when [now] is inside the spell window, or the spell has no timings.
     */
    fun isWithin(date: String, start: String?, end: String?, overnight: Boolean, now: Long): Boolean {
        val s = minutes(start) ?: return true
        val e = minutes(end) ?: return true
        val midnight = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date)?.time ?: return true
        val endMin = if (isOvernight(start, end, overnight)) e + 24 * 60 else e
        return now in (midnight + s * 60_000L)..(midnight + endMin * 60_000L)
    }

    /** Is [minuteOfDay] inside the spell? Start inclusive, end exclusive: 14:00 is B, not A. */
    fun covers(start: String?, end: String?, overnight: Boolean, minuteOfDay: Int): Boolean {
        val s = minutes(start) ?: return false
        val e = minutes(end) ?: return false
        return if (isOvernight(start, end, overnight)) minuteOfDay >= s || minuteOfDay < e
        else minuteOfDay in s until e
    }

    /**
     * Days to add to today for the spell's attendance date. An overnight spell (C)
     * that has not started yet today is the one that began yesterday: -1. Else 0.
     */
    fun dayOffset(start: String?, end: String?, overnight: Boolean, minuteOfDay: Int): Int =
        if (isOvernight(start, end, overnight) && minuteOfDay < (minutes(start) ?: 0)) -1 else 0

    /** "06:00 to 14:00" / "22:00 to 06:00 (next day)" for the error message. */
    fun label(start: String?, end: String?, overnight: Boolean): String {
        fun hhmm(m: Int?) = if (m == null) "?" else String.format(Locale.US, "%02d:%02d", m / 60, m % 60)
        val tail = if (isOvernight(start, end, overnight)) " (next day)" else ""
        return "${hhmm(minutes(start))} to ${hhmm(minutes(end))}$tail"
    }
}
