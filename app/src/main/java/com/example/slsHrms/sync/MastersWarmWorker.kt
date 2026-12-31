package com.example.slsHrms.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.example.slsHrms.api.RetrofitClient
import com.example.slsHrms.local.SyncKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Downloads the master lists the ATTENDANCE and ONBOARDING screens need, so
 * those two screens open and work with no network.
 *
 * Nothing else is warmed on purpose. Production entry screens (doff, winding,
 * spreader, bales, assorting, drawing, jute, weight, leave) are online-only —
 * priming their masters would make them look usable offline right up to the
 * moment saving failed.
 *
 * Reports a running per-table record count so the Sync Center can show what was
 * actually downloaded rather than a silent spinner.
 *
 * ponytail: warming is just "make the same GET the screen makes, while we still
 * have a network". The cached response IS the master cache — no parallel
 * schema, no delta protocol, no mapping layer.
 */
class MastersWarmWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "MASTERS_WARM"
        const val KEY_BRANCH = "branch_id"
        const val KEY_USER = "user_id"

        /** Progress payload: the human-readable download log so far. */
        const val KEY_LOG = "log"

        /** See the comment at the machine-warm loop for why these are capped. */
        private const val MAX_DESIGNATION_MACHINE_WARM = 30
        private const val FRESH_DEVICE_MACHINE_WARM = 10
        private const val MAX_DEPT_DESIGNATION_WARM = 30
    }

    private val lines = mutableListOf<String>()

    private suspend fun report(label: String, count: Int?, note: String = "") {
        lines += when {
            count == null -> "• $label — failed$note"
            else -> "• $label: $count$note"
        }
        setProgress(workDataOf(KEY_LOG to lines.joinToString("\n")))
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val branchId = inputData.getInt(KEY_BRANCH, 0)
        if (branchId <= 0) return@withContext Result.success()
        val userId = inputData.getInt(KEY_USER, 0)

        val api = RetrofitClient.getApiService(applicationContext)
        var ok = 0
        var attempted = 0

        // Each block: fetch, count the rows, report. The count is what makes the
        // download legible — "Employees: 1240" says far more than a spinner.
        suspend fun <T> step(label: String, call: () -> retrofit2.Response<T>, size: (T) -> Int?) {
            attempted++
            try {
                val response = call()
                val count = response.body()?.let(size)
                if (response.isSuccessful) {
                    ok++
                    report(label, count ?: 0)
                } else {
                    report(label, null, " (${response.code()})")
                }
            } catch (e: Exception) {
                Log.w(TAG, "$label failed: ${e.message}")
                report(label, null)
            }
        }

        // Two department URLs on purpose: the dashboard asks by branch alone,
        // the attendance screen adds co_id. OkHttp keys the cache on the full
        // URL, so warming one leaves the other a miss offline — which is exactly
        // how the attendance Department dropdown came up empty in testing.
        val deptIds = linkedSetOf<Int>()
        step("Departments", { api.getDepartments(branchId = branchId).execute() }) {
            it.departments.orEmpty().forEach { d -> deptIds += d.id }
            it.departments?.size
        }
        val companyId = com.example.slsHrms.ActiveBranch.getCompany(applicationContext)
        if (companyId > 0) {
            step("Departments (by company)",
                 { api.getDepartments(coId = companyId, branchId = branchId).execute() }) {
                it.departments.orEmpty().forEach { d -> deptIds += d.id }
                it.departments?.size
            }
        }
        step("Shifts", { api.getShifts(branchId).execute() }) { it.shifts?.size }
        step("Spells", { api.getSpells(branchId).execute() }) { it.spells?.size }
        step("Employees", { api.getEmployees(joined = 1).execute() }) { it.employees?.size }

        // Every employee's last dept/designation/machines, REPLACEd into the
        // same last_entry table the offline lookup already reads — so the
        // pre-fill works offline even for someone this device never saw.
        // Rows this device wrote after the fetch started are kept: an offline
        // punch still in the outbox is fresher than the server's answer.
        val lastEntrySince = System.currentTimeMillis()
        step("Last entries", { api.getLastEntries(branchId).execute() }) { body ->
            val dao = com.example.slsHrms.local.HrmsDatabase.get(applicationContext).lastEntries()
            val keep = dao.codesNewerThan(lastEntrySince).toSet()
            val entities = body.rows.orEmpty().mapNotNull { r ->
                val code = r.empCode?.trim()?.uppercase()
                if (code.isNullOrEmpty() || code in keep) null
                else com.example.slsHrms.local.LastEntryEntity(
                    empCode = code,
                    deptId = r.deptId,
                    designationId = r.designationId,
                    machineIds = com.example.slsHrms.local.LastEntryStore.csv(r.machineIds),
                    updatedAt = lastEntrySince
                )
            }
            dao.upsertAll(entities)
            entities.size
        }
        if (userId > 0) {
            step("Companies", { api.getCompanies(userId).execute() }) { it.companyList().size }
            step("Permissions", { api.getMenuPermissions(userId).execute() }) { it.menus?.size }
        }
        // Branch lists are keyed by company id and get cached on every online
        // dashboard visit, so they need no separate warm call here.

        // Machine lists are keyed by designation and the backend has no bulk
        // form, so "warm them all" would be one request per designation — this
        // branch has 186, and this backend answers in ~8 s, i.e. 26 minutes.
        // Warm the designations this device has actually used instead; on a
        // fresh device fall back to the first few so it is not empty.
        attempted++
        try {
            val designations = api.getDesignations(branchId).execute()
                .body()?.designations.orEmpty()
            ok++
            report("Designations", designations.size)

            // Screens re-ask designations per department — a different cache
            // key. Offline that miss widens to this UNFILTERED branch list, so
            // the dropdown showed every designation regardless of department.
            // Warm the exact per-department URLs so offline stays filtered.
            // ponytail: capped like the machine warm; departments past the cap
            // still fall back to the widened branch list instead of failing.
            for ((index, deptId) in deptIds.take(MAX_DEPT_DESIGNATION_WARM).withIndex()) {
                try {
                    api.getDesignations(branchId, deptId).execute()
                } catch (e: Exception) {
                    Log.w(TAG, "designations for dept $deptId failed: ${e.message}")
                }
                if (lines.lastOrNull()?.startsWith("• Designations by department") == true) {
                    lines.removeAt(lines.size - 1)
                }
                report("Designations by department", index + 1, " of ${deptIds.size} departments")
            }

            val remembered = SyncEngine.rememberedDesignations(applicationContext)
            val warm = if (remembered.isNotEmpty()) {
                remembered.take(MAX_DESIGNATION_MACHINE_WARM)
            } else {
                designations.take(FRESH_DEVICE_MACHINE_WARM).map { it.id }
            }
            var machines = 0
            for ((index, id) in warm.withIndex()) {
                try {
                    machines += api.getMachines(id).execute().body()?.data?.size ?: 0
                } catch (e: Exception) {
                    Log.w(TAG, "machines for designation $id failed: ${e.message}")
                }
                // Replace the line each pass so the operator sees it climbing.
                if (lines.lastOrNull()?.startsWith("• Machines") == true) lines.removeAt(lines.size - 1)
                val scope = " (${index + 1}/${warm.size} designations of ${designations.size})"
                report(
                    "Machines",
                    machines,
                    // Zero is normal, not an error: most designations have no
                    // machines linked. Say so, or it reads as a failure.
                    if (machines == 0 && index + 1 == warm.size) {
                        "$scope — none linked; they cache as operators pick designations"
                    } else scope
                )
            }
        } catch (e: Exception) {
            Log.w(TAG, "designations failed: ${e.message}")
            report("Designations", null)
        }

        val summary = lines.joinToString("\n")
        SyncEngine.putState(applicationContext, SyncKeys.LAST_DOWNLOAD_LOG, summary)
        SyncEngine.putState(applicationContext, SyncKeys.MASTERS_WARMED_BRANCH, branchId.toString())
        SyncEngine.putState(
            applicationContext, SyncKeys.LAST_PULL_OK, System.currentTimeMillis().toString()
        )
        Log.i(TAG, "warmed $ok/$attempted master lists for branch $branchId\n$summary")
        if (ok == 0) Result.retry() else Result.success()
    }
}
