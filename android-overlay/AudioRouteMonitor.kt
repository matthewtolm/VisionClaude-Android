package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioEndpointKind {
    /** Bluetooth classic headset profile (HFP/SCO). Likely the glasses when they are the connected headset. */
    BLUETOOTH_SCO,
    /** Bluetooth LE Audio headset. */
    BLUETOOTH_LE,
    /** Bluetooth media output (A2DP). Output only; never a microphone. */
    BLUETOOTH_A2DP,
    WIRED_HEADSET,
    USB_HEADSET,
    HEARING_AID,
    BUILT_IN_MIC,
    BUILT_IN_SPEAKER,
    BUILT_IN_EARPIECE,
    OTHER
}

data class AudioEndpoint(val kind: AudioEndpointKind, val productName: String, val id: Int) {
    val isBluetoothHeadset: Boolean
        get() = kind == AudioEndpointKind.BLUETOOTH_SCO || kind == AudioEndpointKind.BLUETOOTH_LE
}

/** How the reported input was determined. */
enum class InputEvidence {
    /** Android reported the device used by one of this app's own active captures. This is the actual input. */
    ACTIVE_CAPTURE,
    /** No own capture is active; this is the communication device Android would use. Not proof of use. */
    COMMUNICATION_DEVICE,
    /** Nothing is known. */
    NONE
}

data class AudioRoute(
    val input: AudioEndpoint? = null,
    val inputEvidence: InputEvidence = InputEvidence.NONE,
    /** Output for assistant speech: from getAudioDevicesForAttributes on Android 13+, otherwise the communication device. */
    val output: AudioEndpoint? = null,
    val communicationDevice: AudioEndpoint? = null,
    val availableInputs: List<AudioEndpoint> = emptyList(),
    val audioMode: Int = AudioManager.MODE_NORMAL
) {
    /**
     * True only when Android reports that one of this app's own active captures is on a Bluetooth headset.
     * Even then the headset is "likely the glasses": Android does not identify the product as Meta glasses.
     * Captures performed by the system speech recognizer service are not visible here.
     */
    val bluetoothHeadsetMicInUse: Boolean
        get() = inputEvidence == InputEvidence.ACTIVE_CAPTURE && input?.isBluetoothHeadset == true

    fun describe(): String {
        val inputText = when (inputEvidence) {
            InputEvidence.ACTIVE_CAPTURE -> "Microphone in use: " + label(input)
            InputEvidence.COMMUNICATION_DEVICE -> "Microphone not in use; calls would use " + label(input)
            InputEvidence.NONE -> "Microphone route unknown"
        }
        return inputText + ". Output: " + label(output)
    }

    private fun label(endpoint: AudioEndpoint?): String = when (endpoint?.kind) {
        null -> "unknown"
        AudioEndpointKind.BLUETOOTH_SCO, AudioEndpointKind.BLUETOOTH_LE ->
            "Bluetooth headset " + endpoint.productName + " (possibly the glasses)"
        AudioEndpointKind.BLUETOOTH_A2DP -> "Bluetooth media " + endpoint.productName
        AudioEndpointKind.WIRED_HEADSET -> "wired headset"
        AudioEndpointKind.USB_HEADSET -> "USB headset"
        AudioEndpointKind.HEARING_AID -> "hearing aid"
        AudioEndpointKind.BUILT_IN_MIC -> "phone microphone"
        AudioEndpointKind.BUILT_IN_SPEAKER -> "phone speaker"
        AudioEndpointKind.BUILT_IN_EARPIECE -> "phone earpiece"
        AudioEndpointKind.OTHER -> "other device " + endpoint.productName
    }
}

/**
 * Reports the actual audio route as far as Android exposes it. It never changes routing itself.
 * Call [start] and [close] on the main thread. Not hardware validated with the glasses.
 */
class AudioRouteMonitor(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val audio: AudioManager? = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var running = false

    private val _route = MutableStateFlow(AudioRoute())
    val route: StateFlow<AudioRoute> = _route.asStateFlow()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) = refresh()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) = refresh()
    }
    private val communicationListener = AudioManager.OnCommunicationDeviceChangedListener { refresh() }
    private val modeListener = AudioManager.OnModeChangedListener { refresh() }
    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) = refresh()
    }

    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (running) return
        val am = audio ?: return
        running = true
        try {
            am.registerAudioDeviceCallback(deviceCallback, main)
            am.addOnCommunicationDeviceChangedListener(app.mainExecutor, communicationListener)
            am.addOnModeChangedListener(app.mainExecutor, modeListener)
            am.registerAudioRecordingCallback(recordingCallback, main)
        } catch (e: RuntimeException) {
            running = false
            unregister(am)
            throw e
        }
        refresh()
    }

    /** Re-read the route now. Main thread. */
    fun refresh() {
        if (!running) return
        val am = audio ?: return
        _route.value = try { read(am) } catch (_: RuntimeException) { AudioRoute() }
    }

    private fun read(am: AudioManager): AudioRoute {
        val communication = am.communicationDevice?.let { toEndpoint(it) }
        val inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .mapNotNull { toEndpoint(it) }
            .distinctBy { it.id }
        // For a normal app this lists only this app's own active captures.
        val activeInput = am.activeRecordingConfigurations
            .firstNotNullOfOrNull { config -> config.audioDevice?.let { toEndpoint(it) } }
        val output = if (Build.VERSION.SDK_INT >= 33) {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            am.getAudioDevicesForAttributes(attributes).firstOrNull()?.let { toEndpoint(it) }
        } else {
            communication?.takeIf { am.mode == AudioManager.MODE_IN_COMMUNICATION }
        }
        val (input, evidence) = when {
            activeInput != null -> activeInput to InputEvidence.ACTIVE_CAPTURE
            communication != null -> communicationInput(communication, inputs) to InputEvidence.COMMUNICATION_DEVICE
            else -> null to InputEvidence.NONE
        }
        return AudioRoute(
            input = input,
            inputEvidence = if (input == null) InputEvidence.NONE else evidence,
            output = output,
            communicationDevice = communication,
            availableInputs = inputs,
            audioMode = am.mode
        )
    }

    /** Map an output-side communication device to the matching input endpoint, if one exists. */
    private fun communicationInput(device: AudioEndpoint, inputs: List<AudioEndpoint>): AudioEndpoint? = when (device.kind) {
        AudioEndpointKind.BLUETOOTH_SCO, AudioEndpointKind.BLUETOOTH_LE, AudioEndpointKind.WIRED_HEADSET,
        AudioEndpointKind.USB_HEADSET, AudioEndpointKind.HEARING_AID ->
            inputs.firstOrNull { it.kind == device.kind }
        AudioEndpointKind.BUILT_IN_SPEAKER, AudioEndpointKind.BUILT_IN_EARPIECE, AudioEndpointKind.BUILT_IN_MIC ->
            inputs.firstOrNull { it.kind == AudioEndpointKind.BUILT_IN_MIC }
        else -> null
    }

    private fun toEndpoint(device: AudioDeviceInfo): AudioEndpoint? {
        val kind = when (device.type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> AudioEndpointKind.BLUETOOTH_SCO
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> AudioEndpointKind.BLUETOOTH_LE
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> AudioEndpointKind.BLUETOOTH_A2DP
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> AudioEndpointKind.WIRED_HEADSET
            AudioDeviceInfo.TYPE_USB_HEADSET -> AudioEndpointKind.USB_HEADSET
            AudioDeviceInfo.TYPE_HEARING_AID -> AudioEndpointKind.HEARING_AID
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> AudioEndpointKind.BUILT_IN_MIC
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioEndpointKind.BUILT_IN_SPEAKER
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioEndpointKind.BUILT_IN_EARPIECE
            AudioDeviceInfo.TYPE_TELEPHONY, AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> return null
            else -> AudioEndpointKind.OTHER
        }
        return AudioEndpoint(kind, device.productName?.toString().orEmpty(), device.id)
    }

    private fun unregister(am: AudioManager) {
        try { am.unregisterAudioDeviceCallback(deviceCallback) } catch (_: RuntimeException) {}
        try { am.removeOnCommunicationDeviceChangedListener(communicationListener) } catch (_: RuntimeException) {}
        try { am.removeOnModeChangedListener(modeListener) } catch (_: RuntimeException) {}
        try { am.unregisterAudioRecordingCallback(recordingCallback) } catch (_: RuntimeException) {}
    }

    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!running) return
        running = false
        audio?.let { unregister(it) }
        _route.value = AudioRoute()
    }
}
