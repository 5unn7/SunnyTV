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

/**
 * Holds the phone's screen-capture permission while mirroring to Android Auto.
 * Android requires screen capture to live in a mediaProjection foreground service.
 */
class AutoMirrorService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startForegroundNotice()

        val resultCode = intent!!.getIntExtra(EXTRA_RESULT_CODE, 0)
        val data: Intent = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)!!
        else @Suppress("DEPRECATION") intent.getParcelableExtra(EXTRA_DATA)!!

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val projection = mpm.getMediaProjection(resultCode, data)
        projection.registerCallback(object : MediaProjection.Callback() {
            // Only the live session may stop the service; an older, replaced one is ignored.
            override fun onStop() { if (ProjectionHolder.isCurrent(projection)) stopSelf() }
        }, null)
        ProjectionHolder.setProjection(projection)
        return START_NOT_STICKY
    }

    private fun startForegroundNotice() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Android Auto mirroring", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, AutoMirrorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("SunnyTV is mirroring to Android Auto")
            .setContentText("Use only when parked. Tap Stop to end.")
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NOTIF_ID, n)
    }

    override fun onDestroy() {
        ProjectionHolder.setProjection(null)
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "auto_mirroring"
        private const val NOTIF_ID = 2
        const val ACTION_STOP = "com.sunnytv.app.AUTO_STOP"
        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_DATA = "data"

        fun start(ctx: Context, resultCode: Int, data: Intent) {
            ctx.startForegroundService(
                Intent(ctx, AutoMirrorService::class.java)
                    .putExtra(EXTRA_RESULT_CODE, resultCode)
                    .putExtra(EXTRA_DATA, data)
            )
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, AutoMirrorService::class.java).setAction(ACTION_STOP))
        }
    }
}
