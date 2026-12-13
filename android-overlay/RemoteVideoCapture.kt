package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import android.content.Context
import android.os.SystemClock
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.DeviceSafetyMonitor
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.SafetyAction
import com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingSettings
import com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.MicOwner
import com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.MicOwnershipListener
import com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.MicRequestResult
import com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.MicSuspendReason
import com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.MicrophoneArbiter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Main-thread owned. Never automatically resumes a recording after disconnect.
 *
 * Recording audio goes through MicrophoneArbiter as MicOwner.RECORDING_AUDIO: requested before the recording
 * starts, released on every stop path. If it is denied, or the microphone fails, the recording continues
 * video-only and the status says why. While external use (e.g. a phone call) suspends it, capture stops and
 * video continues; no audio packets are sent, so the server fills the elapsed time with silence (time is never
 * compressed). Audio restarts after the suspension only if the recording is still active.
 */
class RemoteVideoCapture(private val context: Context, private val scope: CoroutineScope,
    private val audioManager: com.meta.wearable.dat.externalsampleapps.cameraaccess.audio.AudioStreamManager,
    private val microphoneBusy: () -> Boolean) {
    private val mutableStatus = MutableStateFlow("Remote recording off")
    val status = mutableStatus.asStateFlow()
    private var connection: MediaConnectionController? = null
    private var watcher: Job? = null
    private var requested = false
    /** record.start negotiated audio; RECORDING_AUDIO was granted for this recording. */
    private var audioEnabled = false
    /** RECORDING_AUDIO is held (active or suspended by external use). */
    private var micHeld = false
    private var audioSuspended = false
    /** Why audio is missing or paused, appended to the status. */
    private var audioNote: String? = null
    private var audioSession = 0
    private var captureGeneration = 0
    private var ownsMic = false
    private var audioSamples = 0L
    private var audioOffsetUs = 0L
    private var audioEndUs = 0L
    private var audioWatch: Job? = null
    val microphoneReserved get() = micHeld && connection != null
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
            mutableStatus.value = withAudioNote("Remote recording active · battery/thermal warning")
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
        audioEnabled = false
        audioSuspended = false
        audioNote = null
        if (com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingAudioSettings(context).enabled()) acquireMicrophone()
        requested = true
        val controller = MediaConnectionController(scope, profile.baseUrl, token) { event ->
            when (event.optString("type")) {
                "record.started" -> {
                    if (requested) {
                        origin = SystemClock.elapsedRealtimeNanos()
                        lastFrame = -100000L
                        audioEndUs = 0L
                        recording = true
                        if (audioEnabled && micHeld && !audioSuspended && !startAudio()) audioLost("microphone could not start")
                        mutableStatus.value = withAudioNote("Remote recording active")
                    }
                }
                "record.stopped" -> {
                    stop()
                    mutableStatus.value = "Remote recording stopped"
                }
            }
        }
        connection = controller
        mutableStatus.value = withAudioNote("Connecting to " + profile.name)
        controller.start()
        watcher = scope.launch {
            var started = false
            controller.state.collect { state ->
                when (state) {
                    MediaConnectionController.State.READY -> if (!started && requested) {
                        started = true
                        if (!controller.startTimestampedRecording(audio = audioEnabled)) stop()
                        else mutableStatus.value = withAudioNote("Starting remote recording")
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

    private fun withAudioNote(text: String) = audioNote?.let { "$text · $it" } ?: text

    /** Request RECORDING_AUDIO before anything opens AudioRecord. On denial the recording is video-only. */
    private fun acquireMicrophone() {
        val unavailable = when {
            !audioManager.hasRecordingPermission() -> "microphone permission not granted"
            microphoneBusy() || audioManager.isRecording.value -> "the microphone is in use by mic mode"
            else -> null
        }
        if (unavailable != null) {
            audioNote = "video only: $unavailable"
            return
        }
        MicrophoneArbiter.hold(context, MicrophoneArbiter.HOLD_RECORDING_AUDIO)
        val id = ++audioSession
        val ownership = MicrophoneArbiter.ownership
        ownership.setListener(MicOwner.RECORDING_AUDIO, ownershipListener(id))
        when (val result = ownership.request(MicOwner.RECORDING_AUDIO)) {
            is MicRequestResult.Granted -> {
                micHeld = true
                audioEnabled = true
            }
            is MicRequestResult.Denied -> {
                ownership.setListener(MicOwner.RECORDING_AUDIO, null)
                MicrophoneArbiter.release(MicrophoneArbiter.HOLD_RECORDING_AUDIO)
                audioNote = "video only: " + result.reason.message
            }
        }
    }

    private fun ownershipListener(id: Int) = object : MicOwnershipListener {
        // Arbiter callbacks may arrive on any thread; handle them on Main, in order.
        override fun onSuspended(owner: MicOwner, reason: MicSuspendReason, willResume: Boolean) {
            scope.launch(Dispatchers.Main) { if (id == audioSession && micHeld) suspendAudio(reason, willResume) }
        }

        override fun onResumed(owner: MicOwner) {
            scope.launch(Dispatchers.Main) { if (id == audioSession && micHeld) resumeAudio() }
        }
    }

    private fun suspendAudio(reason: MicSuspendReason, willResume: Boolean) {
        stopCapture()
        val text = MicrophoneArbiter.describe(reason)
        if (!willResume) {
            audioLost(text)
            return
        }
        audioSuspended = true
        audioNote = "audio paused ($text), video continues"
        if (recording) mutableStatus.value = withAudioNote("Remote recording active")
    }

    private fun resumeAudio() {
        audioSuspended = false
        if (!recording) {
            // Still connecting: record.started will start capture. Otherwise the recording is over.
            if (requested && connection != null) audioNote = null else releaseMicrophone()
            return
        }
        if (startAudio()) {
            audioNote = null
            mutableStatus.value = withAudioNote("Remote recording active")
        } else {
            audioLost("microphone could not restart")
        }
    }

    /** Give up on audio for the rest of this recording; video continues. */
    private fun audioLost(reason: String) {
        releaseMicrophone()
        audioNote = "video only: $reason"
        if (recording) mutableStatus.value = withAudioNote("Remote recording active")
    }

    /** Opens AudioRecord (via AudioStreamManager). Caller must hold RECORDING_AUDIO. */
    private fun startAudio(): Boolean {
        val owner = connection ?: return false
        val generation = ++captureGeneration
        // Timestamps come from the capture position. After a pause the next chunk starts at the current session
        // time, never earlier than audio already sent, so the paused interval stays a gap the server fills with
        // silence instead of being compressed.
        audioOffsetUs = maxOf((SystemClock.elapsedRealtimeNanos() - origin) / 1000, audioEndUs)
        audioSamples = 0
        ownsMic = audioManager.startRecording { chunk ->
            scope.launch(Dispatchers.Main.immediate) {
                if (!recording || !ownsMic || generation != captureGeneration || connection !== owner) return@launch
                if (chunk.size !in 2..48000 || chunk.size % 2 != 0) {
                    finish()
                    mutableStatus.value = "Invalid microphone packet"
                    return@launch
                }
                val timestamp = audioOffsetUs + audioSamples * 1000000L / 24000
                audioSamples += chunk.size / 2
                audioEndUs = audioOffsetUs + audioSamples * 1000000L / 24000
                if (!owner.sendTimestampedAudio(timestamp, chunk)) {
                    finish()
                    mutableStatus.value = "Audio transport interrupted"
                }
            }
        }
        if (ownsMic) {
            audioWatch = scope.launch {
                audioManager.isRecording.collect { active ->
                    if (!active && ownsMic && generation == captureGeneration) audioLost("microphone interrupted")
                }
            }
        }
        return ownsMic
    }

    /** Stop AudioRecord, keeping RECORDING_AUDIO. */
    private fun stopCapture() {
        audioWatch?.cancel()
        audioWatch = null
        captureGeneration += 1
        if (ownsMic) {
            ownsMic = false
            audioManager.stopRecording()
        }
    }

    /** Stop capture and release RECORDING_AUDIO. Idempotent; used by every stop path. */
    private fun releaseMicrophone() {
        stopCapture()
        audioSession += 1
        audioSuspended = false
        if (micHeld) {
            micHeld = false
            MicrophoneArbiter.ownership.setListener(MicOwner.RECORDING_AUDIO, null)
            MicrophoneArbiter.ownership.release(MicOwner.RECORDING_AUDIO)
            MicrophoneArbiter.release(MicrophoneArbiter.HOLD_RECORDING_AUDIO)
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
        releaseMicrophone()
        mutableStatus.value = "Finalizing remote recording"
        if (connection?.stopRecording() != true) { stop(); return }
        val finishing = connection
        scope.launch { delay(15000); if (!requested && connection === finishing) stop() }
    }

    fun stop() {
        requested = false
        recording = false
        releaseMicrophone()
        watcher?.cancel()
        watcher = null
        val old = connection
        connection = null
        old?.stop()
        mutableStatus.value = "Remote recording off"
    }
}
