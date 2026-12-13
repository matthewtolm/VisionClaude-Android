package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class SpeechInputState { IDLE, STARTING, LISTENING, PROCESSING }

sealed class SpeechInputEvent {
    /** Recognition started; [onDevice] is true when an on-device recognizer was created. */
    data class Started(val onDevice: Boolean) : SpeechInputEvent()
    object ReadyForSpeech : SpeechInputEvent()
    object EndOfSpeech : SpeechInputEvent()
    /** Unstable partial hypothesis, for captions only; never act on it. */
    data class Partial(val text: String) : SpeechInputEvent()
    /** Final hypotheses, best first. [languageTag] is the requested or detected language when known. */
    data class Final(val alternatives: List<String>, val confidences: List<Float>, val languageTag: String?) : SpeechInputEvent()
    data class Error(val code: Int, val message: String) : SpeechInputEvent()
    data class Denied(val reason: MicDenial) : SpeechInputEvent()
    /** Cancelled by the user, by [SpeechInput.close], or because external microphone use took over. */
    data class Cancelled(val reason: String) : SpeechInputEvent()
}

/**
 * Push-to-talk speech input. There is no standby listening: each call to [start] captures one utterance
 * and the session ends with exactly one terminal event (Final, Error, Denied or Cancelled).
 * The app itself never uploads audio; see [AndroidSpeechInput] for the system recognizer caveat.
 */
interface SpeechInput : AutoCloseable {
    val state: StateFlow<SpeechInputState>

    /**
     * @param languageTag BCP-47 tag, or null for automatic.
     * @return false if the session did not start; the reason is delivered to [onEvent].
     */
    fun start(languageTag: String?, onEvent: (SpeechInputEvent) -> Unit): Boolean

    /** User released push-to-talk: stop capturing and wait for the final result. */
    fun stopListening()

    /** Abort without a result. */
    fun cancel()
}

/**
 * Android SpeechRecognizer implementation. Main thread only (SpeechRecognizer requirement).
 *
 * Acquires [MicOwner.VOICE_QUERY] from [ownership] before listening and releases it on every terminal path.
 * Prefers on-device recognition: SpeechRecognizer.createOnDeviceSpeechRecognizer when the device reports it is
 * available, plus EXTRA_PREFER_OFFLINE. If only the default recognizer service exists, that service (chosen by
 * the device, e.g. Google) may send audio to its own network service depending on device settings. This class
 * never streams or uploads audio itself and does not change Bluetooth routing.
 */
class AndroidSpeechInput(
    context: Context,
    private val ownership: MicrophoneOwnership,
    private val preferOnDevice: Boolean = true,
    private val maxListenMs: Long = 30_000L
) : SpeechInput {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var sink: ((SpeechInputEvent) -> Unit)? = null
    private var requestedTag: String? = null
    private var detectedTag: String? = null
    private var session = 0

    private val _state = MutableStateFlow(SpeechInputState.IDLE)
    override val state: StateFlow<SpeechInputState> = _state.asStateFlow()

    private val timeout = Runnable { stopListening() }
    private val hardTimeout = Runnable { finish(SpeechInputEvent.Error(-1, "Speech recognition timed out")) }

    private val ownershipListener = object : MicOwnershipListener {
        override fun onSuspended(owner: MicOwner, reason: MicSuspendReason, willResume: Boolean) {
            val id = session
            main.post {
                if (id == session && sink != null) {
                    // Ownership is already gone; finish() releasing again is a harmless no-op.
                    finish(SpeechInputEvent.Cancelled("Microphone taken by another use: " + describe(reason)))
                }
            }
        }

        override fun onResumed(owner: MicOwner) {
            // VOICE_QUERY is not resumable; a new push-to-talk is required.
        }
    }

    override fun start(languageTag: String?, onEvent: (SpeechInputEvent) -> Unit): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (sink != null) {
            onEvent(SpeechInputEvent.Error(-2, "Already listening"))
            return false
        }
        val tag = if (languageTag == null) null else LanguageTags.normalize(languageTag)
        if (languageTag != null && tag == null) {
            onEvent(SpeechInputEvent.Error(-3, "Invalid language tag: $languageTag"))
            return false
        }
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onEvent(SpeechInputEvent.Error(SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS, "Microphone permission not granted"))
            return false
        }
        val onDeviceAvailable = preferOnDevice && SpeechRecognizer.isOnDeviceRecognitionAvailable(app)
        if (!onDeviceAvailable && !SpeechRecognizer.isRecognitionAvailable(app)) {
            onEvent(SpeechInputEvent.Error(SpeechRecognizer.ERROR_CLIENT, "No speech recognizer is available on this device"))
            return false
        }
        val grant = ownership.request(MicOwner.VOICE_QUERY)
        if (grant is MicRequestResult.Denied) {
            onEvent(SpeechInputEvent.Denied(grant.reason))
            return false
        }
        session += 1
        sink = onEvent
        requestedTag = tag
        detectedTag = null
        _state.value = SpeechInputState.STARTING
        ownership.setListener(MicOwner.VOICE_QUERY, ownershipListener)
        try {
            val created = if (onDeviceAvailable) {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(app)
            } else {
                SpeechRecognizer.createSpeechRecognizer(app)
            }
            recognizer = created
            created.setRecognitionListener(listener)
            emit(SpeechInputEvent.Started(onDeviceAvailable))
            created.startListening(buildIntent(tag))
            main.postDelayed(timeout, maxListenMs)
            main.postDelayed(hardTimeout, maxListenMs + 10_000L)
        } catch (e: RuntimeException) {
            finish(SpeechInputEvent.Error(SpeechRecognizer.ERROR_CLIENT, "Could not start speech recognition: " + (e.message ?: e.javaClass.simpleName)))
            return false
        }
        return true
    }

    private fun buildIntent(tag: String?): Intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
        if (preferOnDevice) putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        if (tag != null) {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag)
        } else if (Build.VERSION.SDK_INT >= 33) {
            // Automatic language: ask supporting recognizers to detect it. Ignored by others.
            putExtra(RecognizerIntent.EXTRA_ENABLE_LANGUAGE_DETECTION, true)
        }
    }

    override fun stopListening() {
        check(Looper.myLooper() == Looper.getMainLooper())
        val r = recognizer ?: return
        main.removeCallbacks(timeout)
        _state.value = SpeechInputState.PROCESSING
        // Ownership is held until the final result or error arrives (or the hard timeout fires).
        try { r.stopListening() } catch (e: RuntimeException) {
            finish(SpeechInputEvent.Error(SpeechRecognizer.ERROR_CLIENT, "Could not stop recognition"))
        }
    }

    override fun cancel() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (sink == null) return
        finish(SpeechInputEvent.Cancelled("Cancelled"))
    }

    override fun close() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (sink != null) finish(SpeechInputEvent.Cancelled("Closed"))
    }

    private fun emit(event: SpeechInputEvent) {
        sink?.invoke(event)
    }

    /** Single exit path: tear down the recognizer, release the microphone, then emit one terminal event. */
    private fun finish(terminal: SpeechInputEvent) {
        val callback = sink
        sink = null
        session += 1
        main.removeCallbacks(timeout)
        main.removeCallbacks(hardTimeout)
        val r = recognizer
        recognizer = null
        try {
            if (r != null) {
                if (terminal is SpeechInputEvent.Cancelled) r.cancel()
                r.destroy()
            }
        } catch (_: RuntimeException) {
        } finally {
            ownership.setListener(MicOwner.VOICE_QUERY, null)
            ownership.release(MicOwner.VOICE_QUERY)
            _state.value = SpeechInputState.IDLE
        }
        callback?.invoke(terminal)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (sink == null) return
            _state.value = SpeechInputState.LISTENING
            emit(SpeechInputEvent.ReadyForSpeech)
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}

        override fun onEndOfSpeech() {
            if (sink == null) return
            _state.value = SpeechInputState.PROCESSING
            emit(SpeechInputEvent.EndOfSpeech)
        }

        override fun onError(error: Int) {
            if (sink == null) return
            finish(SpeechInputEvent.Error(error, errorText(error)))
        }

        override fun onResults(results: Bundle?) {
            if (sink == null) return
            val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION).orEmpty()
                .filter { it.isNotBlank() }
            val scores = results?.getFloatArray(SpeechRecognizer.CONFIDENCE_SCORES)?.toList().orEmpty()
            if (texts.isEmpty()) {
                finish(SpeechInputEvent.Error(SpeechRecognizer.ERROR_NO_MATCH, errorText(SpeechRecognizer.ERROR_NO_MATCH)))
            } else {
                finish(SpeechInputEvent.Final(texts, scores, requestedTag ?: detectedTag))
            }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (sink == null) return
            val text = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!text.isNullOrBlank()) emit(SpeechInputEvent.Partial(text))
        }

        override fun onEvent(eventType: Int, params: Bundle?) {}

        // API 34+ callback; never invoked on older devices.
        override fun onLanguageDetection(results: Bundle) {
            if (sink == null) return
            val tag = results.getString(SpeechRecognizer.DETECTED_LANGUAGE)
            detectedTag = LanguageTags.normalize(tag) ?: detectedTag
        }
    }

    private fun describe(reason: MicSuspendReason): String = when (reason) {
        is MicSuspendReason.External -> reason.uses.joinToString { it.name.lowercase().replace('_', ' ') }
        is MicSuspendReason.Preempted -> reason.by.name.lowercase().replace('_', ' ')
    }

    private fun errorText(error: Int): String = when (error) {
        SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
        SpeechRecognizer.ERROR_CLIENT -> "Speech recognizer client error"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission not granted"
        SpeechRecognizer.ERROR_NETWORK -> "The speech recognizer needs a network connection"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "The speech recognizer network request timed out"
        SpeechRecognizer.ERROR_NO_MATCH -> "No speech was recognized"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "The speech recognizer is busy"
        SpeechRecognizer.ERROR_SERVER -> "The speech recognizer service reported an error"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "No speech heard"
        SpeechRecognizer.ERROR_TOO_MANY_REQUESTS -> "Too many speech recognition requests"
        SpeechRecognizer.ERROR_SERVER_DISCONNECTED -> "The speech recognizer service disconnected"
        SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "This language is not supported by the recognizer"
        SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "This language is not downloaded or available on the recognizer"
        else -> "Speech recognition error $error"
    }
}
