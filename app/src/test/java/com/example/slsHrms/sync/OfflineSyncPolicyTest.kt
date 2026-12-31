package com.example.slsHrms.sync

import com.example.slsHrms.face.FaceEngine
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * The decisions that would silently corrupt data if they drifted: which writes
 * may be queued, how retries back off, and that two embeddings are compared on
 * the same scale.
 *
 * ponytail: one file, plain JUnit, no Robolectric — everything here is pure.
 * Run with: ./gradlew :app:testDebugUnitTest
 */
class OfflineSyncPolicyTest {

    // ── Queueing allowlist ──────────────────────────────────────────────────

    @Test
    fun `only attendance and face enrolment are queueable`() {
        assertTrue(SyncEngine.isQueueable("/mark-attendance"))
        assertTrue(SyncEngine.isQueueable("mark-attendance"))
        assertTrue(SyncEngine.isQueueable("/onboarding/register-face"))
    }

    @Test
    fun `production entries are online-only and never queue`() {
        // These depend on live stock balances and running order. A queued entry
        // that looks saved but reconciles wrong later is worse than a visible
        // failure, so they must fail offline exactly as they always did.
        assertFalse(SyncEngine.isQueueable("/doff/winding-entry"))
        assertFalse(SyncEngine.isQueueable("/doff/winding-entry-2"))
        assertFalse(SyncEngine.isQueueable("/doff-transactions"))
        assertFalse(SyncEngine.isQueueable("/drawing/entry"))
        assertFalse(SyncEngine.isQueueable("/leave-transactions"))
        assertFalse(SyncEngine.isQueueable("/weight-transactions"))
        assertFalse(SyncEngine.isQueueable("/spreader/prod-entry"))
        assertFalse(SyncEngine.isQueueable("/balesproduction/roll-stock"))
        assertFalse(SyncEngine.isQueueable("/assorting/entry"))
        assertFalse(SyncEngine.isQueueable("/jute-received/entry"))
        assertFalse(SyncEngine.isQueueable("/otherentries/entry"))
    }

    @Test
    fun `auth and server-side face matching are never queued`() {
        // Queueing a login would fake a successful sign-in.
        assertFalse(SyncEngine.isQueueable("/login"))
        // /attendance and /check-face need the server to identify the person.
        assertFalse(SyncEngine.isQueueable("/attendance"))
        assertFalse(SyncEngine.isQueueable("/check-face"))
        // Master data edits must show their error, not disappear into a queue.
        assertFalse(SyncEngine.isQueueable("/departments"))
        assertFalse(SyncEngine.isQueueable("/register"))
        // Not a prefix match: a longer path must not inherit the allowlist.
        assertFalse(SyncEngine.isQueueable("/mark-attendance/bulk"))
        assertFalse(SyncEngine.isQueueable("/onboarding/register-face/bulk"))
    }

    @Test
    fun `nothing queueable is order-sensitive`() {
        // Punches and enrolments are independent, so one failure must not hold
        // the rest of the shift back.
        assertFalse(SyncEngine.isStrictOrder("/mark-attendance"))
        assertFalse(SyncEngine.isStrictOrder("/onboarding/register-face"))
    }

    // ── Offline reads ───────────────────────────────────────────────────────

    @Test
    fun `only attendance and onboarding reads fall back to cache`() {
        // Needed to open the two offline screens at all.
        assertTrue(SyncEngine.isOfflineRead("/masters/get_company"))
        assertTrue(SyncEngine.isOfflineRead("/masters/get_branch"))
        assertTrue(SyncEngine.isOfflineRead("/menu-permissions"))
        assertTrue(SyncEngine.isOfflineRead("/departments"))
        assertTrue(SyncEngine.isOfflineRead("/designations"))
        assertTrue(SyncEngine.isOfflineRead("/shifts"))
        assertTrue(SyncEngine.isOfflineRead("/machines"))
        // Templated lookups behind the ✓ button and the onboarding search.
        assertTrue(SyncEngine.isOfflineRead("/employee/E1234"))
        assertTrue(SyncEngine.isOfflineRead("/onboarding/employee/E1234"))
    }

    @Test
    fun `production and report reads are not cache-served offline`() {
        // A production screen that fills with stale masters and then refuses to
        // save is worse than one that plainly fails to load.
        assertFalse(SyncEngine.isOfflineRead("/doff/qualities"))
        assertFalse(SyncEngine.isOfflineRead("/spreader/machines"))
        assertFalse(SyncEngine.isOfflineRead("/balesproduction/stock"))
        assertFalse(SyncEngine.isOfflineRead("/drawing/opening-meter"))
        assertFalse(SyncEngine.isOfflineRead("/attendance-report"))
        assertFalse(SyncEngine.isOfflineRead("/dashboard-stats"))
        // "employees" is allowed but must not open up "employees/search".
        assertTrue(SyncEngine.isOfflineRead("/employees"))
        assertFalse(SyncEngine.isOfflineRead("/employees/search"))
    }

    @Test
    fun `designations cache miss falls back to the branch-wide url`() {
        // The warm worker caches designations per branch only; screens re-ask
        // per sub-department, which is a different OkHttp cache key. Offline,
        // that miss must fall back to the warmed branch-wide superset instead
        // of showing "Failed to load designations".
        val perDept = "http://x/designations?branch_id=5&sub_dept_id=12".toHttpUrl()
        assertEquals(
            "http://x/designations?branch_id=5",
            SyncEngine.broaderCachedUrl(perDept).toString()
        )
        // Branch-wide already: nothing broader, no infinite retry.
        assertNull(SyncEngine.broaderCachedUrl("http://x/designations?branch_id=5".toHttpUrl()))
        // Only designations widen — other endpoints keep failing visibly.
        assertNull(SyncEngine.broaderCachedUrl("http://x/departments?co_id=1&sub_dept_id=2".toHttpUrl()))
    }

    @Test
    fun `entity type is stable and filename-safe`() {
        // These strings are stored on every outbox row and are what the Sync
        // Center and the per-screen banner count match on — changing one
        // silently orphans the rows already queued on a device.
        assertEquals("mark_attendance", SyncEngine.entityType("/mark-attendance"))
        assertEquals(
            "onboarding_register_face",
            SyncEngine.entityType("/onboarding/register-face")
        )
    }

    // ── Last-entry pre-fill ─────────────────────────────────────────────────

    @Test
    fun `machine id csv round-trips`() {
        // The last_entry row stores machine ids as CSV; a corrupt value must
        // come back as "no machines", never crash the offline lookup.
        assertEquals("", com.example.slsHrms.local.LastEntryStore.csv(null))
        assertEquals("3,17,42", com.example.slsHrms.local.LastEntryStore.csv(listOf(3, 17, 42)))
        assertEquals(listOf(3, 17, 42), com.example.slsHrms.local.LastEntryStore.ids("3,17,42"))
        assertTrue(com.example.slsHrms.local.LastEntryStore.ids(null).isEmpty())
        assertTrue(com.example.slsHrms.local.LastEntryStore.ids("").isEmpty())
        assertEquals(listOf(5), com.example.slsHrms.local.LastEntryStore.ids(" 5 ,junk"))
    }

    // ── Backoff ─────────────────────────────────────────────────────────────

    @Test
    fun `backoff climbs and then caps`() {
        assertEquals(30_000L, SyncEngine.backoffMs(1))
        assertEquals(60_000L, SyncEngine.backoffMs(2))
        assertEquals(300_000L, SyncEngine.backoffMs(3))
        assertEquals(900_000L, SyncEngine.backoffMs(4))
        assertEquals(3_600_000L, SyncEngine.backoffMs(5))
        assertEquals(21_600_000L, SyncEngine.backoffMs(6))
        // Past the ladder it must cap, not index out of bounds or reset to 30s.
        assertEquals(21_600_000L, SyncEngine.backoffMs(7))
        assertEquals(21_600_000L, SyncEngine.backoffMs(SyncEngine.MAX_ATTEMPTS))
        // Defensive: a zero/negative attempt count must not crash the worker.
        assertEquals(30_000L, SyncEngine.backoffMs(0))
        assertEquals(30_000L, SyncEngine.backoffMs(-3))
    }

    @Test
    fun `backoff is monotonic across every attempt`() {
        var previous = 0L
        for (attempt in 1..SyncEngine.MAX_ATTEMPTS) {
            val current = SyncEngine.backoffMs(attempt)
            assertTrue("attempt $attempt went backwards", current >= previous)
            previous = current
        }
    }

    // ── Version comparison ──────────────────────────────────────────────────

    @Test
    fun `version compare is numeric, not lexicographic`() {
        // The auto-increment build names reach 1.10 quickly; a string compare
        // would call 1.9 newer and hide the "update me" warning forever.
        assertTrue(SyncEngine.compareVersions("1.9", "1.12") < 0)
        assertTrue(SyncEngine.compareVersions("1.12", "1.9") > 0)
        assertEquals(0, SyncEngine.compareVersions("1.4", "1.4"))
        assertEquals(0, SyncEngine.compareVersions("1.4.0", "1.4"))
        assertTrue(SyncEngine.compareVersions("2.0", "1.99") > 0)
        // Junk must not throw — a bad config value should never crash startup.
        assertEquals(0, SyncEngine.compareVersions("", ""))
        assertTrue(SyncEngine.compareVersions("1.0", "1.0-beta") <= 0)
    }

    // ── Embedding maths ─────────────────────────────────────────────────────

    @Test
    fun `l2 normalise makes vectors unit length`() {
        val v = FaceEngine.l2Normalise(floatArrayOf(3f, 4f))
        assertEquals(0.6f, v[0], 1e-6f)
        assertEquals(0.8f, v[1], 1e-6f)
        // A zero vector must come back unchanged rather than NaN — a black frame
        // would otherwise poison every comparison with NaN.
        val zero = FaceEngine.l2Normalise(floatArrayOf(0f, 0f))
        assertTrue(zero.all { it == 0f })
    }

    @Test
    fun `cosine of normalised vectors is the dot product`() {
        val a = FaceEngine.l2Normalise(floatArrayOf(1f, 2f, 3f))
        val same = FaceEngine.l2Normalise(floatArrayOf(1f, 2f, 3f))
        val opposite = FaceEngine.l2Normalise(floatArrayOf(-1f, -2f, -3f))
        assertEquals(1f, FaceEngine.cosine(a, same), 1e-5f)
        assertEquals(-1f, FaceEngine.cosine(a, opposite), 1e-5f)
        assertTrue(abs(FaceEngine.cosine(a, same)) <= 1.0001f)
    }

    @Test
    fun `cosine reads the gallery at the right offset`() {
        // The gallery is one flat array; reading at the wrong stride would match
        // a probe against a mixture of two people.
        val probe = FaceEngine.l2Normalise(floatArrayOf(0f, 1f, 0f))
        val gallery = floatArrayOf(
            1f, 0f, 0f,   // face 0 — orthogonal
            0f, 1f, 0f    // face 1 — identical
        )
        assertEquals(0f, FaceEngine.cosine(probe, gallery, 0, 3), 1e-6f)
        assertEquals(1f, FaceEngine.cosine(probe, gallery, 3, 3), 1e-6f)
    }
}
