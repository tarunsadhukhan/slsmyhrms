package com.example.slsHrms.sync

import android.content.Context
import android.util.Base64
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.slsHrms.ActiveBranch
import com.example.slsHrms.api.RetrofitClient
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.OutboxEntity
import com.example.slsHrms.local.OutboxStatus
import com.example.slsHrms.local.SyncKeys
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException

/**
 * Drains the outbox. Every row is a stored request body plus the endpoint it was
 * meant for, so pushing is a plain POST — the worker knows nothing about any
 * particular screen.
 */
class OutboxPushWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "OUTBOX_PUSH"
        private val JSON = "application/json; charset=utf-8".toMediaTypeOrNull()
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        // Runs every 15 minutes too: keeps the offline suspension list current on a
        // screen that is never closed. Never holds up the push.
        ActiveBranch.get(applicationContext).takeIf { it > 0 }
            ?.let { EmployeeRestrictions.pull(applicationContext, it) }

        val db = HrmsDatabase.get(applicationContext)
        val dao = db.outbox()

        // A process killed mid-upload leaves rows SENDING; they are ours to retry.
        // Safe because every payload carries a client_uuid the server de-dupes on.
        dao.reclaimStuck()

        var transientFailure = false
        var pushed = 0
        // Drain in batches within this one run: 25 rows at a time, up to 40
        // batches. Handing each batch back to WorkManager would put the queue
        // behind an exponential backoff meant for failures, not for progress.
        var batchesLeft = 40

        drain@ while (batchesLeft-- > 0 && !transientFailure) {
            val batch = dao.claimBatch(System.currentTimeMillis(), SyncEngine.PUSH_BATCH)
            if (batch.isEmpty()) break

            for (row in batch) {
                dao.setStatus(row.id, OutboxStatus.SENDING, System.currentTimeMillis())
                when (val outcome = push(row)) {
                    is Outcome.Done -> {
                        dao.markSynced(row.id, outcome.serverId, System.currentTimeMillis())
                        OfflinePhotoStore.delete(row.attachmentPath)
                        pushed++
                    }
                    is Outcome.Rejected -> {
                        // The server understood us and said no. Retrying cannot
                        // help; a human decides in the Sync Center.
                        dao.markFailure(
                            row.id, OutboxStatus.CONFLICT, System.currentTimeMillis(),
                            Long.MAX_VALUE, outcome.message
                        )
                    }
                    is Outcome.Retry -> {
                        transientFailure = true
                        val attempt = row.attemptCount + 1
                        val status = if (attempt >= SyncEngine.MAX_ATTEMPTS)
                            OutboxStatus.FAILED else OutboxStatus.PENDING
                        val nextAt = System.currentTimeMillis() + SyncEngine.backoffMs(attempt)
                        dao.markFailure(
                            row.id, status, System.currentTimeMillis(), nextAt, outcome.message
                        )
                        // The network is gone or the server is unwell: stop the
                        // whole pass rather than burning the other rows'
                        // attempt counters against the same outage.
                        break@drain
                    }
                }
            }
        }

        if (pushed > 0) {
            Log.i(TAG, "uploaded $pushed row(s)")
            SyncEngine.putState(
                applicationContext, SyncKeys.LAST_PUSH_OK,
                System.currentTimeMillis().toString()
            )
        }
        housekeeping(dao)

        if (transientFailure) Result.retry() else Result.success()
    }

    private fun housekeeping(dao: com.example.slsHrms.local.OutboxDao) {
        // Synced entries leave the device 4 days after they were captured; the
        // server holds the permanent record. Unsynced rows are never pruned.
        val fourDaysAgo = System.currentTimeMillis() - 4L * 24 * 60 * 60 * 1000
        dao.pruneSynced(fourDaysAgo)
        dao.stripOldAttachments(System.currentTimeMillis() - OfflinePhotoStore.MAX_AGE_MS)
        OfflinePhotoStore.sweep(applicationContext)
    }

    // ── One row ─────────────────────────────────────────────────────────────

    private sealed class Outcome {
        data class Done(val serverId: Long?) : Outcome()
        data class Rejected(val message: String) : Outcome()
        data class Retry(val message: String) : Outcome()
    }

    private fun push(row: OutboxEntity): Outcome {
        val payload = try {
            JsonParser.parseString(row.payloadJson).asJsonObject
        } catch (e: Exception) {
            return Outcome.Rejected("Corrupt payload: ${e.message}")
        }

        // Tell the server this is a replay, so it applies the cross-device
        // duplicate rule (Part C5) that a live submit does not need.
        payload.addProperty("offline_queued", true)

        row.attachmentPath?.let { path ->
            val jpeg = OfflinePhotoStore.read(applicationContext, path)
            if (jpeg != null) {
                payload.addProperty(
                    "face_image_b64", Base64.encodeToString(jpeg, Base64.NO_WRAP)
                )
                payload.addProperty("matched_offline", true)
            }
        }

        val url = RetrofitClient.baseUrl(applicationContext).trimEnd('/') + "/" + row.endpoint
        val request = Request.Builder()
            .url(url)
            .header(OfflineInterceptor.HEADER_REPLAY, "1")
            .header(OfflineInterceptor.HEADER_CLIENT_UUID, row.clientUuid)
            .header(OfflineInterceptor.HEADER_CAPTURED_AT, OfflineInterceptor.isoNow(row.capturedAt))
            .header(OfflineInterceptor.HEADER_DEVICE_ID, DeviceId.get(applicationContext))
            .method(row.httpMethod, payload.toString().toRequestBody(JSON))
            .build()

        return try {
            RetrofitClient.rawClient(applicationContext).newCall(request).execute().use { response ->
                val text = response.body?.string().orEmpty()
                val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
                when {
                    response.code in 200..299 -> {
                        // A synthetic "queued" reply means we never reached the
                        // server — do not mark it uploaded.
                        if (json?.get(OfflineInterceptor.FIELD_QUEUED)?.asBoolean == true) {
                            Outcome.Retry("Still offline")
                        } else {
                            Outcome.Done(json.serverId())
                        }
                    }
                    // Replay of a record the server already accepted.
                    response.code == 409 && json?.get("retry")?.asBoolean != true ->
                        Outcome.Done(json.serverId())
                    response.code == 409 -> Outcome.Retry("Server busy with the same record")
                    response.code in 400..499 ->
                        Outcome.Rejected(json?.get("message")?.asString ?: "Rejected (${response.code})")
                    else -> Outcome.Retry("Server error ${response.code}")
                }
            }
        } catch (e: IOException) {
            Outcome.Retry(e.message ?: "Network unavailable")
        } catch (e: Exception) {
            Outcome.Retry(e.message ?: "Unexpected error")
        }
    }
}

private fun JsonObject?.serverId(): Long? =
    this?.get("id")?.takeIf { !it.isJsonNull }?.let { runCatching { it.asLong }.getOrNull() }
