package com.sunnytv.app.auto

import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/**
 * Android Auto entry point. Sideloaded builds show up in Android Auto only after
 * the user turns on Android Auto developer settings and "Unknown sources".
 * Not for Google Play: Play does not allow phone mirroring in Android Auto.
 */
class SunnyCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator =
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }

    override fun onCreateSession(): Session = object : Session() {
        override fun onCreateScreen(intent: Intent): Screen {
            // Home first; straight to the car screen when something is already playing.
            val busy = CarApps.active || CarPlayer.nowPlaying != null || ProjectionHolder.isCapturing
            if (!busy) return HomeScreen(carContext)
            carContext.getCarService(androidx.car.app.ScreenManager::class.java).push(HomeScreen(carContext))
            return MirrorScreen(carContext)
        }
    }
}
