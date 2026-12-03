package com.sunnytv.app.update

import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Sideloaded builds update themselves from the latest GitHub release.
 * The release must carry an .apk signed with the same key as the installed app.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/5unn7/SunnyTV/releases/latest"

    data class Release(val version: String, val apkUrl: String)

    /** Network call: run off the main thread. Returns a release newer than [current], or null. */
    fun check(current: String): Release? = latest(current).getOrNull()

    /** Like [check], but a failed request is a failure instead of "up to date". */
    fun latest(current: String): Result<Release?> = runCatching {
        val conn = (URL(LATEST).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000; readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        conn.inputStream.bufferedReader().use { r ->
            val json = JSONObject(r.readText())
            val tag = json.getString("tag_name").removePrefix("v")
            val assets = json.getJSONArray("assets")
            val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") }
                ?.getString("browser_download_url") ?: return@use null
            if (isNewer(tag, current)) Release(tag, apk) else null
        }
    }

    fun isNewer(candidate: String, current: String): Boolean {
        fun parts(v: String) = v.split('.', '-').mapNotNull { it.toIntOrNull() }
        val a = parts(candidate); val b = parts(current)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }; val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** True when Android still needs the user to allow installs from SunnyTV. */
    fun needsInstallPermission(ctx: Context) = !ctx.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(ctx: Context) = ctx.startActivity(
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
    )

    /** Downloads the APK, then opens the system installer. */
    fun downloadAndInstall(ctx: Context, release: Release) {
        val app = ctx.applicationContext
        val dm = app.getSystemService(DownloadManager::class.java)
        val id = dm.enqueue(
            DownloadManager.Request(Uri.parse(release.apkUrl))
                .setTitle("SunnyTV ${release.version}")
                .setMimeType("application/vnd.android.package-archive")
                .setDestinationInExternalFilesDir(app, Environment.DIRECTORY_DOWNLOADS, "sunnytv-${release.version}.apk")
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
        )
        val done = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                app.unregisterReceiver(this)
                val uri = dm.getUriForDownloadedFile(id) ?: return
                app.startActivity(
                    Intent(Intent.ACTION_VIEW)
                        .setDataAndType(uri, "application/vnd.android.package-archive")
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(done, filter, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(done, filter)
    }
}
