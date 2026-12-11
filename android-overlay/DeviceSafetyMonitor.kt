package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.Handler
import android.os.Looper

/** Start and close on Main; owner must close when recording scope ends. */
class DeviceSafetyMonitor(context: Context, private val onUpdate: (Int?, Int?, SafetyAction) -> Unit) : AutoCloseable {
    private val app = context.applicationContext
    private val power = app.getSystemService(PowerManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private var battery: Int? = null
    private var thermal: Int? = null
    private fun publish() {
        if (running) onUpdate(battery, thermal, RecordingSafety.evaluate(battery, thermal))
    }
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            battery = if (scale > 0 && level in 0..scale) (level.toLong()*100/scale).toInt() else null
            publish()
        }
    }
    private var removeThermal: (() -> Unit)? = null
    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (running) return
        running = true
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        try {
            if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else app.registerReceiver(receiver, filter)
        } catch (e: RuntimeException) {
            running = false
            throw e
        }
        if (Build.VERSION.SDK_INT >= 29 && power != null) {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                thermal = status
                publish()
            }
            try {
                power.addThermalStatusListener({ task -> main.post(task) }, listener)
                removeThermal = { power.removeThermalStatusListener(listener) }
                thermal = power.currentThermalStatus
            } catch (_: RuntimeException) { thermal = null }
        }
        publish()
    }
    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!running) return
        running = false
        try { app.unregisterReceiver(receiver) } finally {
            removeThermal?.invoke()
            removeThermal = null
            battery = null
            thermal = null
        }
    }
}
