package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.os.PowerManager

enum class SafetyAction { NORMAL, WARN, STOP }

object RecordingSafety {
    fun evaluate(batteryPercent: Int?, thermalStatus: Int?): SafetyAction {
        if ((batteryPercent != null && batteryPercent in 0..10) ||
            (thermalStatus != null && thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE))
            return SafetyAction.STOP
        if ((batteryPercent != null && batteryPercent in 11..20) ||
            (thermalStatus != null && thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE))
            return SafetyAction.WARN
        return SafetyAction.NORMAL
    }
}
