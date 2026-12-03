package com.sunnytv.app.privacy

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process

/**
 * Watches which app is on top of the phone while casting.
 * Needs the user to allow Usage access once. Without it, chat blocking is off
 * and the app says so on the home screen.
 */
class ForegroundWatcher(
    private val context: Context,
    private val onChange: (packageName: String?) -> Unit,
) {
    private val usm = context.getSystemService(UsageStatsManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var last: String? = null
    private var since = System.currentTimeMillis() - 10_000

    private val tick = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            val events = usm.queryEvents(since, now)
            val e = UsageEvents.Event()
            var top: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED) top = e.packageName
            }
            since = now - 1_000
            if (top != null && top != last) { last = top; onChange(top) }
            handler.postDelayed(this, 500)
        }
    }

    fun start() { if (hasAccess(context)) handler.post(tick) }
    fun stop() = handler.removeCallbacks(tick)

    companion object {
        fun hasAccess(context: Context): Boolean {
            val ops = context.getSystemService(AppOpsManager::class.java)
            val mode = ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
            return mode == AppOpsManager.MODE_ALLOWED
        }
    }
}
