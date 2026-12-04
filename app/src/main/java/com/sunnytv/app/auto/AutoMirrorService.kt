package com.sunnytv.app.auto

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import com.sunnytv.app.privacy.ForegroundWatcher
import com.sunnytv.app.privacy.MessagingApps

/**
 * Holds the phone's screen-capture permission while casting to Android Auto,
 * and enforces privacy: chat apps pause the car screen, and in whole-screen
 * mode, optional Do Not Disturb keeps notifications off the car.
 */
class AutoMirrorService : Service() {

    private var watcher: ForegroundWatcher? = null
    private var savedFilter: Int? = null
    private var wholeScreen = true
    private var topIsChat = false
    private var sharedVisible = true

    private fun evaluate() = ProjectionHolder.setPaused(topIsChat && (wholeScreen || sharedVisible))

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (intent?.action == ACTION_MUTE) {
            if (ProjectionHolder.isCapturing) {
                if (intent.getBooleanExtra(EXTRA_MUTE, false)) silenceNotifications() else restoreNotifications()
            }
            return START_NOT_STICKY
        }
        startForegroundNotice()
        CarPlayer.init(this)

        val resultCode = intent!!.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)!!
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)!!
        wholeScreen = intent.getBooleanExtra(EXTRA_WHOLE_SCREEN, false)
        topIsChat = false
        sharedVisible = true
        val mute = intent.getBooleanExtra(EXTRA_MUTE, false)

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val projection = mpm.getMediaProjection(resultCode, data)
        projection.registerCallback(object : MediaProjection.Callback() {
            // Only the live session may stop the service; an older, replaced one is ignored.
            override fun onStop() { if (ProjectionHolder.isCurrent(projection)) stopSelf() }

            // Android 14+: the shared app was covered or closed on the phone.
            override fun onCapturedContentVisibilityChanged(isVisible: Boolean) {
                sharedVisible = isVisible
                evaluate()
            }
        }, null)
        ProjectionHolder.setProjection(projection)
        Landscape.apply(this)

        if (mute) silenceNotifications()

        // Whole screen: any chat app on top pauses the car. One app: only that app is
        // ever captured, so the car keeps playing while you use other apps, and pauses
        // only if the shared app itself is a chat app.
        val chats = MessagingApps(this)
        watcher?.stop()
        watcher = ForegroundWatcher(this) { top ->
            topIsChat = chats.isMessaging(top)
            evaluate()
        }.also { it.start() }
        return START_NOT_STICKY
    }

    /** Optional, whole-screen only: Do Not Disturb while casting, restored on stop. */
    private fun silenceNotifications() {
        val nm = getSystemService(NotificationManager::class.java)
        if (!nm.isNotificationPolicyAccessGranted) return
        if (savedFilter == null) savedFilter = nm.currentInterruptionFilter
        nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
    }

    private fun restoreNotifications() {
        val nm = getSystemService(NotificationManager::class.java)
        val f = savedFilter ?: return
        if (nm.isNotificationPolicyAccessGranted) nm.setInterruptionFilter(f)
        savedFilter = null
    }

    private fun startForegroundNotice() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Casting", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AutoMirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Casting to your car")
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIF_ID, n)
    }

    override fun onDestroy() {
        watcher?.stop()
        restoreNotifications()
        Landscape.restore(this)
        ProjectionHolder.setProjection(null)
        running = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "casting_auto"
        private const val NOTIF_ID = 2
        const val ACTION_STOP = "com.sunnytv.app.AUTO_STOP"
        private const val ACTION_MUTE = "com.sunnytv.app.AUTO_MUTE"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_DATA = "data"
        private const val EXTRA_WHOLE_SCREEN = "wholeScreen"
        private const val EXTRA_MUTE = "mute"

        @Volatile var running = false
            private set

        fun start(ctx: Context, resultCode: Int, data: Intent, wholeScreen: Boolean, mute: Boolean) {
            running = true
            ctx.startForegroundService(
                Intent(ctx, AutoMirrorService::class.java)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_DATA, data)
                    .putExtra(EXTRA_WHOLE_SCREEN, wholeScreen)
                    .putExtra(EXTRA_MUTE, mute)
            )
        }

        /** Turn Do Not Disturb on or off during a running cast. */
        fun setMute(ctx: Context, on: Boolean) {
            if (!running) return
            ctx.startService(Intent(ctx, AutoMirrorService::class.java)
                .setAction(ACTION_MUTE).putExtra(EXTRA_MUTE, on))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AutoMirrorService::class.java).setAction(ACTION_STOP))
        }
    }
}
