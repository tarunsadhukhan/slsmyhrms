package com.example.slsHrms.face

import android.content.Context
import android.util.Log
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.sync.SyncEngine
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The branch's enrolled faces, held flat in RAM for the scan.
 *
 * 3,000 employees x 3 faces x 192 floats x 4 bytes is under 7 MB, so one
 * contiguous FloatArray is both the simplest and the fastest thing that works —
 * a full scan is a few thousand dot products, single-digit milliseconds.
 */
object FaceGallery {

    private const val TAG = "FACE_GALLERY"

    /** Defaults; the server can retune them without an APK rebuild. */
    const val DEFAULT_ACCEPT = 0.62f
    const val DEFAULT_REVIEW = 0.55f
    const val DEFAULT_MARGIN = 0.05f

    enum class Verdict { ACCEPT, REVIEW, REJECT }

    data class Match(
        val verdict: Verdict,
        val ebId: Int,
        val empCode: String,
        val empName: String,
        val similarity: Float,
        val runnerUp: Float
    ) {
        /** Confidence as a percentage, for daily_attendance.match_confidence. */
        val confidencePct: Double get() = (similarity * 100).toDouble()
    }

    private class Loaded(
        val branchId: Int,
        val dim: Int,
        val vectors: FloatArray,
        val ebIds: IntArray,
        val codes: Array<String>,
        val names: Array<String>
    ) {
        val size get() = ebIds.size
    }

    @Volatile private var loaded: Loaded? = null

    /** Drop the in-memory copy; the next match reloads it from the DB. */
    fun invalidate() {
        loaded = null
    }

    fun countFor(context: Context, branchId: Int): Int =
        runCatching { HrmsDatabase.get(context).faces().countForBranch(branchId) }.getOrDefault(0)

    /** Enrolment-photo thumbnail (JPEG bytes) for an employee code, or null. Hits Room — off the UI thread. */
    fun thumbFor(context: Context, branchId: Int, empCode: String): ByteArray? =
        runCatching { HrmsDatabase.get(context).faces().thumbFor(branchId, empCode.trim()) }.getOrNull()

    /** True once the branch has a gallery to match against. */
    fun isReady(context: Context, branchId: Int): Boolean = countFor(context, branchId) > 0

    /**
     * Offline directory lookup: eb_id + name for an employee code.
     * Only covers employees with an enrolled face, which is why a miss is not
     * treated as "no such employee" — the server has the last word at sync time.
     */
    fun lookupByCode(context: Context, branchId: Int, empCode: String): Pair<Int, String>? {
        val gallery = ensureLoaded(context, branchId) ?: return null
        val wanted = empCode.trim()
        for (i in 0 until gallery.size) {
            if (gallery.codes[i].equals(wanted, ignoreCase = true)) {
                return gallery.ebIds[i] to gallery.names[i]
            }
        }
        return null
    }

    @Synchronized
    private fun ensureLoaded(context: Context, branchId: Int): Loaded? {
        loaded?.let { if (it.branchId == branchId) return it }

        val rows = runCatching {
            HrmsDatabase.get(context).faces().forBranch(branchId)
        }.getOrDefault(emptyList())
        if (rows.isEmpty()) {
            loaded = null
            return null
        }

        val dim = rows[0].vector.size / 4
        val flat = FloatArray(rows.size * dim)
        val ebIds = IntArray(rows.size)
        val codes = Array(rows.size) { "" }
        val names = Array(rows.size) { "" }

        var kept = 0
        for (row in rows) {
            if (row.vector.size / 4 != dim) continue   // model mixed with an older one
            val buffer = ByteBuffer.wrap(row.vector).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until dim) flat[kept * dim + i] = buffer.float
            ebIds[kept] = row.ebId
            codes[kept] = row.empCode
            names[kept] = row.empName
            kept++
        }

        val result = Loaded(
            branchId, dim,
            flat.copyOf(kept * dim), ebIds.copyOf(kept),
            Array(kept) { codes[it] }, Array(kept) { names[it] }
        )
        Log.i(TAG, "gallery loaded: ${result.size} faces, dim=$dim, branch=$branchId")
        loaded = result
        return result
    }

    /** The accept threshold the server pushed (sync_client_config), or the built-in default. */
    fun serverAcceptThreshold(context: Context): Float =
        SyncEngine.config(context, "face_accept_threshold", DEFAULT_ACCEPT)

    /**
     * Scan the branch gallery for [probe].
     *
     * ACCEPT needs both a high enough score AND a clear gap to the runner-up —
     * the margin rule is what keeps look-alike pairs from being confused.
     */
    fun match(context: Context, branchId: Int, probe: FloatArray): Match? {
        val gallery = ensureLoaded(context, branchId) ?: return null
        if (probe.size != gallery.dim) {
            Log.w(TAG, "probe dim ${probe.size} != gallery dim ${gallery.dim}")
            return null
        }

        var best = -2f
        var bestIdx = -1
        var second = -2f
        var offset = 0
        for (i in 0 until gallery.size) {
            val sim = FaceEngine.cosine(probe, gallery.vectors, offset, gallery.dim)
            if (sim > best) {
                // Only a *different* employee counts as the runner-up: an
                // employee's own second enrolled face must not eat the margin.
                if (bestIdx >= 0 && gallery.ebIds[bestIdx] != gallery.ebIds[i]) second = best
                best = sim
                bestIdx = i
            } else if (sim > second && bestIdx >= 0 && gallery.ebIds[bestIdx] != gallery.ebIds[i]) {
                second = sim
            }
            offset += gallery.dim
        }
        if (bestIdx < 0) return null

        // Operator override from the ⚙ settings wins over the server-pushed value.
        val accept = FacePrefs.threshold(context) ?: serverAcceptThreshold(context)
        val review = minOf(SyncEngine.config(context, "face_review_threshold", DEFAULT_REVIEW), accept)
        val margin = SyncEngine.config(context, "face_margin_threshold", DEFAULT_MARGIN)
        val gap = best - (if (second < -1f) 0f else second)

        val verdict = when {
            best >= accept && gap >= margin -> Verdict.ACCEPT
            best >= review -> Verdict.REVIEW      // accept, but ask the operator to confirm
            else -> Verdict.REJECT
        }

        return Match(
            verdict = verdict,
            ebId = gallery.ebIds[bestIdx],
            empCode = gallery.codes[bestIdx],
            empName = gallery.names[bestIdx],
            similarity = best,
            runnerUp = if (second < -1f) 0f else second
        )
    }
}
