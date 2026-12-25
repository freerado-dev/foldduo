package com.duoopen

import android.app.Application
import com.duoopen.fold.HingeProfile
import com.duoopen.settings.DuoSettings
import org.lsposed.hiddenapibypass.HiddenApiBypass

class DuoApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        DuoSettings.init(this)
        HingeProfile.init(this)
        // The system's fold posture (DeviceStateFeed) sits behind a hidden API.
        runCatching { HiddenApiBypass.addHiddenApiExemptions("Landroid/hardware/devicestate/") }
    }
}
