package com.example.slsHrms.sync

import com.example.slsHrms.local.RestrictionEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EmployeeRestrictionsTest {

    private fun row(type: String, from: String?, to: String?) =
        RestrictionEntity(0, 5, "E1", type, from, to, "msg")

    @Test fun `both end dates are blocked and the days around them are not`() {
        val rows = listOf(row("SUSPENSION", "2026-12-30", "2027-01-02"))
        assertNull(EmployeeRestrictions.pick(rows, "2026-12-29"))
        assertEquals("SUSPENSION", EmployeeRestrictions.pick(rows, "2026-12-30")?.type)
        assertEquals("SUSPENSION", EmployeeRestrictions.pick(rows, "2027-01-02")?.type)
        assertNull(EmployeeRestrictions.pick(rows, "2027-01-03"))
    }

    @Test fun `missing dates mean no limit`() {
        assertEquals("BLACKLIST", EmployeeRestrictions.pick(listOf(row("BLACKLIST", null, null)), "2020-01-01")?.type)
        assertEquals("BLACKLIST", EmployeeRestrictions.pick(listOf(row("BLACKLIST", "2026-01-01", null)), "2030-01-01")?.type)
    }

    @Test fun `blacklist is reported ahead of suspension`() {
        val rows = listOf(row("SUSPENSION", "2026-01-01", "2026-12-31"), row("BLACKLIST", "2026-01-01", null))
        assertEquals("Blacklisted", EmployeeRestrictions.pick(rows, "2026-06-01")?.title)
    }

    @Test fun `leave is reported as payable or not, only on its dates`() {
        val rows = listOf(row("LEAVE_PAID", "2027-01-01", "2027-01-02"), row("LEAVE_UNPAID", "2027-01-05", "2027-01-05"))
        assertEquals(listOf("Y", "Y", null, null, "N", null),
            (1..6).map { EmployeeRestrictions.pickLeave(rows, "2027-01-0$it") })
    }

    @Test fun `leave is never mistaken for a blacklist or suspension`() {
        val rows = listOf(row("LEAVE_UNPAID", "2027-01-01", "2027-01-31"), row("SUSPENSION", "2027-01-10", "2027-01-31"))
        assertNull(EmployeeRestrictions.pick(rows, "2027-01-05"))
        assertEquals("SUSPENSION", EmployeeRestrictions.pick(rows, "2027-01-10")?.type)
        assertNull(EmployeeRestrictions.pickLeave(listOf(row("SUSPENSION", null, null)), "2027-01-10"))
    }

    @Test fun `nobody listed means not blocked`() {
        assertNull(EmployeeRestrictions.pick(emptyList(), "2026-06-01"))
    }
}
