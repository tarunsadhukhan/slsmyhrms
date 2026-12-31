package com.example.slsHrms.sync

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.example.slsHrms.SyncCenterActivity
import kotlin.concurrent.thread

/**
 * The one visible change offline mode makes: a thin strip saying what is not
 * uploaded yet. Tapping it opens the Sync Center.
 *
 * ponytail: attached by the Application to every activity as it resumes, so no
 * layout and no Activity anywhere had to change. It sits at the bottom rather
 * than the top precisely so it can never collide with an existing toolbar.
 */
object OfflineBanner {

    private const val TAG_ID = 0x0FF1CE01
    private const val REFRESH_MS = 4000L

    /** Android's minimum touch-target size. */
    private const val MIN_TOUCH_DP = 48

    /** Screens that own the whole window; a strip there is noise, not help. */
    private val SKIP = setOf("LoginActivity", "FaceValidateActivity", "SyncCenterActivity")

    /**
     * Screens that keep the strip even when all is well. It is the only way into
     * the Sync Center, so it has to be visible exactly where the operator works:
     * the dashboard and the two screens that run offline. Hiding it when the
     * queue is empty made Download/Upload unreachable until something went
     * wrong, which is precisely the wrong time to discover them.
     */
    private val ALWAYS = setOf(
        "DashboardActivity", "AttendanceActivity", "OnBoardingActivity"
    )

    /**
     * Screen -> the outbox entity type it writes. When an operator saves offline,
     * the summary list below cannot show the new row (it is served from the
     * cached GET), so the strip says how many of *this* screen's entries are
     * waiting — the "I can see my own entry" guarantee.
     *
     * Only two screens work offline, so only two are listed.
     */
    private val SCREEN_ENTITY = mapOf(
        "AttendanceActivity" to "mark_attendance",
        "OnBoardingActivity" to "onboarding_register_face"
    )

    /**
     * The screens that work offline. Everywhere else the strip says so plainly,
     * because those screens are online-only by design and an operator needs to
     * know that before they start typing.
     */
    private val OFFLINE_CAPABLE = SCREEN_ENTITY.keys

    private val asOfFormat = java.text.SimpleDateFormat("dd MMM HH:mm", java.util.Locale.getDefault())

    private val handler = Handler(Looper.getMainLooper())
    private val tickers = mutableMapOf<Activity, Runnable>()

    /** Each screen's own bottom padding, before we reserved room for the strip. */
    private val originalPadding = java.util.WeakHashMap<View, Int>()

    /**
     * Keep the strip from sitting ON TOP of the screen it belongs to.
     *
     * It is added to android.R.id.content, so it floats over the activity's own
     * layout and swallows touches meant for whatever is underneath. On the
     * attendance screen that was the Submit button — tapping Submit opened the
     * Sync Center instead of saving the punch.
     *
     * So the activity's content is padded by exactly the strip's height and lays
     * itself out above it. The strip is a sibling of that content, not a parent,
     * so padding it does not move the strip.
     */
    private fun reserveSpace(root: FrameLayout, banner: TextView) {
        val content = (0 until root.childCount)
            .map { root.getChildAt(it) }
            .firstOrNull { it !== banner } ?: return
        val original = originalPadding.getOrPut(content) { content.paddingBottom }
        val wanted =
            if (banner.visibility == View.VISIBLE) original + banner.height else original
        if (content.paddingBottom != wanted) {
            content.setPadding(
                content.paddingLeft, content.paddingTop, content.paddingRight, wanted
            )
        }
    }

    fun attach(activity: Activity) {
        if (activity.javaClass.simpleName in SKIP) return
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return

        val density = activity.resources.displayMetrics.density

        val banner = (root.findViewWithTag<TextView>(TAG_ID)) ?: TextView(activity).apply {
            tag = TAG_ID
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            setPadding(16, 10, 16, 10)
            // The strip is the only way into the Sync Center, so it has to be a
            // real touch target, not a 40 px sliver of text.
            minHeight = (MIN_TOUCH_DP * density).toInt()
            visibility = View.GONE
            setOnClickListener {
                activity.startActivity(Intent(activity, SyncCenterActivity::class.java))
            }
            root.addView(
                this,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM
                )
            )
            // targetSdk 35 on Android 15+ draws edge-to-edge, so a view pinned to
            // the bottom of the content frame lands UNDER the navigation bar.
            //
            // This must be a MARGIN, not bottom padding. Padding kept the view
            // itself full-height, so its lower half still overlapped the gesture
            // /nav region — the text was readable but a tap on the middle of the
            // strip went to the system, not to us, and opened the launcher. Only
            // the top ~40 px actually worked. A margin lifts the whole view clear
            // of the inset, so every pixel of it is ours.
            ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
                val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
                val lp = v.layoutParams as FrameLayout.LayoutParams
                if (lp.bottomMargin != bottom) {
                    lp.bottomMargin = bottom
                    v.layoutParams = lp
                }
                insets
            }
            ViewCompat.requestApplyInsets(this)
        }

        val tick = object : Runnable {
            override fun run() {
                update(activity, banner)
                handler.postDelayed(this, REFRESH_MS)
            }
        }
        tickers[activity]?.let { handler.removeCallbacks(it) }
        tickers[activity] = tick
        handler.post(tick)
    }

    fun detach(activity: Activity) {
        tickers.remove(activity)?.let { handler.removeCallbacks(it) }
    }

    private fun update(activity: Activity, banner: TextView) {
        if (activity.isFinishing || activity.isDestroyed) {
            detach(activity)
            return
        }
        thread {
            val online = Connectivity.isOnline(activity)
            val pending = runCatching { SyncEngine.pendingCount(activity) }.getOrDefault(0)
            val stuck = runCatching { SyncEngine.failedCount(activity) }.getOrDefault(0)
            val mine = SCREEN_ENTITY[activity.javaClass.simpleName]?.let { entity ->
                runCatching { SyncEngine.openCountFor(activity, entity) }.getOrDefault(0)
            } ?: 0
            val mineSuffix = if (mine > 0) " · $mine from this screen" else ""
            activity.runOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runOnUiThread
                when {
                    stuck > 0 -> {
                        banner.setBackgroundColor(0xFFB71C1C.toInt())
                        banner.text = "⚠ $stuck record(s) need attention · tap to open Sync Center"
                        banner.visibility = View.VISIBLE
                    }
                    !online -> {
                        val name = activity.javaClass.simpleName
                        banner.visibility = View.VISIBLE
                        if (name in OFFLINE_CAPABLE) {
                            val asOf = OfflineInterceptor.lastCachedDataAt
                                .takeIf { it > 0 }
                                ?.let { " · data as of ${asOfFormat.format(java.util.Date(it))}" }
                                .orEmpty()
                            banner.setBackgroundColor(0xFFEF6C00.toInt())
                            banner.text = "⚡ Offline · saving on this device" +
                                (if (pending > 0) " · $pending pending" else "") +
                                mineSuffix + asOf
                        } else if (name == "DashboardActivity") {
                            // The dashboard is a hub, not a dead end — point at
                            // what still works rather than implying nothing does.
                            banner.setBackgroundColor(0xFFEF6C00.toInt())
                            banner.text = "⚡ Offline · Attendance and Onboarding still work" +
                                (if (pending > 0) " · $pending pending" else "")
                        } else {
                            // Online-only screen. Say it before the operator
                            // fills the form and loses the typing on save.
                            banner.setBackgroundColor(0xFF616161.toInt())
                            banner.text = "⚡ Offline · this screen needs a connection" +
                                (if (pending > 0) " · $pending pending · tap for details" else "")
                        }
                    }
                    pending > 0 -> {
                        banner.setBackgroundColor(0xFF1565C0.toInt())
                        banner.text = "↑ Uploading $pending pending record(s)$mineSuffix"
                        banner.visibility = View.VISIBLE
                    }
                    activity.javaClass.simpleName in ALWAYS -> {
                        banner.setBackgroundColor(0xFF2E7D32.toInt())
                        banner.text = "✓ All synced · tap for Sync Center (Download / Upload)"
                        banner.visibility = View.VISIBLE
                    }
                    else -> banner.visibility = View.GONE
                }
                // After the strip has a height, push the screen's own content up
                // by exactly that much so nothing sits underneath it.
                banner.post {
                    val root = activity.findViewById<FrameLayout>(android.R.id.content)
                    if (root != null) reserveSpace(root, banner)
                }
            }
        }
    }
}
