package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import android.content.Context
import android.os.SystemClock
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.DeviceSafetyMonitor
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.SafetyAction
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingSettings
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread owned. Never automatically resumes a recording after disconnect. */
class RemoteVideoCapture(private val context: Context, private val scope: CoroutineScope,
    private val audioManager: com.meta.wearable.dat.externalsampleapps.cameraaccess.audio.AudioStreamManager,
    private val microphoneBusy: () -> Boolean) {
    private val mutableStatus = MutableStateFlow("Remote recording off")
    val status = mutableStatus.asStateFlow()
    private var connection: MediaConnectionController? = null
    private var watcher: Job? = null
    private var requested = false
    private var audioEnabled = false
    private var ownsMic = false
    private var audioSamples = 0L
    private var audioOffsetUs = 0L
    private var audioWatch: Job? = null
    val microphoneReserved get() = audioEnabled && connection != null
    private var recording = false
    private var origin = 0L
    private var lastFrame = -100000L

    private var safety = SafetyAction.NORMAL
    private var cameraActive = false
    private var autoAttempted = false
    private val monitor = DeviceSafetyMonitor(context) { _, _, action ->
        safety = action
        if (action == SafetyAction.STOP && connection != null) {
            finish()
            mutableStatus.value = "Recording stopped: phone battery or temperature"
        } else if (action == SafetyAction.WARN && recording) {
            mutableStatus.value = "Remote recording active · battery/thermal warning"
        }
    }

    fun cameraStarted() {
        if (cameraActive) return
        cameraActive = true
        autoAttempted = false
        try { monitor.start() } catch (_: RuntimeException) {
            safety = SafetyAction.STOP
            mutableStatus.value = "Device safety monitoring unavailable"
        }
    }

    fun cameraStopped() {
        cameraActive = false
        stop()
        monitor.close()
    }

    fun start() {
        if (!cameraActive || safety == SafetyAction.STOP) {
            mutableStatus.value = "Recording unavailable: camera or device safety"
            return
        }
        if (connection != null) return
        val profile = ServerProfiles(context).selected()
        if (profile == null) { mutableStatus.value = "Select a remote server first"; return }
        val token = runCatching { ServerCredentials(context).load(profile.id) }.getOrNull()
        if (token == null) { mutableStatus.value = "Server credentials unavailable"; return }
        audioEnabled = com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingAudioSettings(context).enabled()
        if (audioEnabled && (microphoneBusy() || audioManager.isRecording.value || !audioManager.hasRecordingPermission())) {
            mutableStatus.value = "Audio unavailable: disable existing mic mode or grant permission"
            return
        }
        requested = true
        val controller = MediaConnectionController(scope, profile.baseUrl, token) { event ->
            when (event.optString("type")) {
                "record.started" -> {
                    if (requested) {
                        origin = SystemClock.elapsedRealtimeNanos()
                        lastFrame = -100000L
                        recording = true
                        mutableStatus.value = "Remote recording active"
                        if (audioEnabled) startAudio()
                    }
                }
                "record.stopped" -> {
                    stop()
                    mutableStatus.value = "Remote recording stopped"
                }
            }
        }
        connection = controller
        mutableStatus.value = "Connecting to " + profile.name
        controller.start()
        watcher = scope.launch {
            var started = false
            controller.state.collect { state ->
                when (state) {
                    MediaConnectionController.State.READY -> if (!started && requested) {
                        started = true
                        if (!controller.startTimestampedRecording(audio = audioEnabled)) stop()
                        else mutableStatus.value = "Starting remote recording"
                    }
                    MediaConnectionController.State.RETRYING, MediaConnectionController.State.BLOCKED -> {
                        stop()
                        mutableStatus.value = "Remote recording interrupted"
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun startAudio() {
        val owner = connection ?: return
        audioSamples = 0
        audioOffsetUs = (SystemClock.elapsedRealtimeNanos() - origin) / 1000
        ownsMic = audioManager.startRecording { chunk ->
            scope.launch(Dispatchers.Main.immediate) {
                if (!recording || !ownsMic || connection !== owner) return@launch
                if (chunk.size !in 2..48000 || chunk.size % 2 != 0) {
                    finish()
                    mutableStatus.value = "Invalid microphone packet"
                    return@launch
                }
                val timestamp = audioOffsetUs + audioSamples * 1000000L / 24000
                audioSamples += chunk.size / 2
                if (!owner.sendTimestampedAudio(timestamp, chunk)) {
                    finish()
                    mutableStatus.value = "Audio transport interrupted"
                }
            }
        }
        if (!ownsMic) {
            finish()
            mutableStatus.value = "Microphone could not start"
        } else {
            audioWatch = scope.launch {
                audioManager.isRecording.collect { active ->
                    if (!active && ownsMic) {
                        finish()
                        mutableStatus.value = "Microphone interrupted"
                    }
                }
            }
        }
    }

    private fun releaseAudio() {
        audioWatch?.cancel()
        audioWatch = null
        if (ownsMic) {
            ownsMic = false
            audioManager.stopRecording()
        }
    }

    fun frame(jpeg: ByteArray, width: Int, height: Int) {
        if (cameraActive && !autoAttempted) {
            autoAttempted = true
            if (RecordingSettings(context).autoRecord.value) start()
        }
        if (!recording || jpeg.size !in 4..2097140 || width.toLong() * height > 2100000) return
        val timestamp = (SystemClock.elapsedRealtimeNanos() - origin) / 1000
        if (timestamp - lastFrame < 100000) return
        lastFrame = timestamp
        connection?.sendTimestampedFrame(timestamp, jpeg)
    }

    fun finish() {
        if (!recording) { stop(); return }
        requested = false
        recording = false
        releaseAudio()
        mutableStatus.value = "Finalizing remote recording"
        if (connection?.stopRecording() != true) { stop(); return }
        val finishing = connection
        scope.launch { delay(15000); if (!requested && connection === finishing) stop() }
    }

    fun stop() {
        requested = false
        recording = false
        releaseAudio()
        watcher?.cancel()
        watcher = null
        val old = connection
        connection = null
        old?.stop()
        mutableStatus.value = "Remote recording off"
    }
}
