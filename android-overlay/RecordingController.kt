package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Main-thread controller. Transport callbacks must be dispatched to Main. */
class RecordingController(
    private val start: () -> Boolean,
    private val stop: () -> Boolean,
    private val onFinalized: (String) -> Unit
) {
    enum class State { IDLE, STARTING, RECORDING, STOPPING, INTERRUPTED, ERROR }
    private val mutableState = MutableStateFlow(State.IDLE)
    val state = mutableState.asStateFlow()
    private var camera = false
    private var connected = false
    private var automatic = false
    private var manual = false
    private var suppressed = false
    private var safetyBlocked = false
    fun safetyChanged(action: SafetyAction) {
        safetyBlocked = action == SafetyAction.STOP
        if (safetyBlocked) { manual = false; suppressed = true }
        reconcile()
    }
    private var activeId: String? = null

    fun cameraChanged(active: Boolean) {
        if (camera != active) {
            camera = active
            if (!active) manual = false
            else suppressed = false
        }
        reconcile()
    }

    fun connectionChanged(ready: Boolean) {
        if (connected && !ready) {
            if (mutableState.value in listOf(State.STARTING, State.RECORDING, State.STOPPING))
                mutableState.value = State.INTERRUPTED
            activeId = null
            manual = false
            suppressed = true
        }
        connected = ready
        if (ready && mutableState.value == State.INTERRUPTED) mutableState.value = State.IDLE
        reconcile()
    }

    fun automaticChanged(enabled: Boolean) {
        if (enabled && !automatic) suppressed = false
        automatic = enabled
        reconcile()
    }

    fun manualStart() {
        if (!camera || !connected || safetyBlocked) return
        manual = true
        suppressed = false
        if (mutableState.value == State.ERROR) mutableState.value = State.IDLE
        reconcile()
    }

    fun manualStop() {
        manual = false
        suppressed = true
        reconcile()
    }

    private fun reconcile() {
        if (!connected) return
        val wanted = camera && !safetyBlocked && !suppressed && (automatic || manual)
        when (mutableState.value) {
            State.IDLE -> if (wanted) mutableState.value = if (start()) State.STARTING else State.ERROR
            State.RECORDING -> if (!wanted) mutableState.value = if (stop()) State.STOPPING else State.ERROR
            else -> Unit
        }
    }

    fun event(event: JSONObject) {
        if (!connected) return
        when (event.optString("type")) {
            "record.started" -> if (mutableState.value == State.STARTING) {
                val id = event.optString("id")
                if (id.isBlank()) { mutableState.value = State.ERROR; return }
                activeId = id
                mutableState.value = State.RECORDING
                reconcile()
            }
            "record.stopped" -> if (mutableState.value in listOf(State.STOPPING, State.RECORDING) &&
                activeId != null && event.optString("id") == activeId) {
                val segments = event.optJSONArray("segments")
                val ids = if (segments == null) listOf(checkNotNull(activeId)) else
                    (0 until segments.length()).mapNotNull { segments.optJSONObject(it)?.optString("id")?.takeIf { id -> id.isNotBlank() } }
                if (mutableState.value == State.RECORDING) { suppressed = true; manual = false }
                activeId = null
                mutableState.value = State.IDLE
                ids.forEach(onFinalized)
                reconcile()
            }
        }
    }
}
