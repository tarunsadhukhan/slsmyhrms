package com.example.slsHrms

import com.example.slsHrms.api.RestrictionInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MatchedFaceAlertTest {
    private val who = "This face is already registered as Asha (T0050)."

    @Test fun `suspended person shows both dates`() {
        val (title, text) = matchedFaceAlert(who, RestrictionInfo("SUSPENSION", "2026-12-30", "2027-01-05",
            "This employee is under suspension from 30-12-2026 to 05-01-2027"))
        assertEquals("Under Suspension", title)
        assertTrue(text.startsWith("This employee is under suspension from 30-12-2026 to 05-01-2027.\n$who"))
    }

    @Test fun `blacklisted person is named as blacklisted`() =
        assertEquals("Blacklisted", matchedFaceAlert(who, RestrictionInfo("BLACKLIST", null, null, "x")).first)

    @Test fun `anyone else is only already registered`() =
        assertEquals("Already Registered", matchedFaceAlert(who, null).first)
}
