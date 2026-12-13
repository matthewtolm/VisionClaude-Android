package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * Thin Android adapter that feeds observable external microphone use into [MicrophoneOwnership].
 *
 * Signals used (all available at the app's minSdk 31):
 * - AudioManager mode: MODE_IN_CALL / MODE_CALL_SCREENING -> PHONE_CALL. MODE_IN_COMMUNICATION is only
 *   attributed to an external app when [treatCommunicationModeAsExternal] is true, because the upstream
 *   A11yGlass TextToSpeechManager sets MODE_IN_COMMUNICATION itself and Android does not say which app
 *   set the mode.
 * - Audio focus: only while this app holds focus via [requestFocus]. A transient loss (not "can duck")
 *   is reported as AUDIO_FOCUS_TRANSIENT_LOSS until focus is regained. Permanent loss (e.g. music) is
 *   not treated as microphone use; it just drops our focus request.
 * - Recording callbacks: if Android reports one of this app's own captures as silenced (Android 10+
 *   concurrent-capture policy, e.g. a call or privileged assistant took the mic), report CAPTURE_SILENCED.
 *
 * Native "Hey Meta" activity on the glasses has no documented Android signal; it is NOT detected here
 * except indirectly if it causes one of the signals above. Not hardware validated.
 *
 * Call [start] and [close] on the main thread.
 */
class AndroidMicrophoneObserver(
    context: Context,
    private val ownership: MicrophoneOwnership,
    private val treatCommunicationModeAsExternal: Boolean = false
) : AutoCloseable {
    private val app = context.applicationContext
    private val audio: AudioManager? = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var running = false
    private var focusRequest: AudioFocusRequest? = null

    private val modeListener = AudioManager.OnModeChangedListener { mode -> applyMode(mode) }

    private val recordingCallback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
            applyRecordingConfigs(configs)
        }
    }

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT ->
                ownership.externalStarted(ExternalMicUse.AUDIO_FOCUS_TRANSIENT_LOSS)
            AudioManager.AUDIOFOCUS_GAIN ->
                ownership.externalEnded(ExternalMicUse.AUDIO_FOCUS_TRANSIENT_LOSS)
            AudioManager.AUDIOFOCUS_LOSS -> {
                // Another app took focus indefinitely (typically media). Not evidence of microphone use.
                ownership.externalEnded(ExternalMicUse.AUDIO_FOCUS_TRANSIENT_LOSS)
                focusRequest = null
            }
            else -> Unit
        }
    }

    fun start() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (running) return
        val am = audio ?: return
        running = true
        try {
            am.addOnModeChangedListener(app.mainExecutor, modeListener)
            am.registerAudioRecordingCallback(recordingCallback, main)
        } catch (e: RuntimeException) {
            running = false
            try { am.removeOnModeChangedListener(modeListener) } catch (_: RuntimeException) {}
            throw e
        }
        applyMode(am.mode)
        applyRecordingConfigs(am.activeRecordingConfigurations)
    }

    /**
     * Request transient audio focus on behalf of an active owner (e.g. before speaking or listening).
     * Returns false if focus was not granted, in which case the caller should not start capture.
     */
    fun requestFocus(): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        val am = audio ?: return false
        val attributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes)
            .setOnAudioFocusChangeListener(focusListener, main)
            .setWillPauseWhenDucked(true)
            .build()
        val granted = am.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        focusRequest = if (granted) request else null
        return granted
    }

    fun abandonFocus() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val request = focusRequest ?: return
        focusRequest = null
        audio?.abandonAudioFocusRequest(request)
        ownership.externalEnded(ExternalMicUse.AUDIO_FOCUS_TRANSIENT_LOSS)
    }

    private fun applyMode(mode: Int) {
        if (!running) return
        val inCall = mode == AudioManager.MODE_IN_CALL ||
            (Build.VERSION.SDK_INT >= 30 && mode == AudioManager.MODE_CALL_SCREENING)
        if (inCall) ownership.externalStarted(ExternalMicUse.PHONE_CALL)
        else ownership.externalEnded(ExternalMicUse.PHONE_CALL)
        val communication = treatCommunicationModeAsExternal && mode == AudioManager.MODE_IN_COMMUNICATION
        if (communication) ownership.externalStarted(ExternalMicUse.COMMUNICATION_SESSION)
        else ownership.externalEnded(ExternalMicUse.COMMUNICATION_SESSION)
    }

    private var silencedFlagged = false
    private val endSilenced = Runnable {
        silencedFlagged = false
        ownership.externalEnded(ExternalMicUse.CAPTURE_SILENCED)
    }

    private fun applyRecordingConfigs(configs: List<AudioRecordingConfiguration>?) {
        if (!running) return
        // For a normal app, Android only returns this app's own recording configurations.
        val own = configs.orEmpty()
        val silenced = own.any { it.isClientSilenced }
        if (silenced) {
            main.removeCallbacks(endSilenced)
            silencedFlagged = true
            ownership.externalStarted(ExternalMicUse.CAPTURE_SILENCED)
        } else if (silencedFlagged) {
            main.removeCallbacks(endSilenced)
            // Once our owner stops capturing there is nothing left to observe, so we cannot know exactly
            // when the higher-priority client finished. Hold off before letting owners resume, to avoid
            // restarting capture into an ongoing silence. An unsilenced live capture ends it immediately.
            if (own.isNotEmpty()) endSilenced.run() else main.postDelayed(endSilenced, SILENCED_HOLDOFF_MS)
        }
    }

    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!running) return
        running = false
        val am = audio ?: return
        try {
            am.removeOnModeChangedListener(modeListener)
            am.unregisterAudioRecordingCallback(recordingCallback)
        } finally {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
            main.removeCallbacks(endSilenced)
            silencedFlagged = false
            // Fail closed: an ongoing call or communication session stays recorded because we can no longer
            // observe it ending. A later start() re-reads the audio mode and clears it if the call is over.
            // Focus and silencing state belong to our own (now released) focus/captures, so they are cleared.
            for (use in listOf(
                ExternalMicUse.AUDIO_FOCUS_TRANSIENT_LOSS,
                ExternalMicUse.CAPTURE_SILENCED
            )) ownership.externalEnded(use)
        }
    }

    private companion object {
        const val SILENCED_HOLDOFF_MS = 10_000L
    }
}
