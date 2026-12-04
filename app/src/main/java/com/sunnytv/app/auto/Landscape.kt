package com.sunnytv.app.auto

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.Surface
import com.sunnytv.app.install.Adb
import com.sunnytv.app.install.PairingService
import kotlin.concurrent.thread

/**
 * Turns the phone sideways while mirroring, so its picture is as wide as the car
 * screen. The phone's own rotation settings are saved first and put back on stop.
 */
object Landscape {
    private const val KEY_WANTED = "landscape"
    private const val KEY_AUTO = "rot_saved_auto"
    private const val KEY_USER = "rot_saved_user"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("sunnytv", Context.MODE_PRIVATE)

    fun wanted(ctx: Context) = prefs(ctx).getBoolean(KEY_WANTED, true)
    fun setWanted(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean(KEY_WANTED, on).apply()

    /** Allowed to change rotation: the "Modify system settings" grant, or a paired Wireless debugging link. */
    fun canApply(ctx: Context) = Settings.System.canWrite(ctx) || PairingService.isPaired(ctx)

    fun grantIntent(ctx: Context) = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${ctx.packageName}"))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun apply(ctx: Context) {
        if (!wanted(ctx) || !canApply(ctx)) return
        val p = prefs(ctx)
        if (!p.contains(KEY_AUTO)) {
            val cr = ctx.contentResolver
            p.edit()
                .putInt(KEY_AUTO, Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1))
                .putInt(KEY_USER, Settings.System.getInt(cr, Settings.System.USER_ROTATION, Surface.ROTATION_0))
                .apply()
        }
        set(ctx, auto = 0, user = Surface.ROTATION_90)
    }

    /** Puts the phone's rotation back the way it was. Safe to call any time. */
    fun restore(ctx: Context) {
        val p = prefs(ctx)
        if (!p.contains(KEY_AUTO)) return
        val auto = p.getInt(KEY_AUTO, 1)
        val user = p.getInt(KEY_USER, Surface.ROTATION_0)
        p.edit().remove(KEY_AUTO).remove(KEY_USER).apply()
        set(ctx, auto, user)
    }

    private fun set(ctx: Context, auto: Int, user: Int) {
        if (Settings.System.canWrite(ctx)) {
            runCatching {
                val cr = ctx.contentResolver
                Settings.System.putInt(cr, Settings.System.USER_ROTATION, user)
                Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, auto)
            }
        } else if (PairingService.isPaired(ctx)) {
            val app = ctx.applicationContext
            thread(name = "sunny-rotate") {
                Adb.shell(app, "settings put system user_rotation $user; settings put system accelerometer_rotation $auto")
            }
        }
    }
}
