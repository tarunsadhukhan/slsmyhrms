package com.example.slsHrms.sync

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.example.slsHrms.api.RetrofitClient
import com.example.slsHrms.face.FaceGallery
import com.example.slsHrms.local.FaceEmbeddingEntity
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.SyncKeys
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pulls the branch's mobile face embeddings into the local gallery.
 *
 * Delta-driven: only rows changed since the last successful pull come down, so
 * the first run for a 3,000-employee branch is a couple of MB and every run
 * after that is near-zero. Changing the model version forces a full re-pull,
 * because vectors from two different models are not comparable.
 */
class FaceEmbeddingPullWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "FACE_PULL"
        const val KEY_BRANCH = "branch_id"
        private const val PAGE = 200
        private const val MAX_PAGES = 100   // 20k rows; a runaway-loop backstop
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val branchId = inputData.getInt(KEY_BRANCH, 0)
        if (branchId <= 0) return@withContext Result.success()

        val db = HrmsDatabase.get(applicationContext)
        val api = RetrofitClient.getApiService(applicationContext)

        // A branch switch or a model bump invalidates everything we hold.
        val previousBranch = SyncEngine.getState(
            applicationContext, SyncKeys.FACE_GALLERY_BRANCH
        )?.toIntOrNull()
        val expectedModel = SyncEngine.getState(applicationContext, SyncKeys.MODEL_VER)
        var since = SyncEngine.getState(applicationContext, SyncKeys.FACE_LAST_PULL)
        if (previousBranch != branchId) {
            db.faces().clear()
            since = null
        } else if (expectedModel != null) {
            db.faces().deleteOtherModels(expectedModel)
        }
        // Rows pulled before schema v2 have no thumbnail: one full re-pull fixes that.
        if (SyncEngine.getState(applicationContext, SyncKeys.FACE_THUMBS_PULLED) != "1") since = null

        // Blacklist / suspension list first: a blocked face must never arrive
        // before the entry that blocks it. No answer (older server, or it just
        // failed) -> ask for the ordinary gallery only.
        val restricted = EmployeeRestrictions.pull(applicationContext, branchId)
        if (restricted && SyncEngine.getState(applicationContext, SyncKeys.FACE_RESTRICTED_PULLED) != "1") {
            since = null
        }

        var offset = 0
        var pages = 0
        var pulled = 0
        var serverTime: String? = null

        try {
            while (pages++ < MAX_PAGES) {
                val response = api.syncFaceEmbeddings(
                    branchId, since, offset, PAGE, if (restricted) 1 else null
                ).execute()
                val body = response.body()
                if (response.code() == 404) {
                    // The backend has not had the offline-sync blueprint deployed
                    // yet. Retrying forever cannot fix that, so record it plainly
                    // and let the UI say what actually needs doing.
                    Log.w(TAG, "server has no /sync/face-embeddings — backend not deployed")
                    SyncEngine.putState(
                        applicationContext, SyncKeys.SERVER_SYNC_UNSUPPORTED, "1"
                    )
                    SyncEngine.putFaceLog(
                        applicationContext, "• Faces: not available — server needs the sync update"
                    )
                    return@withContext Result.success()
                }
                if (!response.isSuccessful || body == null || body.status != "success") {
                    Log.w(TAG, "pull failed: ${response.code()} ${body?.message}")
                    return@withContext Result.retry()
                }
                SyncEngine.putState(applicationContext, SyncKeys.SERVER_SYNC_UNSUPPORTED, "0")
                serverTime = body.serverTime ?: serverTime
                body.totalEnrolled?.let {
                    SyncEngine.putState(applicationContext, SyncKeys.FACE_TOTAL_ENROLLED, it.toString())
                }
                body.totalWithMobile?.let {
                    SyncEngine.putState(applicationContext, SyncKeys.FACE_TOTAL_WITH_MOBILE, it.toString())
                }

                val rows = body.rows.orEmpty().mapNotNull { row ->
                    val vector = row.embedding ?: return@mapNotNull null
                    FaceEmbeddingEntity(
                        faceId = row.faceId,
                        ebId = row.ebId,
                        empCode = row.empCode.orEmpty(),
                        empName = row.name.orEmpty(),
                        branchId = row.branchId ?: branchId,
                        vector = encode(vector),
                        modelVersion = row.modelVer ?: body.modelVer.orEmpty(),
                        updatedAt = System.currentTimeMillis(),
                        thumb = row.thumb?.let {
                            runCatching { android.util.Base64.decode(it, android.util.Base64.DEFAULT) }.getOrNull()
                        }
                    )
                }
                if (rows.isNotEmpty()) db.faces().upsertAll(rows)
                body.deleted?.takeIf { it.isNotEmpty() }?.let { db.faces().deleteIds(it) }
                pulled += rows.size

                body.modelVer?.let { SyncEngine.putState(applicationContext, SyncKeys.MODEL_VER, it) }

                if (body.hasMore != true) break
                offset = body.nextOffset ?: (offset + PAGE)
            }
        } catch (e: Exception) {
            Log.w(TAG, "pull error", e)
            return@withContext Result.retry()
        }

        SyncEngine.putState(applicationContext, SyncKeys.FACE_GALLERY_BRANCH, branchId.toString())
        serverTime?.let { SyncEngine.putState(applicationContext, SyncKeys.FACE_LAST_PULL, it) }
        SyncEngine.putState(applicationContext, SyncKeys.FACE_THUMBS_PULLED, "1")
        if (restricted) SyncEngine.putState(applicationContext, SyncKeys.FACE_RESTRICTED_PULLED, "1")
        SyncEngine.putState(
            applicationContext, SyncKeys.LAST_PULL_OK, System.currentTimeMillis().toString()
        )

        Log.i(TAG, "pulled $pulled embedding(s) for branch $branchId")
        // Say what is actually true, not just how many rows arrived. "Faces: 0"
        // on its own sent operators to tap Download for data that does not exist.
        SyncEngine.putFaceLog(applicationContext, SyncEngine.faceReadinessLine(applicationContext))
        // The in-memory gallery is now stale; it reloads lazily on next match.
        FaceGallery.invalidate()
        Result.success()
    }

    /** 192 floats -> little-endian blob, the layout FaceGallery reads back. */
    private fun encode(values: List<Float>): ByteArray {
        val buffer = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        values.forEach { buffer.putFloat(it) }
        return buffer.array()
    }
}
