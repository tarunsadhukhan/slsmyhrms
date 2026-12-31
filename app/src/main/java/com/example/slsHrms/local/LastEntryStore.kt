package com.example.slsHrms.local

import android.content.Context
import kotlin.concurrent.thread

/**
 * Access to the last_entry table: one row per employee holding the designation
 * + machines of their latest attendance entry as this device knows it. Written
 * on every save made here and every successful online lookup; read by the
 * offline lookup so its pre-fill matches the online one.
 */
object LastEntryStore {

    fun csv(ids: Collection<Int>?): String = ids.orEmpty().joinToString(",")

    fun ids(csv: String?): List<Int> =
        csv.orEmpty().split(',').mapNotNull { it.trim().toIntOrNull() }

    /** Codes are compared uppercased, like the offline employee directory. */
    private fun key(empCode: String) = empCode.trim().uppercase()

    /** Fire-and-forget upsert; safe to call from the UI thread. */
    fun remember(
        context: Context,
        empCode: String,
        deptId: Int?,
        designationId: Int?,
        machineIds: Collection<Int>?
    ) {
        val code = key(empCode)
        if (code.isEmpty()) return
        val app = context.applicationContext
        thread {
            runCatching {
                HrmsDatabase.get(app).lastEntries().upsert(
                    LastEntryEntity(
                        empCode = code,
                        deptId = deptId,
                        designationId = designationId,
                        machineIds = csv(machineIds),
                        updatedAt = System.currentTimeMillis()
                    )
                )
            }
        }
    }

    /** Blocking — call from a worker thread only. */
    fun find(context: Context, empCode: String): LastEntryEntity? =
        runCatching {
            HrmsDatabase.get(context.applicationContext).lastEntries().byCode(key(empCode))
        }.getOrNull()
}
