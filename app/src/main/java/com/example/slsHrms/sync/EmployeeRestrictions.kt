package com.example.slsHrms.sync

import android.content.Context
import android.util.Log
import com.example.slsHrms.api.ActiveRestriction
import com.example.slsHrms.api.RestrictionInfo
import com.example.slsHrms.api.RetrofitClient
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.RestrictionEntity
import kotlin.concurrent.thread

/**
 * Who is blacklisted / suspended in a branch, held on the device so the camera
 * can say so with no network. The server checks again whenever attendance is
 * saved, so an out-of-date copy delays the message but never lets a punch through.
 */
object EmployeeRestrictions {

    private const val TAG = "RESTRICTIONS"

    private class Loaded(val branchId: Int, val byCode: Map<String, List<RestrictionEntity>>)

    @Volatile private var loaded: Loaded? = null

    fun invalidate() {
        loaded = null
    }

    /** What blocks [empCode] on [date] (yyyy-MM-dd), or null. Hits Room — off the UI thread. */
    fun find(context: Context, branchId: Int, empCode: String, date: String): RestrictionInfo? {
        val current = loaded?.takeIf { it.branchId == branchId } ?: runCatching {
            index(branchId, HrmsDatabase.get(context).restrictions().forBranch(branchId))
        }.getOrElse {
            Log.w(TAG, "local list unavailable", it)
            return null
        }.also { loaded = it }
        return pick(current.byCode[key(empCode)].orEmpty(), date)
    }

    /** Dates are ISO, so text order is date order. Both ends are inclusive. */
    internal fun pick(rows: List<RestrictionEntity>, date: String): RestrictionInfo? = rows
        .filter { (it.fromDate == null || it.fromDate <= date) && (it.toDate == null || it.toDate >= date) }
        .minByOrNull { it.type }          // BLACKLIST before SUSPENSION
        ?.let { RestrictionInfo(it.type, it.fromDate, it.toDate, it.message) }

    /** Download and replace the branch's list. Blocking. False when the server could not answer. */
    fun pull(context: Context, branchId: Int): Boolean = try {
        val body = RetrofitClient.getApiService(context).getActiveRestrictions(branchId).execute().body()
        if (body?.status == "success") {
            val rows = body.restrictions.orEmpty().mapNotNull { it.toEntity(branchId) }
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
}
