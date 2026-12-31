package com.example.slsHrms.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import com.example.slsHrms.api.ApiRoutes
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.OutboxStatus
import com.example.slsHrms.local.SyncKeys
import com.example.slsHrms.local.SyncState
import kotlinx.coroutines.flow.Flow
import java.util.concurrent.TimeUnit

/**
 * Scheduling + policy for the offline queue. Everything that decides *when*
 * something syncs, or *whether* a write may be queued at all, lives here.
 */
object SyncEngine {

    const val WORK_PUSH = "outbox-push"
    const val WORK_FACE_PULL = "face-embedding-pull"
    const val WORK_MASTERS_WARM = "masters-warm"
    const val WORK_PERIODIC = "sync-safety-net"

    /** How many rows one push pass claims. */
    const val PUSH_BATCH = 25

    /** Automatic attempts before a row parks itself as FAILED for a human. */
    const val MAX_ATTEMPTS = 10

    // ── Which writes may be queued ──────────────────────────────────────────
    // Attendance and face enrolment ONLY. Production entries (doff, winding,
    // spreader, bales, assorting, drawing, jute, weight, leave) deliberately do
    // NOT queue: they fail with their normal network error offline, exactly as
    // they did before this feature existed. Those entries depend on live stock
    // balances and running-order that a device cannot reason about offline, and
    // a wrong stock figure that looks saved is worse than a visible failure.
    //
    // A punch, by contrast, is self-contained and must never be lost — the
    // worker cannot come back later and re-do it.
    private val QUEUEABLE = setOf(
        ApiRoutes.MARK_ATTENDANCE,
        ApiRoutes.ONBOARDING_REGISTER
    )

    // Nothing queueable is order-sensitive: punches and face enrolments are
    // independent of each other. The outbox keeps its strict_order column and
    // the DAO guard so re-widening the allowlist to stock-moving entries later
    // needs no schema migration.
    private val STRICT_ORDER = emptySet<String>()

    // ── Which reads may be served from cache when offline ───────────────────
    // Same principle: only what the attendance and onboarding flows need, plus
    // the company/branch lists the dashboard requires before either screen can
    // be opened at all. Every other GET fails offline as it always did, so a
    // production screen never fills with stale data and then refuses to save.
    private val OFFLINE_READS = setOf(
        ApiRoutes.GET_COMPANY,
        ApiRoutes.GET_BRANCH,
        ApiRoutes.MENU_PERMISSIONS,
        ApiRoutes.DEPARTMENTS,
        ApiRoutes.DESIGNATIONS,
        ApiRoutes.SHIFTS,
        ApiRoutes.SPELLS,
        ApiRoutes.MACHINES,
        ApiRoutes.EMPLOYEES
    )

    /** Path prefixes whose GETs are cache-served offline (templated routes). */
    private val OFFLINE_READ_PREFIXES = listOf(
        "employee/",            // employee/{emp_code} lookup on the ✓ button
        "onboarding/employee/"  // onboarding employee lookup
    )

    fun isOfflineRead(encodedPath: String): Boolean {
        val path = normalizePath(encodedPath)
        return path in OFFLINE_READS || OFFLINE_READ_PREFIXES.any { path.startsWith(it) }
    }

    /**
     * A broader cached URL that can answer an offline cache miss, or null.
     *
     * The warm worker warms designations per department, but a department it
     * did not cover (added since the last download, or past the warm cap)
     * still misses offline. The branch-wide list is a superset — unfiltered,
     * but better than "Failed to load designations".
     */
    fun broaderCachedUrl(url: okhttp3.HttpUrl): okhttp3.HttpUrl? {
        if (normalizePath(url.encodedPath) != ApiRoutes.DESIGNATIONS) return null
        if (url.queryParameter("sub_dept_id") == null) return null
        return url.newBuilder().removeAllQueryParameters("sub_dept_id").build()
    }

    /** Path with no leading slash, e.g. "doff/winding-entry". */
    fun normalizePath(encodedPath: String): String = encodedPath.trimStart('/')

    fun isQueueable(encodedPath: String): Boolean = normalizePath(encodedPath) in QUEUEABLE

    fun isStrictOrder(encodedPath: String): Boolean = normalizePath(encodedPath) in STRICT_ORDER

    /** Stable, readable entity type derived from the endpoint. */
    fun entityType(encodedPath: String): String =
        normalizePath(encodedPath).replace('/', '_').replace('-', '_')

    // ── Backoff ─────────────────────────────────────────────────────────────
    // 30s → 1m → 5m → 15m → 1h → 6h (capped). Server trouble must not turn into
    // a device hammering it every 30 seconds for a day.
    private val BACKOFF_MS = longArrayOf(
        30_000, 60_000, 300_000, 900_000, 3_600_000, 21_600_000
    )

    fun backoffMs(attempt: Int): Long =
        BACKOFF_MS[attempt.coerceIn(1, BACKOFF_MS.size) - 1]

    // ── Scheduling ──────────────────────────────────────────────────────────

    // lazy so the pure policy above (allowlist, backoff) stays testable on a
    // plain JVM, without WorkManager being touched at class-init.
    private val onlineConstraint by lazy {
        Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
    }

    /** Push the queue as soon as there is a network. Safe to call often. */
    fun requestPush(context: Context, expedited: Boolean = false) {
        val request = OneTimeWorkRequestBuilder<OutboxPushWorker>()
            .setConstraints(onlineConstraint)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_PUSH,
            // KEEP: a push already waiting will pick up rows added since.
            if (expedited) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun requestFacePull(context: Context, branchId: Int, replace: Boolean = false) {
        if (branchId <= 0) return
        val request = OneTimeWorkRequestBuilder<FaceEmbeddingPullWorker>()
            .setConstraints(onlineConstraint)
            .setInputData(androidx.work.workDataOf(FaceEmbeddingPullWorker.KEY_BRANCH to branchId))
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_FACE_PULL,
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    fun requestMastersWarm(context: Context, branchId: Int, replace: Boolean = false) {
        if (branchId <= 0) return
        val userId = context.getSharedPreferences("LoginPrefs", Context.MODE_PRIVATE)
            .getInt("user_id", 0)
        val request = OneTimeWorkRequestBuilder<MastersWarmWorker>()
            .setConstraints(onlineConstraint)
            .setInputData(
                androidx.work.workDataOf(
                    MastersWarmWorker.KEY_BRANCH to branchId,
                    MastersWarmWorker.KEY_USER to userId
                )
            )
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(
            WORK_MASTERS_WARM,
            if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP,
            request
        )
    }

    /**
     * The Sync Center's "Download data" button: pull everything the attendance
     * and onboarding screens need to work with no network — masters plus the
     * face gallery. REPLACE so a deliberate tap always re-runs.
     */
    fun downloadAttendanceData(context: Context, branchId: Int) {
        putState(context, SyncKeys.LAST_DOWNLOAD_LOG, "")   // start a fresh log
        putState(context, SyncKeys.LAST_FACE_LOG, "")
        requestMastersWarm(context, branchId, replace = true)
        requestFacePull(context, branchId, replace = true)
    }

    /** The face worker's one line, kept separate from the masters block. */
    fun putFaceLog(context: Context, line: String) =
        putState(context, SyncKeys.LAST_FACE_LOG, line)

    /** Masters counts plus the face line, in the order the operator expects. */
    fun downloadLog(context: Context): String = listOf(
        getState(context, SyncKeys.LAST_DOWNLOAD_LOG).orEmpty(),
        getState(context, SyncKeys.LAST_FACE_LOG).orEmpty()
    ).filter { it.isNotBlank() }.joinToString("\n")

    /** Observable state of the download (masters) and upload (outbox) work. */
    fun downloadWork(context: Context) =
        WorkManager.getInstance(context)
            .getWorkInfosForUniqueWorkLiveData(WORK_MASTERS_WARM)

    fun uploadWork(context: Context) =
        WorkManager.getInstance(context).getWorkInfosForUniqueWorkLiveData(WORK_PUSH)

    /** 15-minute safety net so nothing sits forever if a trigger is missed. */
    fun schedulePeriodic(context: Context) {
        val request = PeriodicWorkRequestBuilder<OutboxPushWorker>(15, TimeUnit.MINUTES)
            .setConstraints(onlineConstraint)
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(
            WORK_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request
        )
    }

    /** Everything that should happen when the app comes up or regains network. */
    fun onOnline(context: Context, branchId: Int) {
        requestPush(context)
        if (branchId > 0) {
            requestFacePull(context, branchId)
            requestMastersWarm(context, branchId)
        }
    }

    // ── State helpers ───────────────────────────────────────────────────────

    fun watchPendingCount(context: Context): Flow<Int> =
        HrmsDatabase.get(context).outbox().watchPendingCount()

    fun pendingCount(context: Context): Int =
        HrmsDatabase.get(context).outbox().pendingCount()

    /** Un-uploaded rows for one entity type, for the per-screen banner count. */
    fun openCountFor(context: Context, entityType: String): Int =
        HrmsDatabase.get(context).outbox().openFor(entityType).size

    fun failedCount(context: Context): Int =
        HrmsDatabase.get(context).outbox().let {
            it.countByStatus(OutboxStatus.FAILED) + it.countByStatus(OutboxStatus.CONFLICT)
        }

    // ── Designations this device actually uses ──────────────────────────────
    // Machine lists are keyed by designation and the backend has no bulk form,
    // so warming "all of them" would be 186 requests. Instead the attendance
    // screen reports each designation it loads, and the download warms exactly
    // that set — after a day at a gate it converges on what that gate needs.
    private const val RECENT_DESIGNATIONS = "recent_designation_ids"
    private const val MAX_REMEMBERED = 30

    fun rememberDesignation(context: Context, designationId: Int) {
        if (designationId <= 0) return
        val current = rememberedDesignations(context)
        if (current.firstOrNull() == designationId) return
        val updated = (listOf(designationId) + current.filter { it != designationId })
            .take(MAX_REMEMBERED)
        SyncState.put(context, RECENT_DESIGNATIONS, updated.joinToString(","))
    }

    fun rememberedDesignations(context: Context): List<Int> =
        SyncState.get(context, RECENT_DESIGNATIONS)
            ?.split(',')
            ?.mapNotNull { it.trim().toIntOrNull() }
            .orEmpty()

    fun putState(context: Context, key: String, value: String) =
        SyncState.put(context, key, value)

    fun getState(context: Context, key: String): String? = SyncState.get(context, key)

    /** True when the backend has not had the sync blueprint deployed yet. */
    fun serverSyncUnsupported(context: Context): Boolean =
        getState(context, SyncKeys.SERVER_SYNC_UNSUPPORTED) == "1"

    // ── Face readiness ──────────────────────────────────────────────────────
    // One place decides what to say about faces, because "0 downloaded" has
    // four different causes and each needs a different person to act:
    //   server not updated  → deploy the backend
    //   nobody enrolled     → register faces in Onboarding (shop floor / HR)
    //   enrolled, no mobile → run the backfill on the server (admin)
    //   ready but 0 local   → tap Download (operator)

    enum class FaceReadiness { SERVER_NOT_UPDATED, NONE_ENROLLED, NEEDS_BACKFILL, NOT_DOWNLOADED, READY, UNKNOWN }

    fun faceReadiness(context: Context, localCount: Int): FaceReadiness {
        if (serverSyncUnsupported(context)) return FaceReadiness.SERVER_NOT_UPDATED
        if (localCount > 0) return FaceReadiness.READY
        val enrolled = getState(context, SyncKeys.FACE_TOTAL_ENROLLED)?.toIntOrNull()
        val withMobile = getState(context, SyncKeys.FACE_TOTAL_WITH_MOBILE)?.toIntOrNull()
        return when {
            enrolled == null || enrolled < 0 -> FaceReadiness.UNKNOWN
            enrolled == 0 -> FaceReadiness.NONE_ENROLLED
            withMobile == null || withMobile <= 0 -> FaceReadiness.NEEDS_BACKFILL
            else -> FaceReadiness.NOT_DOWNLOADED
        }
    }

    /** Full sentence for the Sync Center / dashboard, naming the actual fix. */
    fun faceReadinessMessage(context: Context, localCount: Int, branchId: Int): String {
        val enrolled = getState(context, SyncKeys.FACE_TOTAL_ENROLLED)?.toIntOrNull() ?: 0
        return when (faceReadiness(context, localCount)) {
            FaceReadiness.READY ->
                "Ready for offline: $localCount face(s) downloaded for branch $branchId"
            FaceReadiness.SERVER_NOT_UPDATED ->
                "Offline face matching unavailable: this server does not have the sync " +
                    "update installed. Attendance by employee code still works offline."
            FaceReadiness.NONE_ENROLLED ->
                "No employee faces are registered for branch $branchId yet. Register them " +
                    "in Onboarding — there is nothing to download until then."
            FaceReadiness.NEEDS_BACKFILL ->
                "$enrolled face(s) registered, but none are prepared for offline matching " +
                    "yet. That is a one-off job on the server, not something to fix here."
            FaceReadiness.NOT_DOWNLOADED ->
                "Face data is ready on the server but not on this device — tap Download " +
                    "while connected."
            FaceReadiness.UNKNOWN ->
                "Face data not downloaded yet — tap Download while connected."
        }
    }

    /** One-line version for the download log. */
    fun faceReadinessLine(context: Context): String {
        val enrolled = getState(context, SyncKeys.FACE_TOTAL_ENROLLED)?.toIntOrNull() ?: -1
        val withMobile = getState(context, SyncKeys.FACE_TOTAL_WITH_MOBILE)?.toIntOrNull() ?: -1
        val local = runCatching {
            HrmsDatabase.get(context).faces().countForBranch(
                com.example.slsHrms.ActiveBranch.get(context)
            )
        }.getOrDefault(0)
        return when {
            enrolled < 0 -> "• Faces: $local"
            enrolled == 0 -> "• Faces: 0 — none registered on the server yet"
            withMobile <= 0 -> "• Faces: $local of $enrolled — server backfill not run"
            else -> "• Faces: $local of $withMobile"
        }
    }

    /** Device clock minus server clock, in seconds. 0 when never measured. */
    fun clockSkewSecs(context: Context): Int =
        getState(context, SyncKeys.CLOCK_SKEW_SECS)?.toIntOrNull() ?: 0

    /** Skew beyond this makes every queued punch time suspect — warn the operator. */
    const val SKEW_WARN_SECS = 300

    fun clockSkewIsBad(context: Context): Boolean =
        kotlin.math.abs(clockSkewSecs(context)) > SKEW_WARN_SECS

    // ── Server time + config ────────────────────────────────────────────────

    /**
     * Refresh the clock skew, the tunable thresholds and min_app_version.
     * Fire-and-forget: a failure just leaves the last known values in place.
     */
    fun refreshServerTimeAndConfig(context: Context) {
        val appContext = context.applicationContext
        if (!Connectivity.isOnline(appContext)) return
        com.example.slsHrms.api.RetrofitClient.getApiService(appContext).syncTime()
            .enqueue(object : retrofit2.Callback<com.example.slsHrms.api.SyncTimeResponse> {
                override fun onResponse(
                    call: retrofit2.Call<com.example.slsHrms.api.SyncTimeResponse>,
                    response: retrofit2.Response<com.example.slsHrms.api.SyncTimeResponse>
                ) {
                    val body = response.body() ?: return
                    body.serverEpochMs?.let { serverMs ->
                        val skew = ((System.currentTimeMillis() - serverMs) / 1000).toInt()
                        putState(appContext, SyncKeys.CLOCK_SKEW_SECS, skew.toString())
                    }
                    body.minAppVersion?.let { putState(appContext, SyncKeys.MIN_APP_VERSION, it) }
                    body.modelVer?.let { putState(appContext, SyncKeys.MODEL_VER, it) }
                    body.config?.let {
                        putState(appContext, SyncKeys.SERVER_CONFIG, com.google.gson.Gson().toJson(it))
                    }
                }

                override fun onFailure(
                    call: retrofit2.Call<com.example.slsHrms.api.SyncTimeResponse>,
                    t: Throwable
                ) = Unit
            })
    }

    /** A server-tunable value, e.g. face thresholds. Falls back to [default]. */
    fun config(context: Context, key: String, default: Float): Float {
        val json = getState(context, SyncKeys.SERVER_CONFIG) ?: return default
        return runCatching {
            com.google.gson.JsonParser.parseString(json).asJsonObject
                .get(key)?.asString?.toFloat() ?: default
        }.getOrDefault(default)
    }

    fun config(context: Context, key: String, default: Int): Int =
        config(context, key, default.toFloat()).toInt()

    /**
     * The minimum build the server still accepts, when this handset is older.
     * With a dozen devices in the field, an outdated APK sending a payload shape
     * the server no longer understands would quietly fill its outbox with
     * CONFLICT rows — better to tell the operator to update.
     */
    fun outdatedBuild(context: Context): String? {
        val required = getState(context, SyncKeys.MIN_APP_VERSION) ?: return null
        val installed = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: return null
        return if (compareVersions(installed, required) < 0) required else null
    }

    /** Numeric, segment-by-segment: "1.9" is older than "1.12". */
    internal fun compareVersions(a: String, b: String): Int {
        val left = a.split('.')
        val right = b.split('.')
        for (i in 0 until maxOf(left.size, right.size)) {
            val l = left.getOrNull(i)?.filter { it.isDigit() }?.toIntOrNull() ?: 0
            val r = right.getOrNull(i)?.filter { it.isDigit() }?.toIntOrNull() ?: 0
            if (l != r) return l.compareTo(r)
        }
        return 0
    }
}
