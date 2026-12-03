package com.sunnytv.app.install

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlin.concurrent.thread

/**
 * One-time pairing with Wireless debugging. The pairing code is typed into this
 * notification, so the "Pair with code" dialog stays open in Settings meanwhile.
 */
class PairingService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val code = intent?.let { RemoteInput.getResultsFromIntent(it)?.getCharSequence(KEY_CODE)?.toString() }
        if (code == null) {
            startForegroundCompat(ask("Enter the pairing code"))
            return START_NOT_STICKY
        }
        startForegroundCompat(note("Pairing…", ongoing = true))
        thread(name = "sunny-pair") {
            val ok = Adb.pair(this, code)
            if (ok) {
                getSharedPreferences("sunnytv", MODE_PRIVATE).edit().putBoolean("adb_paired", true).apply()
                state = State.Paired
                // Start the car screen helper now, while Wireless debugging is on.
                com.sunnytv.app.auto.CarApps.prepare(this)
                stopForeground(STOP_FOREGROUND_REMOVE)
                nm().notify(ID_DONE, note("Paired. Go back to SunnyTV.", ongoing = false))
                stopSelf()
            } else {
                state = State.Failed
                nm().notify(ID, ask("Code didn't work. Try again"))
            }
            listeners.forEach { it() }
        }
        return START_NOT_STICKY
    }

    private fun nm() = getSystemService(NotificationManager::class.java)

    private fun channel() = nm().createNotificationChannel(
        NotificationChannel(CHANNEL, "Android Auto setup", NotificationManager.IMPORTANCE_HIGH)
    )

    private fun ask(title: String): Notification {
        channel()
        val reply = PendingIntent.getService(
            this, 1, Intent(this, PairingService::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
        )
        val input = RemoteInput.Builder(KEY_CODE).setLabel("Pairing code").build()
        val action = Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this, com.sunnytv.app.R.drawable.ic_ms_cast), "Enter code", reply).addRemoteInput(input).build()
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(com.sunnytv.app.R.drawable.ic_ms_cast)
            .setContentTitle(title)
            .setContentText("Wireless debugging > Pair device with pairing code")
            .setOngoing(true)
            .addAction(action)
            .build()
    }

    private fun note(title: String, ongoing: Boolean) = Notification.Builder(this, CHANNEL)
        .also { channel() }
        .setSmallIcon(com.sunnytv.app.R.drawable.ic_ms_cast)
        .setContentTitle(title)
        .setOngoing(ongoing)
        .setAutoCancel(!ongoing)
        .build()

    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(ID, n)
    }

    enum class State { Idle, Waiting, Paired, Failed }

    companion object {
        private const val CHANNEL = "auto_setup"
        private const val KEY_CODE = "code"
        private const val ID = 31
        private const val ID_DONE = 32
        @Volatile var state = State.Idle
        val listeners = mutableListOf<() -> Unit>()

        fun start(ctx: Context) {
            state = State.Waiting
            ctx.startForegroundService(Intent(ctx, PairingService::class.java))
        }

        fun isPaired(ctx: Context) =
            ctx.getSharedPreferences("sunnytv", Context.MODE_PRIVATE).getBoolean("adb_paired", false)
    }
}
