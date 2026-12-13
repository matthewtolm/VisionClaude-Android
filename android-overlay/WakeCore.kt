package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/*
 * Pure Kotlin wake-phrase core (no android.* imports, JVM-checked in jvm-checks/WakeChecks.kt).
 * Detection rules and defaults follow the voice-lab smoke tests (docs/wake-word-evaluation.md).
 * Implemented, NOT hardware-validated: thresholds were only tested on synthetic speech.
 */

/** Wake phrases chosen by the owner (2026-12-13). [speechTag] is the language used after activation. */
enum class WakeLanguage(val id: String, val speechTag: String, val phrase: String, val engineName: String) {
    ENGLISH("en", "en-US", "Hey Claude", "sherpa-onnx KWS"),
    RUSSIAN("ru", "ru-RU", "Эй, Клод", "Vosk small ru"),
    UKRAINIAN("uk", "uk-UA", "Гей, Клод", "Vosk small uk nano");

    companion object {
        fun fromId(id: String?): WakeLanguage? = values().firstOrNull { it.id == id }
    }
}

/** [confidence] is null when the engine reports no score (sherpa-onnx KWS). [heard] is the recognised text, never audio. */
data class WakeDetection(val language: WakeLanguage, val confidence: Float?, val heard: String)

object WakeDefaults {
    const val SAMPLE_RATE = 16_000
    /** 100 ms of 16 kHz mono PCM per frame. */
    const val FRAME_SAMPLES = 1_600
    /** Per-engine queue bound: 3 s of audio. Older frames are dropped, never stored. */
    const val ENGINE_QUEUE_FRAMES = 30

    /** sherpa-onnx gigaspeech KWS tokens for "HEY CLAUDE" (bpe.model), as proven in voice-lab. The assembly script writes this line to the keywords asset. */
    const val SHERPA_KEYWORD_LINE = "▁HE Y ▁C LA U DE @HEY_CLAUDE"
    const val SHERPA_KEYWORDS_THRESHOLD = 0.25f
    const val SHERPA_KEYWORDS_SCORE = 1.0f

    const val RU_MIN_WORD_CONF = 0.9f
    const val UK_MIN_WORD_CONF = 0.8f
    val RU_TARGET = listOf("эй", "клод")
    const val UK_NAME = "клод"
    /** "клод" must be one of the first this-many words of a Ukrainian result. */
    const val UK_MAX_POSITION = 2

    /** Phrase + [unk] + similar-sounding distractors; without distractors "Эй, народ" / "Эй, кот" were forced onto the phrase. */
    val RU_GRAMMAR = listOf(
        "эй клод", "[unk]", "эй", "кот", "код", "клуб", "год", "народ", "холод", "завод", "вход", "плод",
        "привет", "который", "час", "что", "это", "деталь"
    )
}

/** Hardware-tuning values (developer settings). Always pass through [sanitized] before use. */
data class WakeTuning(
    val sherpaThreshold: Float = WakeDefaults.SHERPA_KEYWORDS_THRESHOLD,
    val sherpaScore: Float = WakeDefaults.SHERPA_KEYWORDS_SCORE,
    val ruMinConf: Float = WakeDefaults.RU_MIN_WORD_CONF,
    val ukMinConf: Float = WakeDefaults.UK_MIN_WORD_CONF
) {
    fun sanitized(): WakeTuning = WakeTuning(
        sherpaThreshold = clamp(sherpaThreshold, 0.05f, 0.95f, WakeDefaults.SHERPA_KEYWORDS_THRESHOLD),
        sherpaScore = clamp(sherpaScore, 0.1f, 5.0f, WakeDefaults.SHERPA_KEYWORDS_SCORE),
        ruMinConf = clamp(ruMinConf, 0.3f, 1.0f, WakeDefaults.RU_MIN_WORD_CONF),
        ukMinConf = clamp(ukMinConf, 0.3f, 1.0f, WakeDefaults.UK_MIN_WORD_CONF)
    )

    private fun clamp(value: Float, min: Float, max: Float, fallback: Float): Float =
        if (value.isNaN()) fallback else value.coerceIn(min, max)
}

/** Microphone used by the wake listener. */
enum class WakeMicSource { PHONE, BLUETOOTH_HEADSET }

data class WakeSettingsSnapshot(
    val enabled: Set<WakeLanguage> = emptySet(),
    val micSource: WakeMicSource = WakeMicSource.PHONE,
    val tuning: WakeTuning = WakeTuning()
)

/** One recognised word with Vosk's per-word confidence (SetWords(true)). */
data class RecognizedWord(val word: String, val conf: Float)

object WakeRules {
    private fun norm(word: String) = word.trim().lowercase(Locale.ROOT)

    /** Russian: consecutive "эй","клод", each with confidence >= [minConf]. Returns the minimum confidence or null. */
    fun russian(words: List<RecognizedWord>, minConf: Float): Float? {
        val target = WakeDefaults.RU_TARGET
        for (i in 0..words.size - target.size) {
            val window = words.subList(i, i + target.size)
            if (window.map { norm(it.word) } == target) {
                val conf = window.minOf { it.conf }
                if (conf >= minConf) return conf
            }
        }
        return null
    }

    /** Ukrainian (unrestricted recognition): "клод" is one of the first two words with confidence >= [minConf]. */
    fun ukrainian(words: List<RecognizedWord>, minConf: Float): Float? {
        for (w in words.take(WakeDefaults.UK_MAX_POSITION)) {
            if (norm(w.word) == WakeDefaults.UK_NAME && w.conf >= minConf) return w.conf
        }
        return null
    }

    /**
     * Vosk grammar as a UTF-8 JSON array. Non-ASCII characters are written as-is: Vosk treats
     * \u-escaped words as unknown (voice-lab finding).
     */
    fun grammarJson(phrases: List<String>): String = phrases.joinToString(",", "[", "]") { phrase ->
        buildString {
            append('"')
            for (c in phrase) {
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c < ' ' -> append(String.format(Locale.ROOT, "\\u%04x", c.code))
                    else -> append(c)
                }
            }
            append('"')
        }
    }

    /** sherpa-onnx reports the keyword tag ("HEY_CLAUDE") or an empty string. */
    fun sherpaDetected(keyword: String?): Boolean = !keyword.isNullOrBlank()
}

/** User-visible wake listener state. */
sealed class WakeStatus {
    object Off : WakeStatus()
    object Starting : WakeStatus()
    data class Listening(val languages: Set<WakeLanguage>, val mic: String) : WakeStatus()
    data class Suspended(val reason: String) : WakeStatus()
    data class Detected(val language: WakeLanguage, val confidence: Float?) : WakeStatus()
    data class Responding(val language: WakeLanguage, val stage: String) : WakeStatus()
    data class Failed(val message: String) : WakeStatus()

    fun describe(): String = when (this) {
        Off -> "Off"
        Starting -> "Starting…"
        is Listening -> "Listening for " + languages.sortedBy { it.ordinal }.joinToString { "\"" + it.phrase + "\"" } + " (" + mic + ")"
        is Suspended -> "Suspended: $reason"
        is Detected -> "Detected \"" + language.phrase + "\"" + (confidence?.let { String.format(Locale.ROOT, " (%.2f)", it) } ?: "")
        is Responding -> stage
        is Failed -> "Stopped: $message"
    }
}

/** Short spoken/shown failure messages in the language of the wake phrase. */
object WakeMessages {
    enum class Key { NOT_HEARD, NO_SERVER, CLAUDE_FAILED, MIC_BUSY, LISTENING }

    fun text(key: Key, language: WakeLanguage): String = when (language) {
        WakeLanguage.ENGLISH -> when (key) {
            Key.NOT_HEARD -> "Sorry, I didn't catch that."
            Key.NO_SERVER -> "No Claude server is set up."
            Key.CLAUDE_FAILED -> "Claude did not answer. Please try again later."
            Key.MIC_BUSY -> "The microphone is busy."
            Key.LISTENING -> "Listening"
        }
        WakeLanguage.RUSSIAN -> when (key) {
            Key.NOT_HEARD -> "Извините, я не расслышал."
            Key.NO_SERVER -> "Сервер Claude не настроен."
            Key.CLAUDE_FAILED -> "Claude не ответил. Попробуйте позже."
            Key.MIC_BUSY -> "Микрофон занят."
            Key.LISTENING -> "Слушаю"
        }
        WakeLanguage.UKRAINIAN -> when (key) {
            Key.NOT_HEARD -> "Вибачте, я не розчув."
            Key.NO_SERVER -> "Сервер Claude не налаштовано."
            Key.CLAUDE_FAILED -> "Claude не відповів. Спробуйте пізніше."
            Key.MIC_BUSY -> "Мікрофон зайнятий."
            Key.LISTENING -> "Слухаю"
        }
    }
}

object WakeText {
    /** Split [text] into chunks of at most [max] characters, preferring sentence, then word boundaries. */
    fun chunks(text: String, max: Int): List<String> {
        require(max >= 16)
        val out = ArrayList<String>()
        var rest = text.trim()
        while (rest.length > max) {
            val window = rest.substring(0, max)
            var cut = maxOf(window.lastIndexOf(". "), window.lastIndexOf("! "), window.lastIndexOf("? "), window.lastIndexOf('\n'))
            cut = if (cut >= max / 3) cut + 1 else window.lastIndexOf(' ').takeIf { it >= max / 3 } ?: max
            out.add(rest.substring(0, cut).trim())
            rest = rest.substring(cut).trim()
        }
        if (rest.isNotEmpty()) out.add(rest)
        return out.filter { it.isNotEmpty() }
    }
}

/**
 * Fans one capture stream out to several engines. Each subscriber has a bounded queue; when an engine
 * falls behind, its oldest frames are dropped (counted). Frames live only in memory and are discarded
 * after processing; nothing is stored or uploaded.
 */
class PcmFanout {
    private val subscribers = java.util.concurrent.CopyOnWriteArrayList<PcmSubscription>()

    fun subscribe(capacityFrames: Int = WakeDefaults.ENGINE_QUEUE_FRAMES): PcmSubscription =
        PcmSubscription(capacityFrames) { subscribers.remove(it) }.also { subscribers.add(it) }

    /** Copies [count] samples once; the copy is shared read-only by all subscribers. */
    fun publish(samples: ShortArray, count: Int) {
        if (count <= 0 || subscribers.isEmpty()) return
        val frame = samples.copyOf(count)
        for (s in subscribers) s.offer(frame)
    }

    /** Drop everything queued (e.g. after a detection or before a pause). */
    fun clear() {
        for (s in subscribers) s.clear()
    }

    val subscriberCount: Int get() = subscribers.size
}

class PcmSubscription internal constructor(capacity: Int, private val onClose: (PcmSubscription) -> Unit) {
    private val queue = ArrayBlockingQueue<ShortArray>(capacity)
    private val droppedFrames = AtomicLong()
    @Volatile var closed = false
        private set

    val dropped: Long get() = droppedFrames.get()
    val queued: Int get() = queue.size

    internal fun offer(frame: ShortArray) {
        if (closed) return
        while (!queue.offer(frame)) {
            if (queue.poll() != null) droppedFrames.incrementAndGet()
        }
    }

    /** Next frame, or null after [timeoutMs] or when closed. Treat frames as read-only. */
    fun poll(timeoutMs: Long): ShortArray? = if (closed) null else queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun clear() = queue.clear()

    fun close() {
        closed = true
        queue.clear()
        onClose(this)
    }
}
