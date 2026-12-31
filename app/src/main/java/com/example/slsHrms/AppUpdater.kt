package com.example.slsHrms

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.example.slsHrms.api.ApiConfig
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-hosted update check. The backend serves <base-url>/apk/version.json
 * (written by the Gradle build next to the release APK):
 *   {"versionCode":40,"versionName":"1.39","apk":"VowHrms_v1.39.apk","force":false,"notes":""}
 * If versionCode is higher than the installed one, ask the user, download the APK
 * and hand it to the Android installer (Android always asks the user to confirm).
 */
object AppUpdater {

    private var pendingApk: File? = null   // waiting for "Install unknown apps" permission

    /** Called by HrmsApp each time the app comes to the foreground. */
    fun check(activity: Activity) {
        // Coming back from the "Install unknown apps" screen also counts as an
        // open; that download is already waiting to install, don't ask again.
        if (pendingApk != null) return
        val versionUrl = ApiConfig.getBaseUrl(activity) + "apk/version.json"
        Thread {
            val info = runCatching { JSONObject(get(URL(versionUrl)).bufferedReader().use { it.readText() }) }.getOrNull()
                ?: return@Thread   // server down / no file: just skip, never block the app
            val installed = PackageInfoCompat.getLongVersionCode(
                activity.packageManager.getPackageInfo(activity.packageName, 0))
            if (info.optLong("versionCode") <= installed) return@Thread
            val apkUrl = URL(URL(versionUrl), info.getString("apk"))   // relative to version.json
            activity.runOnUiThread { prompt(activity, info, apkUrl) }
        }.start()
    }

    /** Call from onResume: finishes an install that was waiting for the permission screen. */
    fun resumePendingInstall(activity: Activity) {
        val apk = pendingApk ?: return
        if (Build.VERSION.SDK_INT < 26 || activity.packageManager.canRequestPackageInstalls()) {
            pendingApk = null
            install(activity, apk)
        }
    }

    private fun prompt(activity: Activity, info: JSONObject, apkUrl: URL) {
        if (activity.isFinishing || activity.isDestroyed) return
        val force = info.optBoolean("force", false)
        AlertDialog.Builder(activity)
            .setTitle("Update available (v${info.optString("versionName")})")
            .setMessage(info.optString("notes").ifBlank { "A new version of the app is available." })
            .setCancelable(!force)
            .setPositiveButton("Update") { _, _ -> download(activity, apkUrl) }
            .apply { if (!force) setNegativeButton("Later", null) }
            .show()
    }

    private fun download(activity: Activity, apkUrl: URL) {
        val progress = AlertDialog.Builder(activity)
            .setMessage("Downloading update...")
            .setCancelable(false)
            .show()
        Thread {
            val apk = runCatching {
                val out = File(File(activity.cacheDir, "apk").apply { mkdirs() }, "update.apk")
                get(apkUrl).use { input -> out.outputStream().use { input.copyTo(it) } }
                out
            }.getOrNull()
            activity.runOnUiThread {
                progress.dismiss()
                if (apk == null) Toast.makeText(activity, "Update download failed", Toast.LENGTH_LONG).show()
                else install(activity, apk)
            }
        }.start()
    }

    private fun install(activity: Activity, apk: File) {
        // Android 8+: the user allows "Install unknown apps" for this app once.
        if (Build.VERSION.SDK_INT >= 26 && !activity.packageManager.canRequestPackageInstalls()) {
            pendingApk = apk
            Toast.makeText(activity, "Allow \"Install unknown apps\", then press Back", Toast.LENGTH_LONG).show()
            activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${activity.packageName}")))
            return
        }
        val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", apk)
        activity.startActivity(Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun get(url: URL) = (url.openConnection() as HttpURLConnection).run {
        connectTimeout = 10_000
        readTimeout = 60_000
        useCaches = false
        if (responseCode != 200) throw IllegalStateException("HTTP $responseCode for $url")
        inputStream
    }
}
