package com.sunnytv.app.update

import android.content.Context
import android.content.Intent
import android.net.Uri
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

    /**
     * Downloads the APK into the app's own storage. Blocking: run off the main thread.
     * A plain download (no DownloadManager), so a failure is an exception, never silence.
     */
    fun download(ctx: Context, release: Release): java.io.File {
        val dir = java.io.File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = java.io.File(dir, "sunnytv-${release.version}.apk")
        var url = URL(release.apkUrl)
        repeat(5) {
            val c = (url.openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000; readTimeout = 30_000; instanceFollowRedirects = false
            }
            try {
                when (c.responseCode) {
                    in 300..399 -> { url = URL(url, c.getHeaderField("Location")); return@repeat }
                    200 -> {
                        c.inputStream.use { input -> file.outputStream().use { input.copyTo(it) } }
                        check(file.length() > 0) { "empty download" }
                        return file
                    }
                    else -> error("HTTP ${c.responseCode}")
                }
            } finally { c.disconnect() }
        }
        error("too many redirects")
    }
}
