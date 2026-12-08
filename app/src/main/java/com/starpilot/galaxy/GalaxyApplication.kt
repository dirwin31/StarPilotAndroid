package com.starpilot.galaxy

import android.app.Application
import android.os.Build

class GalaxyApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        // Unit tests run under Robolectric, where system watchers and a log on disk only get in the way.
        if (Build.FINGERPRINT != "robolectric") DiagnosticMonitor.start(this)
    }
}
