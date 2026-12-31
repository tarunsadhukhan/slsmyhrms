package com.example.slsHrms.sync

import android.content.Context
import android.util.Log
import com.example.slsHrms.api.RetrofitClient

/**
 * Employee names for offline lookups, read from the cached `/employees`
 * response.
 *
 * This exists because [com.example.slsHrms.face.FaceGallery] cannot answer the
 * question. The gallery is built from `/sync/face-embeddings`, which returns
 * only people whose MobileFaceNet embedding has been backfilled on the server.
 * Until that one-off job runs the gallery is EMPTY — so every offline lookup
 * showed a bare employee code and no name, on every device, which is exactly
 * when the operator needs the name to know they typed the right code.
 *
 * ponytail: a map over the `/employees` response the download already put on
 * this device, not a second Room table mirroring the employee master. The data
 * is on disk either way; this only parses it.
 *
 * Ceiling: `/employees` is not branch-scoped, so a code duplicated across
 * branches resolves to whichever row is returned first. It is a display hint —
 * the server still validates the employee when the punch uploads.
 */
object OfflineEmployees {

    private const val TAG = "OFFLINE_SYNC"

    @Volatile
    private var byCode: Map<String, String>? = null

    /**
     * Name for [empCode], or null when the directory has never been downloaded.
     * Blocking: reads and parses the cached response, so never call it from the
     * UI thread.
     */
    fun nameFor(context: Context, empCode: String): String? =
        load(context)?.get(empCode.trim().uppercase())

    /**
     * The whole downloaded directory, or null when it has never been downloaded.
     *
     * The null case is what lets a caller tell "this code is wrong" from "I have
     * nothing to check it against" — two situations that need opposite answers:
     * reject the typo, but never block a punch just because the device has not
     * downloaded yet. Blocking; do not call on the UI thread.
     */
    fun directory(context: Context): Map<String, String>? = load(context)

    private fun load(context: Context): Map<String, String>? {
        byCode?.let { return it }
        return synchronized(this) {
            byCode ?: runCatching {
                val employees = RetrofitClient.getApiService(context)
                    .getEmployees(joined = 1).execute().body()?.employees.orEmpty()
                employees
                    .filter { it.empCode.isNotBlank() && it.name.isNotBlank() }
                    .associate { it.empCode.trim().uppercase() to it.name.trim() }
                    .also {
                        byCode = it
                        Log.i(TAG, "offline employee directory: ${it.size} names")
                    }
            }.getOrElse {
                // Offline with nothing cached yet: the caller keeps showing the
                // code alone rather than blocking the punch.
                Log.w(TAG, "offline employee directory unavailable: ${it.message}")
                null
            }
        }
    }

    /** Drop the parsed copy — on logout or a branch switch. */
    fun invalidate() {
        byCode = null
    }
}
