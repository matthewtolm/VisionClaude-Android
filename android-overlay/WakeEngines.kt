package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.res.AssetManager
import android.util.Log
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.KeywordSpotter
import com.k2fsa.sherpa.onnx.KeywordSpotterConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File

/**
 * On-device wake-phrase engine. Consumes 16 kHz mono 16-bit PCM from a [PcmFanout] on its own thread.
 * Audio frames are processed in memory and discarded; nothing is stored or uploaded.
 */
interface WakeWordEngine {
    val language: WakeLanguage

    /**
     * Load the model and start consuming [source] on a dedicated thread. [onDetected] and [onError] are
     * called on that thread; post to the main thread before touching UI or Android audio objects.
     */
    fun start(source: PcmFanout, onDetected: (WakeDetection) -> Unit, onError: (String) -> Unit)

    /** Discard decoder state (call after capture pauses or after a detection). Thread-safe. */
    fun reset()

    /** Stop the thread and free the native model. Blocks up to [joinMs]. */
    fun stop(joinMs: Long = 2_000L)
}

/** Shared thread/queue plumbing. Subclasses implement [load], [process], [resetDecoder] and [unload] on the engine thread. */
abstract class ThreadedWakeEngine : WakeWordEngine {
    @Volatile private var running = false
    @Volatile private var resetRequested = false
    private var thread: Thread? = null
    private var subscription: PcmSubscription? = null

    protected abstract fun load()
    protected abstract fun process(frame: ShortArray): WakeDetection?
    protected abstract fun resetDecoder()
    protected abstract fun unload()

    override fun start(source: PcmFanout, onDetected: (WakeDetection) -> Unit, onError: (String) -> Unit) {
        check(thread == null) { "Engine already started" }
        val sub = source.subscribe()
        subscription = sub
        running = true
        thread = Thread({
            try {
                load()
                while (running) {
                    val frame = sub.poll(500L) ?: continue
                    if (resetRequested) {
                        resetRequested = false
                        resetDecoder()
                    }
                    process(frame)?.let { detection ->
                        resetDecoder()
                        onDetected(detection)
                    }
                }
            } catch (e: Throwable) {
                // UnsatisfiedLinkError (unsupported CPU ABI) and model errors end up here.
                Log.w("WakeEngine", language.id + " engine failed: " + e)
                if (running) onError(describeFailure(e))
            } finally {
                try { unload() } catch (_: Throwable) {}
                sub.close()
            }
        }, "wake-" + language.id).apply {
            priority = Thread.NORM_PRIORITY - 1
            isDaemon = true
            start()
        }
    }

    protected open fun describeFailure(e: Throwable): String = when (e) {
        is UnsatisfiedLinkError, is NoClassDefFoundError ->
            language.engineName + " is not available on this phone's CPU (arm64-v8a only)"
        is OutOfMemoryError -> "Not enough memory for the " + language.engineName + " model"
        else -> language.engineName + " failed to start: " + (e.message ?: e.javaClass.simpleName).take(120)
    }

    override fun reset() {
        resetRequested = true
    }

    override fun stop(joinMs: Long) {
        running = false
        subscription?.close()
        subscription = null
        val t = thread ?: return
        thread = null
        try { t.join(joinMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }
}

/**
 * English "Hey Claude": sherpa-onnx keyword spotter with the gigaspeech 3.3M int8 model bundled at
 * `assets/wake/en` (written by scripts/assemble_android.py with the keyword line [WakeDefaults.SHERPA_KEYWORD_LINE]).
 */
class SherpaWakeEngine(private val assets: AssetManager, private val tuning: WakeTuning) : ThreadedWakeEngine() {
    override val language = WakeLanguage.ENGLISH
    private var spotter: KeywordSpotter? = null
    private var stream: OnlineStream? = null
    private var floats = FloatArray(WakeDefaults.FRAME_SAMPLES)

    override fun load() {
        val config = KeywordSpotterConfig(
            featConfig = FeatureConfig(sampleRate = WakeDefaults.SAMPLE_RATE, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = "$ASSET_DIR/encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
                    decoder = "$ASSET_DIR/decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
                    joiner = "$ASSET_DIR/joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx"
                ),
                tokens = "$ASSET_DIR/tokens.txt",
                numThreads = 1,
                provider = "cpu"
            ),
            keywordsFile = "$ASSET_DIR/keywords.txt",
            keywordsScore = tuning.sherpaScore,
            keywordsThreshold = tuning.sherpaThreshold
        )
        val created = KeywordSpotter(assetManager = assets, config = config)
        spotter = created
        stream = created.createStream()
    }

    override fun process(frame: ShortArray): WakeDetection? {
        val s = spotter ?: return null
        val st = stream ?: return null
        if (floats.size != frame.size) floats = FloatArray(frame.size)
        for (i in frame.indices) floats[i] = frame[i] / 32768f
        st.acceptWaveform(floats, WakeDefaults.SAMPLE_RATE)
        while (s.isReady(st)) {
            s.decode(st)
            val result = s.getResult(st)
            if (WakeRules.sherpaDetected(result.keyword)) {
                return WakeDetection(language, null, result.keyword)
            }
        }
        return null
    }

    override fun resetDecoder() {
        val s = spotter ?: return
        val st = stream ?: return
        s.reset(st)
    }

    override fun unload() {
        stream?.release()
        stream = null
        spotter?.release()
        spotter = null
    }

    companion object {
        const val ASSET_DIR = "wake/en"
    }
}

/** Base for the Vosk engines: one model + recognizer with word confidences. */
abstract class VoskWakeEngine(private val modelDir: File) : ThreadedWakeEngine() {
    private var model: Model? = null
    private var recognizer: Recognizer? = null

    /** Grammar JSON, or null for unrestricted recognition. */
    protected abstract val grammar: String?
    protected abstract fun match(words: List<RecognizedWord>): Float?

    override fun load() {
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val m = Model(modelDir.absolutePath)
        model = m
        val g = grammar
        val r = if (g != null) Recognizer(m, WakeDefaults.SAMPLE_RATE.toFloat(), g) else Recognizer(m, WakeDefaults.SAMPLE_RATE.toFloat())
        r.setWords(true)
        recognizer = r
    }

    override fun process(frame: ShortArray): WakeDetection? {
        val r = recognizer ?: return null
        if (!r.acceptWaveForm(frame, frame.size)) return null
        // Final result for one utterance (endpoint reached), as in voice-lab.
        val words = parseWords(r.result)
        val conf = match(words) ?: return null
        return WakeDetection(language, conf, words.joinToString(" ") { it.word })
    }

    override fun resetDecoder() {
        recognizer?.reset()
    }

    override fun unload() {
        recognizer?.close()
        recognizer = null
        model?.close()
        model = null
    }

    private fun parseWords(json: String?): List<RecognizedWord> {
        if (json.isNullOrEmpty() || json.length > 65_536) return emptyList()
        return try {
            val array = JSONObject(json).optJSONArray("result") ?: return emptyList()
            (0 until minOf(array.length(), 64)).mapNotNull { i ->
                val o = array.optJSONObject(i) ?: return@mapNotNull null
                RecognizedWord(o.optString("word"), o.optDouble("conf", 0.0).toFloat())
            }
        } catch (_: org.json.JSONException) {
            emptyList()
        }
    }
}

/** Russian "Эй, Клод": grammar with [unk] and distractors, consecutive words with confidence >= ruMinConf. */
class VoskRussianWakeEngine(modelDir: File, private val tuning: WakeTuning) : VoskWakeEngine(modelDir) {
    override val language = WakeLanguage.RUSSIAN
    override val grammar: String = WakeRules.grammarJson(WakeDefaults.RU_GRAMMAR)
    override fun match(words: List<RecognizedWord>): Float? = WakeRules.russian(words, tuning.ruMinConf)
}

/** Ukrainian "Гей, Клод": unrestricted recognition (nano model grammar mode is broken, no [unk]). */
class VoskUkrainianWakeEngine(modelDir: File, private val tuning: WakeTuning) : VoskWakeEngine(modelDir) {
    override val language = WakeLanguage.UKRAINIAN
    override val grammar: String? = null
    override fun match(words: List<RecognizedWord>): Float? = WakeRules.ukrainian(words, tuning.ukMinConf)
}
