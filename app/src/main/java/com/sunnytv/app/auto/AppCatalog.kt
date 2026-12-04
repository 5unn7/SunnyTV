package com.sunnytv.app.auto

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import com.sunnytv.app.privacy.MessagingApps

/** Apps that can open on the car screen. Chat apps are never offered. Video apps come first. */
object AppCatalog {
    class Entry(val label: String, val component: String, val packageName: String, val icon: Bitmap)

    private val video = listOf(
        "com.google.android.youtube", "com.google.android.apps.youtube.music", "com.netflix.mediaclient",
        "com.amazon.avod.thirdpartyclient", "com.disney.disneyplus", "com.wbd.stream", "com.hbo.hbonow",
        "tv.twitch.android.app", "com.plexapp.android", "org.videolan.vlc", "com.tubitv",
        "com.crunchyroll.crunchyroid", "com.google.android.videos", "com.spotify.music",
        "com.apple.atve.androidtv.appletv", "com.hulu.plus", "com.peacocktv.peacockandroid",
        "com.cbs.app", "com.zee5.android", "in.startv.hotstar", "com.jio.media.ondemand",
    )

    fun load(ctx: Context, iconPx: Int): List<Entry> {
        val pm = ctx.packageManager
        val chats = MessagingApps(ctx)
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        return pm.queryIntentActivities(launcher, 0)
            .filter { it.activityInfo.packageName != ctx.packageName && !chats.isMessaging(it.activityInfo.packageName) }
            .map {
                val pkg = it.activityInfo.packageName
                Entry(it.loadLabel(pm).toString(), "$pkg/${it.activityInfo.name}", pkg,
                    it.loadIcon(pm).toBitmap(iconPx, iconPx))
            }
            .distinctBy { it.component }
            .sortedWith(compareBy<Entry>({ e -> video.indexOf(e.packageName).let { if (it < 0) Int.MAX_VALUE else it } },
                { it.label.lowercase() }))
    }
}
