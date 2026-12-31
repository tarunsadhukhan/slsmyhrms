package com.example.slsHrms

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import com.example.slsHrms.face.FaceGallery
import com.example.slsHrms.local.HrmsDatabase
import com.example.slsHrms.local.SyncKeys
import com.example.slsHrms.permissions.PermissionManager
import com.example.slsHrms.sync.Connectivity
import com.example.slsHrms.sync.OfflineBanner
import com.example.slsHrms.sync.SyncEngine

/**
 * Process-wide wiring for offline-first: schedule the sync workers, react to the
 * network coming back, and keep the permission cache fresh while online.
 */
class HrmsApp : Application() {

    private var startedActivities = 0

    override fun onCreate() {
        super.onCreate()

        SyncEngine.schedulePeriodic(this)
        Connectivity.observe(this) { onNetworkAvailable() }

        registerActivityLifecycleCallbacks(object : ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities++ == 0) {
                    onForeground()
                    // Every open (cold start or back from recents, on any screen)
                    // asks the server for a newer APK.
                    AppUpdater.check(activity)
                }
            }

            override fun onActivityStopped(activity: Activity) {
                if (startedActivities > 0) startedActivities--
            }

            // The offline strip is installed here, so no screen had to change.
            override fun onActivityResumed(a: Activity) {
                OfflineBanner.attach(a)
                AppUpdater.resumePendingInstall(a)   // back from "Install unknown apps"
            }
            override fun onActivityPaused(a: Activity) = OfflineBanner.detach(a)

            override fun onActivityCreated(a: Activity, b: Bundle?) = Unit
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            override fun onActivityDestroyed(a: Activity) = Unit
        })
    }

    /** App came to the foreground: drain the queue and refresh what is stale. */
    private fun onForeground() {
        SyncEngine.requestPush(this)
        SyncEngine.refreshServerTimeAndConfig(this)
        refreshPermissions()
        val branch = ActiveBranch.get(this)
        if (branch > 0 && Connectivity.isOnline(this)) {
            SyncEngine.requestFacePull(this, branch)
        }
    }

    private fun onNetworkAvailable() {
        SyncEngine.refreshServerTimeAndConfig(this)
        SyncEngine.onOnline(this, ActiveBranch.get(this))
        refreshPermissions()
    }

    /**
     * Permissions are the one cached thing where staleness is a security issue,
     * so they are re-pulled on every foreground and every reconnect. The
     * staleness ladder in PermissionManager decides what to do when that fails.
     */
    private fun refreshPermissions() {
        if (!Connectivity.isOnline(this)) return
        val userId = getSharedPreferences("LoginPrefs", Context.MODE_PRIVATE)
            .getInt("user_id", 0)
        if (userId <= 0) return
        PermissionManager.refresh(this, userId) { ok ->
            if (ok) {
                SyncEngine.putState(
                    this, SyncKeys.PERMISSIONS_CHECKED_AT,
                    System.currentTimeMillis().toString()
                )
            }
        }
    }
}

/**
 * The branch the operator is working in, persisted so the background workers
 * know which gallery and which masters to keep fresh.
 */
object ActiveBranch {

    private const val PREFS = "LoginPrefs"
    private const val KEY = "active_branch_id"
    private const val KEY_COMPANY = "active_company_id"

    fun get(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY, 0)

    /**
     * The company the operator is working in. Needed because the attendance
     * screen asks for departments as `?co_id=..&branch_id=..` — a different URL
     * from `?branch_id=..`, and therefore a different cache entry. The download
     * has to request the exact URL the screen will, or it warms the wrong key.
     */
    fun getCompany(context: Context): Int =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_COMPANY, 0)

    fun setCompany(context: Context, companyId: Int) {
        if (companyId <= 0 || companyId == getCompany(context)) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_COMPANY, companyId).apply()
    }

    /** Called when the dashboard's branch spinner settles on a branch. */
    fun set(context: Context, branchId: Int) {
        if (branchId <= 0 || branchId == get(context)) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY, branchId).apply()
        // A different branch means a different face gallery and different
        // masters. The outbox is deliberately untouched — it may still hold
        // unsent punches for the branch we are leaving.
        FaceGallery.invalidate()
        com.example.slsHrms.sync.OfflineEmployees.invalidate()
        HrmsDatabase.wipeCaches(context)   // self-threading; called from the UI
        SyncEngine.onOnline(context, branchId)
    }
}
