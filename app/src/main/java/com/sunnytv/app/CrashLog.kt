package com.sunnytv.app

import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Keeps the last few errors on the phone so they can be shared from Settings. */
object CrashLog {
    private const val NAME = "crash.txt"
    private const val MAX_BYTES = 64 * 1024

    private fun file(ctx: Context) = File(ctx.applicationContext.filesDir, NAME)

    fun record(ctx: Context, t: Throwable) = runCatching {
        val f = file(ctx)
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val entry = "== $stamp, SunnyTV ${BuildConfig.VERSION_NAME}, ${Build.MANUFACTURER} ${Build.MODEL}, " +
            "Android ${Build.VERSION.RELEASE}\n${t.stackTraceToString()}\n"
        val old = if (f.exists()) f.readText() else ""
        f.writeText((old + entry).takeLast(MAX_BYTES))
    }

    /** A plain note, for steps that fail without a crash (for example the car screen helper). */
    fun note(ctx: Context, message: String) = record(ctx, NoteException(message))

    private class NoteException(message: String) : Exception(message) {
        override fun fillInStackTrace(): Throwable = this
    }

    fun has(ctx: Context) = file(ctx).let { it.exists() && it.length() > 0 }

    fun clear(ctx: Context) { file(ctx).delete() }

    fun share(ctx: Context) {
        val text = file(ctx).takeIf { it.exists() }?.readText() ?: return
        ctx.startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "SunnyTV error report")
                .putExtra(Intent.EXTRA_TEXT, text),
            "Send error report",
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Records any crash before the app dies, then lets Android handle it as usual. */
    fun install(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, t ->
            record(ctx, t)
            previous?.uncaughtException(thread, t)
        }
    }
}
