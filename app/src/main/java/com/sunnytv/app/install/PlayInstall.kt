package com.sunnytv.app.install

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import java.io.File

/**
 * Android Auto (17.x) only lists Car App Library apps that Android records as installed
 * from Google Play: initiated by the system package installer, with Play as installer.
 * These helpers have the system installer (re)install SunnyTV with that record.
 * Approach from UnknownAuto (MIT), github.com/GitMag/UnknownAuto.
 */
object PlayInstall {
    const val VENDING = "com.android.vending"
    private const val GOOGLE_INSTALLER = "com.google.android.packageinstaller"
    private const val AOSP_INSTALLER = "com.android.packageinstaller"

    /** True when Android Auto should accept this install. */
    fun isMarked(ctx: Context): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 30) {
            val info = ctx.packageManager.getInstallSourceInfo(ctx.packageName)
            info.installingPackageName == VENDING &&
                info.initiatingPackageName.let { it == GOOGLE_INSTALLER || it == AOSP_INSTALLER || it == VENDING || isSystem(ctx, it) }
        } else {
            @Suppress("DEPRECATION")
            ctx.packageManager.getInstallerPackageName(ctx.packageName) == VENDING
        }
    }.getOrDefault(false)

    /** Copies the installed SunnyTV APK into the staging slot. */
    fun stageSelf(ctx: Context) = stage(ctx, File(ctx.applicationInfo.sourceDir))

    fun stage(ctx: Context, apk: File) {
        val out = File(ctx.cacheDir, ApkProvider.NAME)
        if (apk.canonicalPath != out.canonicalPath) apk.copyTo(out, overwrite = true)
    }

    private fun isSystem(ctx: Context, pkg: String?): Boolean = pkg != null && runCatching {
        ctx.packageManager.getApplicationInfo(pkg, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0
    }.getOrDefault(false)

    /** The system installer's entry activity: Google's, else AOSP's, else the phone maker's. */
    fun systemInstaller(ctx: Context): ComponentName? {
        val probe = Intent(Intent.ACTION_INSTALL_PACKAGE).setDataAndType(ApkProvider.uri(ctx.packageName), ApkProvider.MIME)
        return ctx.packageManager.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY)
            .filter { isSystem(ctx, it.activityInfo.packageName) }
            .minByOrNull {
                when (it.activityInfo.packageName) { GOOGLE_INSTALLER -> 0; AOSP_INSTALLER -> 1; else -> 2 }
            }?.let { ComponentName(it.activityInfo.packageName, it.activityInfo.name) }
    }

    /** The shell can't attach a grant to its intent, so grant the installers up front. */
    fun grant(ctx: Context) {
        val uri = ApkProvider.uri(ctx.packageName)
        listOf(GOOGLE_INSTALLER, AOSP_INSTALLER, VENDING, systemInstaller(ctx)?.packageName).filterNotNull().forEach {
            runCatching { ctx.grantUriPermission(it, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    /** Install launched by SunnyTV itself. Keeps the Play mark on some phones only. */
    fun appIntent(ctx: Context): Intent {
        grant(ctx)
        val uri = ApkProvider.uri(ctx.packageName)
        return Intent(Intent.ACTION_INSTALL_PACKAGE)
            .setDataAndType(uri, ApkProvider.MIME)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
            .putExtra(Intent.EXTRA_RETURN_RESULT, true)
            .putExtra("android.intent.extra.INSTALLER_PACKAGE_NAME", VENDING)
            .putExtra("android.content.pm.extra.VERIFICATION_INSTALLER_PACKAGE", VENDING)
            .putExtra("android.intent.extra.INSTALL_REASON", 1)
            .putExtra(Intent.EXTRA_REFERRER_NAME, "android-app://$VENDING")
            .putExtra(Intent.EXTRA_REFERRER, Uri.parse("android-app://$VENDING"))
            .putExtra("android.intent.extra.ORIGINATING_URI",
                Uri.parse("https://play.google.com/store/apps/details?id=${ctx.packageName}"))
            .apply {
                if (Build.VERSION.SDK_INT >= 34) putExtra("android.content.pm.extra.REQUEST_UPDATE_OWNERSHIP", true)
                systemInstaller(ctx)?.let { setPackage(it.packageName) }
            }
    }

    /**
     * Install launched as the shell user (over ADB). Android 15+ trusts the launcher here,
     * so the installer keeps Play as the installer name.
     */
    fun shellCommand(ctx: Context): String? {
        grant(ctx)
        val target = systemInstaller(ctx) ?: return null
        return listOf(
            "am", "start", "-n", target.flattenToString(),
            "-a", "android.intent.action.INSTALL_PACKAGE",
            "-d", ApkProvider.uri(ctx.packageName).toString(),
            "-t", ApkProvider.MIME,
            "--es", "android.intent.extra.INSTALLER_PACKAGE_NAME", VENDING,
            "--ez", "android.intent.extra.NOT_UNKNOWN_SOURCE", "true",
            "--ei", "android.intent.extra.INSTALL_REASON", "1",
            "--es", "android.intent.extra.REFERRER_NAME", "android-app://$VENDING",
        ).joinToString(" ") { "'" + it.replace("'", "'\\''") + "'" }
    }

    /** The shell route needs Android 15 or newer (older versions check the result target). */
    val shellSupported get() = Build.VERSION.SDK_INT >= 35
}
