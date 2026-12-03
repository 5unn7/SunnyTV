package com.sunnytv.app

import android.app.Application
import android.content.Context
import android.os.Build
import org.lsposed.hiddenapibypass.HiddenApiBypass

class SunnyApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // The built-in ADB pairing uses the platform's Conscrypt, which hides the TLS
        // keying-material API that ADB pairing needs.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) HiddenApiBypass.addHiddenApiExemptions("L")
    }
}
