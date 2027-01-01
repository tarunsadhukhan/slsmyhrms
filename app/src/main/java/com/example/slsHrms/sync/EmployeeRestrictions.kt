package com.example.slsHrms.sync

import android.content.Context
import android.util.Log
import com.example.slsHrms.api.ActiveLeave
import com.example.slsHrms.api.ActiveRestriction
import com.example.slsHrms.api.RestrictionInfo
import com.example.slsHrms.api.RetrofitClient
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.RestrictionEntity
import kotlin.concurrent.thread

/**
 * Who is blacklisted / suspended / on leave in a branch, held on the device so
 * the attendance screens can say so with no network. The server checks again whenever attendance is
 * saved, so an out-of-date copy delays the message but never lets a punch through.
 */
object EmployeeRestrictions {

    private const val TAG = "RESTRICTIONS"

    // Leave shares the table but is not a restriction: paid leave still allows OT.
    internal const val LEAVE_PAID = "LEAVE_PAID"
    internal const val LEAVE_UNPAID = "LEAVE_UNPAID"
    private val LEAVE_TYPES = setOf(LEAVE_PAID, LEAVE_UNPAID)

    private class Loaded(val branchId: Int, val byCode: Map<String, List<RestrictionEntity>>)

    @Volatile private var loaded: Loaded? = null

    fun invalidate() {
        loaded = null
    }

    /** What blocks [empCode] on [date] (yyyy-MM-dd), or null. Hits Room — off the UI thread. */
    fun find(context: Context, branchId: Int, empCode: String, date: String): RestrictionInfo? =
        pick(rowsFor(context, branchId, empCode), date)

    /** Leave of [empCode] on [date]: "Y" paid, "N" unpaid, null none known. Off the UI thread. */
    fun leavePayable(context: Context, branchId: Int, empCode: String, date: String): String? =
        pickLeave(rowsFor(context, branchId, empCode), date)

    private fun rowsFor(context: Context, branchId: Int, empCode: String): List<RestrictionEntity> {
        val current = loaded?.takeIf { it.branchId == branchId } ?: runCatching {
            index(branchId, HrmsDatabase.get(context).restrictions().forBranch(branchId))
        }.getOrElse {
            Log.w(TAG, "local list unavailable", it)
            return emptyList()
        }.also { loaded = it }
        return current.byCode[key(empCode)].orEmpty()
    }

    /** Dates are ISO, so text order is date order. Both ends are inclusive. */
    internal fun pick(rows: List<RestrictionEntity>, date: String): RestrictionInfo? = rows
        .filter { it.type !in LEAVE_TYPES && it.covers(date) }
        .minByOrNull { it.type }          // BLACKLIST before SUSPENSION
        ?.let { RestrictionInfo(it.type, it.fromDate, it.toDate, it.message) }

    internal fun pickLeave(rows: List<RestrictionEntity>, date: String): String? = rows
        .firstOrNull { it.type in LEAVE_TYPES && it.covers(date) }
        ?.let { if (it.type == LEAVE_PAID) "Y" else "N" }

    private fun RestrictionEntity.covers(date: String) =
        (fromDate == null || fromDate <= date) && (toDate == null || toDate >= date)

    /** Download and replace the branch's list. Blocking. False when the server could not answer. */
    fun pull(context: Context, branchId: Int): Boolean = try {
        val body = RetrofitClient.getApiService(context).getActiveRestrictions(branchId).execute().body()
        if (body?.status == "success") {
            val rows = body.restrictions.orEmpty().mapNotNull { it.toEntity(branchId) } +
                body.leaves.orEmpty().mapNotNull { it.toEntity(branchId) }
            HrmsDatabase.get(context).restrictions().replaceAll(rows)
            loaded = index(branchId, rows)
            true
        } else false
    } catch (e: Exception) {
        Log.w(TAG, "pull failed: ${e.message}")
        false
    }

    /** Fire-and-forget refresh, for when an attendance screen opens. */
    fun refresh(context: Context, branchId: Int) {
        val app = context.applicationContext
        if (branchId > 0 && Connectivity.isOnline(app)) thread { pull(app, branchId) }
    }

    private fun key(code: String) = code.trim().uppercase()

    private fun index(branchId: Int, rows: List<RestrictionEntity>) =
        Loaded(branchId, rows.groupBy { key(it.empCode) })

    private fun ActiveRestriction.toEntity(branchId: Int): RestrictionEntity? {
        if (empCode.isNullOrBlank() || type == null) return null
        return RestrictionEntity(0, branchId, empCode, type, fromDate, toDate, message.orEmpty())
    }

    private fun ActiveLeave.toEntity(branchId: Int): RestrictionEntity? {
        // A leave without dates must not turn into "on leave for ever".
        if (empCode.isNullOrBlank() || fromDate == null || toDate == null) return null
        val type = if (payable?.trim().equals("Y", ignoreCase = true)) LEAVE_PAID else LEAVE_UNPAID
        return RestrictionEntity(0, branchId, empCode, type, fromDate, toDate, "")
    }
}
