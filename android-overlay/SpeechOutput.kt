package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale
import java.util.UUID

enum class SpeechOutputStatus { INITIALIZING, READY, FAILED, CLOSED }

sealed class SpeakResult {
    /** Queued. [language] says exactly which language will be used, including any disclosed fallback. */
    data class Queued(val utteranceId: String, val language: LanguageMatch) : SpeakResult()

    sealed class Rejected : SpeakResult() {
        abstract val message: String

        data class NotReady(val status: SpeechOutputStatus) : Rejected() {
            override val message: String get() = "Speech output is not ready (" + status.name.lowercase() + ")"
        }
        object EmptyText : Rejected() {
            override val message: String get() = "Nothing to speak"
        }
        data class TooLong(val length: Int, val max: Int) : Rejected() {
            override val message: String get() = "Text is too long to speak in one utterance ($length > $max characters)"
        }
        data class QueueFull(val max: Int) : Rejected() {
            override val message: String get() = "Speech queue is full ($max utterances)"
        }
        data class InvalidLanguage(val tag: String) : Rejected() {
            override val message: String get() = "Invalid language tag: $tag"
        }
        /** The requested language cannot be spoken. Nothing was spoken in a different language instead. */
        data class LanguageUnavailable(val match: LanguageMatch.Unavailable) : Rejected() {
            override val message: String
                get() = if (match.missingData) {
                    "Voice data for ${match.requested} is not installed on this phone"
                } else {
                    "Spoken responses in ${match.requested} are not supported by this phone's text-to-speech engine"
                }
        }
        data class EngineError(val detail: String) : Rejected() {
            override val message: String get() = "Text-to-speech error: $detail"
        }
    }
}

/**
 * TextToSpeech wrapper with explicit language selection and fallback reporting, a bounded utterance queue
 * and stop(). Uses the device's installed TTS engine; whether that engine works offline depends on the
 * device and installed voices. Output routing (phone speaker, Bluetooth headset/glasses) is decided by
 * Android; this class does not change routing. Call [close] when done.
 */
class SpeechOutput(
    context: Context,
    private val maxQueued: Int = 8,
    /** If true, a missing regional variant (e.g. en-AU) may use another variant of the same language, reported in the result. */
    private val allowRegionalFallback: Boolean = true
) : AutoCloseable {
    private val lock = Any()
    private val pending = LinkedHashSet<String>()

    private val _status = MutableStateFlow(SpeechOutputStatus.INITIALIZING)
    val status: StateFlow<SpeechOutputStatus> = _status.asStateFlow()

    private val _queueDepth = MutableStateFlow(0)
    val queueDepth: StateFlow<Int> = _queueDepth.asStateFlow()

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { result ->
        if (_status.value == SpeechOutputStatus.CLOSED) return@TextToSpeech
        _status.value = if (result == TextToSpeech.SUCCESS) SpeechOutputStatus.READY else SpeechOutputStatus.FAILED
        if (result != TextToSpeech.SUCCESS) _lastError.value = "Text-to-speech engine failed to initialize"
    }

    init {
        tts.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        )
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) = finished(utteranceId)
            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) = finished(utteranceId)
            override fun onError(utteranceId: String?, errorCode: Int) {
                _lastError.value = "Utterance failed (code $errorCode)"
                finished(utteranceId)
            }
            override fun onStop(utteranceId: String?, interrupted: Boolean) = finished(utteranceId)
        })
    }

    private fun finished(utteranceId: String?) {
        if (utteranceId == null) return
        synchronized(lock) {
            pending.remove(utteranceId)
            _queueDepth.value = pending.size
        }
    }

    /** Report how the engine would handle [languageTag], without speaking. */
    fun checkLanguage(languageTag: String): LanguageMatch? {
        val tag = LanguageTags.normalize(languageTag) ?: return null
        if (_status.value != SpeechOutputStatus.READY) return null
        return match(tag)
    }

    private fun match(tag: String): LanguageMatch {
        val locale = Locale.forLanguageTag(tag)
        val support = when (tts.isLanguageAvailable(locale)) {
            TextToSpeech.LANG_COUNTRY_VAR_AVAILABLE -> EngineLanguageSupport.EXACT
            TextToSpeech.LANG_COUNTRY_AVAILABLE ->
                if (locale.variant.isNullOrEmpty()) EngineLanguageSupport.EXACT else EngineLanguageSupport.LANGUAGE_ONLY
            TextToSpeech.LANG_AVAILABLE ->
                if (locale.country.isNullOrEmpty() && locale.variant.isNullOrEmpty()) EngineLanguageSupport.EXACT
                else EngineLanguageSupport.LANGUAGE_ONLY
            TextToSpeech.LANG_MISSING_DATA -> EngineLanguageSupport.MISSING_DATA
            else -> EngineLanguageSupport.NOT_SUPPORTED
        }
        return LanguageFallbackPolicy.decide(tag, support, Locale.forLanguageTag(locale.language).toLanguageTag(), allowRegionalFallback)
    }

    /**
     * Queue [text] in [languageTag] (BCP-47). Never silently switches to another language: if the language is
     * unavailable the call is rejected; a regional-variant fallback is reported in [SpeakResult.Queued.language].
     */
    fun speak(text: String, languageTag: String): SpeakResult {
        val status = _status.value
        if (status != SpeechOutputStatus.READY) return SpeakResult.Rejected.NotReady(status)
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return SpeakResult.Rejected.EmptyText
        val max = TextToSpeech.getMaxSpeechInputLength()
        if (trimmed.length > max) return SpeakResult.Rejected.TooLong(trimmed.length, max)
        val tag = LanguageTags.normalize(languageTag) ?: return SpeakResult.Rejected.InvalidLanguage(languageTag)
        val match = match(tag)
        val useTag = when (match) {
            is LanguageMatch.Exact -> match.tag
            is LanguageMatch.RegionalFallback -> match.used
            is LanguageMatch.Unavailable -> return SpeakResult.Rejected.LanguageUnavailable(match)
        }
        val id = UUID.randomUUID().toString()
        synchronized(lock) {
            if (pending.size >= maxQueued) return SpeakResult.Rejected.QueueFull(maxQueued)
            // setLanguage applies to subsequent speak() calls; both happen under the lock so concurrent
            // callers cannot interleave a different language.
            val set = tts.setLanguage(Locale.forLanguageTag(useTag))
            if (set == TextToSpeech.LANG_MISSING_DATA || set == TextToSpeech.LANG_NOT_SUPPORTED) {
                return SpeakResult.Rejected.LanguageUnavailable(
                    LanguageMatch.Unavailable(tag, missingData = set == TextToSpeech.LANG_MISSING_DATA)
                )
            }
            pending.add(id)
            _queueDepth.value = pending.size
            val queued = tts.speak(trimmed, TextToSpeech.QUEUE_ADD, Bundle(), id)
            if (queued != TextToSpeech.SUCCESS) {
                pending.remove(id)
                _queueDepth.value = pending.size
                return SpeakResult.Rejected.EngineError("speak() returned $queued")
            }
        }
        return SpeakResult.Queued(id, match)
    }

    /** Stop current speech and drop everything queued. */
    fun stop() {
        synchronized(lock) {
            pending.clear()
            _queueDepth.value = 0
        }
        if (_status.value == SpeechOutputStatus.READY) tts.stop()
    }

    override fun close() {
        _status.value = SpeechOutputStatus.CLOSED
        synchronized(lock) {
            pending.clear()
            _queueDepth.value = 0
        }
        try { tts.stop() } catch (_: RuntimeException) {}
        tts.shutdown()
    }
}
