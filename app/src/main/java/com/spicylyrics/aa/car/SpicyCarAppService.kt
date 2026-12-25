package com.spicylyrics.aa.car

import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator

/**
 * Android Auto CarAppService entry point.
 * Declares NAVIGATION category in AndroidManifest to gain access to a 60fps custom Surface
 * via NavigationTemplate + SurfaceCallback.
 */
class SpicyCarAppService : CarAppService() {

    override fun createHostValidator(): HostValidator {
        return if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            HostValidator.ALLOW_ALL_HOSTS_VALIDATOR
        } else {
            HostValidator.Builder(applicationContext)
                .addAllowedHosts(androidx.car.app.R.array.hosts_allowlist_sample)
                .build()
        }
    }

    override fun onCreateSession(): Session = SpicyCarSession()
}

class SpicyCarSession : Session() {
    override fun onCreateScreen(intent: Intent): Screen {
        return SpicyLyricsCarScreen(carContext)
    }
}
