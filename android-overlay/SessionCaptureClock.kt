package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import android.os.SystemClock

/** One instance per acknowledged recording session, shared by camera and microphone. */
class SessionCaptureClock(private val originNs: Long = SystemClock.elapsedRealtimeNanos()) {
    fun timestampUs(captureNs: Long = SystemClock.elapsedRealtimeNanos()): Long {
        require(captureNs >= originNs)
        return (captureNs - originNs) / 1000L
    }
}
