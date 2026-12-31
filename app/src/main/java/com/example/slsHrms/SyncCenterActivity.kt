package com.example.slsHrms

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.example.slsHrms.databinding.ActivitySyncCenterBinding
import com.example.slsHrms.databinding.ItemSyncRowBinding
import com.example.slsHrms.face.FaceGallery
import com.example.slsHrms.local.DatabaseKey
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.OutboxEntity
import com.example.slsHrms.local.OutboxStatus
import com.example.slsHrms.local.SyncKeys
import com.example.slsHrms.sync.Connectivity
import com.example.slsHrms.sync.MastersWarmWorker
import com.example.slsHrms.sync.SyncEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * What is waiting, why, and what the operator can do about it.
 *
 * Deliberately read-mostly: retry, discard (with a confirmation) and "sync now".
 * A MISMATCH on an offline face match is NOT resolved here — that decision needs
 * the full register next to it and lives in the web ERP; the app only carries the
 * flag so a supervisor knows something is waiting.
 */
class SyncCenterActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySyncCenterBinding
    private val adapter = QueueAdapter()
    private val stamp = SimpleDateFormat("dd MMM, HH:mm", Locale.getDefault())

    private var downloading = false
    private var uploading = false

    /** One spinner, two possible jobs — show whichever is actually running. */
    private fun renderBusy() {
        val busy = downloading || uploading
        binding.pbDownload.visibility = if (busy) View.VISIBLE else View.GONE
        if (busy) {
            binding.tvDownloadState.text = when {
                downloading && uploading -> "Downloading and uploading… keep the app open."
                downloading -> "Downloading… keep the app open and stay connected."
                else -> "Uploading queued records…"
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySyncCenterBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // The app theme carries its own action bar, so the toolbar here is just a
        // title strip — same pattern as every other screen in this app.
        binding.rvQueue.layoutManager = LinearLayoutManager(this)
        binding.rvQueue.adapter = adapter

        // Live feedback: spinner while work runs, plus the running per-table
        // record counts the download worker reports as it goes. A two-minute
        // download with no feedback is indistinguishable from a broken one.
        SyncEngine.downloadWork(this).observe(this) { infos ->
            val info = infos?.firstOrNull()
            downloading = info?.state?.isFinished == false
            val live = info?.progress?.getString(MastersWarmWorker.KEY_LOG)
            val log = live?.takeIf { it.isNotBlank() } ?: SyncEngine.downloadLog(this)
            binding.tvDownloadLog.text = log
            binding.tvDownloadLog.visibility = if (log.isBlank()) View.GONE else View.VISIBLE
            renderBusy()
            if (!downloading && info != null) refresh()
        }

        SyncEngine.uploadWork(this).observe(this) { infos ->
            val info = infos?.firstOrNull()
            uploading = info?.state?.isFinished == false
            renderBusy()
            if (!uploading && info != null) refresh()
        }

        // ── Download: pull what attendance + onboarding need to run offline ──
        binding.btnDownload.setOnClickListener {
            val branch = ActiveBranch.get(this)
            when {
                !Connectivity.isOnline(this) ->
                    Toast.makeText(this, "No network — connect first", Toast.LENGTH_SHORT).show()
                branch <= 0 ->
                    Toast.makeText(
                        this, "Select a branch on the dashboard first", Toast.LENGTH_LONG
                    ).show()
                else -> {
                    SyncEngine.downloadAttendanceData(this, branch)
                    binding.pbDownload.visibility = View.VISIBLE
                    binding.tvDownloadLog.text = ""
                    binding.tvDownloadState.text =
                        "Downloading for branch $branch — keep the app open and stay connected."
                    Toast.makeText(this, "Download started", Toast.LENGTH_SHORT).show()
                }
            }
        }

        // ── Upload: drain the queued punches and face enrolments ─────────────
        binding.btnUpload.setOnClickListener {
            kotlin.concurrent.thread {
                val pending = SyncEngine.pendingCount(this)
                runOnUiThread {
                    when {
                        pending == 0 ->
                            Toast.makeText(
                                this, "Nothing to upload — the queue is empty", Toast.LENGTH_SHORT
                            ).show()
                        !Connectivity.isOnline(this) ->
                            Toast.makeText(
                                this, "No network — $pending record(s) will wait", Toast.LENGTH_LONG
                            ).show()
                        else -> {
                            SyncEngine.requestPush(this, expedited = true)
                            Toast.makeText(
                                this, "Uploading $pending record(s)…", Toast.LENGTH_SHORT
                            ).show()
                            binding.rvQueue.postDelayed({ refresh() }, 3000)
                        }
                    }
                }
            }
        }

        binding.btnSyncNow.setOnClickListener {
            if (!Connectivity.isOnline(this)) {
                Toast.makeText(this, "Still offline — nothing to do yet", Toast.LENGTH_SHORT).show()
            } else {
                SyncEngine.requestPush(this, expedited = true)
                Toast.makeText(this, "Syncing…", Toast.LENGTH_SHORT).show()
                binding.rvQueue.postDelayed({ refresh() }, 2000)
            }
        }

        binding.btnRetryFailed.setOnClickListener {
            thread {
                HrmsDatabase.get(this).outbox().retry(0)
                runOnUiThread {
                    SyncEngine.requestPush(this, expedited = true)
                    refresh()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        loadReviewBadge()
    }

    /**
     * How many offline face matches the server flagged for review. Read-only on
     * purpose — resolving a MISMATCH needs the full register next to it, so that
     * action lives in the web ERP. The app only carries the count.
     */
    private fun loadReviewBadge() {
        if (!Connectivity.isOnline(this)) return
        val branch = ActiveBranch.get(this)
        com.example.slsHrms.api.RetrofitClient.getApiService(this)
            .syncReviewCount(if (branch > 0) branch else null)
            .enqueue(object : retrofit2.Callback<com.example.slsHrms.api.ReviewCountResponse> {
                override fun onResponse(
                    call: retrofit2.Call<com.example.slsHrms.api.ReviewCountResponse>,
                    response: retrofit2.Response<com.example.slsHrms.api.ReviewCountResponse>
                ) {
                    val count = response.body()?.count ?: return
                    if (count > 0 && !isFinishing) {
                        binding.tvLastSync.append(
                            "\n$count offline match(es) flagged for HR review — resolve in the web ERP."
                        )
                    }
                }

                override fun onFailure(
                    call: retrofit2.Call<com.example.slsHrms.api.ReviewCountResponse>,
                    t: Throwable
                ) = Unit
            })
    }

    private fun refresh() {
        thread {
            val dao = HrmsDatabase.get(this).outbox()
            val rows = dao.recent(200)
            val pending = dao.pendingCount()
            val failed = dao.countByStatus(OutboxStatus.FAILED)
            val conflict = dao.countByStatus(OutboxStatus.CONFLICT)
            val synced = rows.count { it.status == OutboxStatus.SYNCED }
            val lastPush = SyncEngine.getState(this, SyncKeys.LAST_PUSH_OK)?.toLongOrNull()
            val lastPull = SyncEngine.getState(this, SyncKeys.LAST_PULL_OK)?.toLongOrNull()
            val skew = SyncEngine.clockSkewSecs(this)
            val branch = ActiveBranch.get(this)
            val faces = if (branch > 0) FaceGallery.countFor(this, branch) else 0

            runOnUiThread {
                val online = Connectivity.isOnline(this)
                binding.tvConnection.text = if (online) "● Online" else "● Offline"
                binding.tvCounters.text =
                    "Pending $pending  ·  Failed $failed  ·  Needs attention $conflict  ·  Uploaded $synced"
                binding.tvLastSync.text = buildString {
                    append("Last upload: ").append(lastPush?.let { stamp.format(Date(it)) } ?: "never")
                    append("   |   Last refresh: ")
                    append(lastPull?.let { stamp.format(Date(it)) } ?: "never")
                }

                // Offline readiness. Attendance and onboarding are the only two
                // screens that work without a network, and they need this data.
                // Don't stomp the "Downloading…" line while work is in flight.
                if (!downloading && !uploading) {
                    binding.tvDownloadState.text = when {
                        branch <= 0 ->
                            "No branch selected — pick one on the dashboard, then Download."
                        else -> SyncEngine.faceReadinessMessage(this, faces, branch) +
                            (if (faces > 0) {
                                lastPull?.let { ", last refreshed ${stamp.format(Date(it))}" } ?: ""
                            } else "")
                    }
                }
                // Keep the last download's record counts visible across visits.
                val storedLog = SyncEngine.downloadLog(this)
                if (!downloading && storedLog.isNotBlank()) {
                    binding.tvDownloadLog.text = storedLog
                    binding.tvDownloadLog.visibility = View.VISIBLE
                }

                val warnings = mutableListOf<String>()
                if (!DatabaseKey.encrypted) {
                    warnings += "Local database is NOT encrypted on this device — report this."
                }
                if (kotlin.math.abs(skew) > SyncEngine.SKEW_WARN_SECS) {
                    warnings += "Device clock is off by ${skew / 60} min — punch times may be wrong."
                }
                binding.tvWarnings.text = warnings.joinToString("\n")
                binding.tvWarnings.visibility = if (warnings.isEmpty()) View.GONE else View.VISIBLE

                adapter.submit(rows)
                binding.tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
            }
        }
    }

    private fun confirmDiscard(row: OutboxEntity) {
        // Never auto-discard: a queued row is work someone actually did.
        AlertDialog.Builder(this)
            .setTitle("Discard this record?")
            .setMessage(
                "${row.entityType} · ${row.businessKey}\n\n" +
                    "This entry has NOT reached the server and cannot be recovered " +
                    "after discarding. Only do this if it was entered by mistake or " +
                    "has already been recorded another way."
            )
            .setPositiveButton("Discard") { _, _ ->
                thread {
                    com.example.slsHrms.sync.OfflinePhotoStore.delete(row.attachmentPath)
                    HrmsDatabase.get(this).outbox().delete(row.id)
                    android.util.Log.w(
                        "OFFLINE_SYNC",
                        "discarded outbox row ${row.clientUuid} (${row.entityType}/${row.businessKey})"
                    )
                    runOnUiThread { refresh() }
                }
            }
            .setNegativeButton("Keep", null)
            .show()
    }

    // ── Adapter ─────────────────────────────────────────────────────────────

    private inner class QueueAdapter : RecyclerView.Adapter<QueueAdapter.Holder>() {

        private var items: List<OutboxEntity> = emptyList()

        fun submit(rows: List<OutboxEntity>) {
            items = rows
            notifyDataSetChanged()
        }

        inner class Holder(val row: ItemSyncRowBinding) : RecyclerView.ViewHolder(row.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemSyncRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = items[position]
            val view = holder.row

            view.tvEntity.text = item.entityType.replace('_', ' ')
            view.tvBusinessKey.text = item.businessKey
            view.tvMeta.text = buildString {
                append("captured ").append(stamp.format(Date(item.capturedAt)))
                if (item.attemptCount > 0) append("  ·  ${item.attemptCount} attempt(s)")
                if (item.attachmentPath != null) append("  ·  photo attached")
                if (item.strictOrder) append("  ·  ordered")
            }

            view.tvStatus.text = when (item.status) {
                OutboxStatus.CONFLICT -> "NEEDS ATTENTION"
                else -> item.status
            }
            view.tvStatus.setBackgroundColor(
                when (item.status) {
                    OutboxStatus.SYNCED -> 0xFF2E7D32.toInt()
                    OutboxStatus.PENDING, OutboxStatus.SENDING -> 0xFF1565C0.toInt()
                    OutboxStatus.FAILED -> 0xFFEF6C00.toInt()
                    else -> 0xFFB71C1C.toInt()
                }
            )

            val error = item.lastError
            view.tvError.visibility = if (error.isNullOrBlank()) View.GONE else View.VISIBLE
            view.tvError.text = error.orEmpty()

            val actionable = item.status == OutboxStatus.FAILED || item.status == OutboxStatus.CONFLICT
            view.rowActions.visibility = if (actionable) View.VISIBLE else View.GONE
            view.btnRetry.setOnClickListener {
                thread {
                    HrmsDatabase.get(this@SyncCenterActivity).outbox().retry(item.id)
                    runOnUiThread {
                        SyncEngine.requestPush(this@SyncCenterActivity, expedited = true)
                        refresh()
                    }
                }
            }
            view.btnDiscard.setOnClickListener { confirmDiscard(item) }
        }
    }
}
