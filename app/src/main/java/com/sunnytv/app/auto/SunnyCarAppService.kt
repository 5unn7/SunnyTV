package com.sunnytv.app.auto

import android.content.Intent
import android.content.res.Configuration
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

    /*
     * Any Android Auto build may connect. The sample allowlist only knows the host
     * signatures that shipped with this library version, so a newer Android Auto could
     * be turned away. SunnyTV is sideloaded, never on Play, so there is nothing to gain.
     */
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = object : Session() {
        private var screen: CarScreen? = null

        // One screen: the home, which turns into whatever is playing and back.
        override fun onCreateScreen(intent: Intent): Screen = CarScreen(carContext).also { screen = it }

        override fun onCarConfigurationChanged(newConfiguration: Configuration) {
            screen?.onDarkModeChanged()
        }
    }
}
