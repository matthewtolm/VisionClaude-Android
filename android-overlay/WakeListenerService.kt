package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.ClaudeChatClient
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.ServerCredentials
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.ServerProfiles
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale

/**
 * Opt-in, on-device wake-phrase listener ("Hey Claude", "Эй, Клод", "Гей, Клод").
 *
 * - Foreground service of type microphone with a persistent notification and a Stop action. It must be started
 *   while the app is in the foreground (Android 14 while-in-use rule); it is never restarted automatically
 *   (START_NOT_STICKY, no boot receiver).
 * - Holds [MicOwner.WAKE_LISTENER] through [MicrophoneArbiter]: explicit owners (push-to-talk, recording, mic mode)
 *   and external use (calls, silencing) suspend it; it resumes only when the arbiter hands the mic back, or, if the
 *   initial request was denied, when the arbiter reports the microphone free.
 * - One AudioRecord (VOICE_RECOGNITION, 16 kHz mono) fans out to the enabled engines. Audio stays in bounded
 *   in-memory queues and is never stored or uploaded.
 * - On detection: chime, stop capture, push-to-talk [AndroidSpeechInput] in the detected language, Claude via
 *   [ClaudeChatClient.ask], reply via [SpeechOutput], then resume. No follow-up listening, no retry loop.
 *
 * Main thread only except the capture and engine threads. Implemented, NOT hardware-validated.
 */
class WakeListenerService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ownership get() = MicrophoneArbiter.ownership
    private lateinit var settings: WakeSettings
    private var snapshot = WakeSettingsSnapshot()

    private val fanout = PcmFanout()
    private val engines = ArrayList<WakeWordEngine>()
    private var record: AudioRecord? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false
    private var setCommunicationDevice = false

    private var started = false
    /** True from a detection until the reply has been spoken. Capture stays off. */
    private var responding = false
    /** True after a denied request; we request again when the arbiter reports the microphone free. */
    private var waitingForFreeMic = false
    private var interaction: Job? = null
    private var speechInput: AndroidSpeechInput? = null
    private var speechOutput: SpeechOutput? = null
    private var tone: ToneGenerator? = null
    private var stateWatcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        settings = WakeSettings(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> if (!started) begin() else {
                // Every startForegroundService() must be answered with startForeground().
                startForeground(NOTIFICATION_ID, notification(_status.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            }
            else -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun begin() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("Microphone permission not granted")
            return
        }
        createChannel()
        try {
            startForeground(NOTIFICATION_ID, notification(WakeStatus.Starting), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException / SecurityException: must be started from the foreground.
            fail("Android did not allow background microphone use. Open the app and start listening again.")
            return
        }
        started = true
        snapshot = settings.load()
        val store = WakeModelStore(this)
        val tuning = snapshot.tuning
        for (language in snapshot.enabled.sortedBy { it.ordinal }) {
            val engine: WakeWordEngine? = when (language) {
                WakeLanguage.ENGLISH -> SherpaWakeEngine(assets, tuning)
                WakeLanguage.RUSSIAN -> store.modelDir(language)?.let { VoskRussianWakeEngine(it, tuning) }
                WakeLanguage.UKRAINIAN -> store.modelDir(language)?.let { VoskUkrainianWakeEngine(it, tuning) }
            }
            if (engine != null) engines.add(engine)
        }
        if (engines.isEmpty()) {
            fail("No wake phrase is enabled with an installed model")
            return
        }
        MicrophoneArbiter.hold(this, MicrophoneArbiter.HOLD_WAKE_LISTENER)
        ownership.setListener(MicOwner.WAKE_LISTENER, ownershipListener)
        for (engine in engines) {
            engine.start(fanout,
                onDetected = { detection -> main.post { onDetected(detection) } },
                onError = { message -> main.post { engineFailed(engine, message) } })
        }
        speechOutput = SpeechOutput(this)
        stateWatcher = scope.launch {
            ownership.state.collect { state ->
                if (waitingForFreeMic && state.active == null && !state.externalActive) acquire()
            }
        }
        acquire()
    }

    /** Request WAKE_LISTENER and start capture if granted. */
    private fun acquire() {
        if (!started) return
        when (val result = ownership.request(MicOwner.WAKE_LISTENER)) {
            is MicRequestResult.Granted -> {
                waitingForFreeMic = false
                if (!responding) startCapture()
            }
            is MicRequestResult.Denied -> {
                waitingForFreeMic = true
                if (!responding) publish(WakeStatus.Suspended(result.reason.message))
            }
        }
    }

    private val ownershipListener = object : MicOwnershipListener {
        override fun onSuspended(owner: MicOwner, reason: MicSuspendReason, willResume: Boolean) {
            // May be called on any thread; stop capture right away, then update state on main.
            capturing = false
            main.post {
                if (!started) return@post
                stopCapture()
                if (!responding) publish(WakeStatus.Suspended(MicrophoneArbiter.describe(reason)))
            }
        }

        override fun onResumed(owner: MicOwner) {
            main.post {
                if (!started) return@post
                waitingForFreeMic = false
                if (!responding) startCapture()
            }
        }
    }

    // ---- Capture ------------------------------------------------------------------------------------

    @SuppressLint("MissingPermission") // checked in begin(); revocation makes AudioRecord fail and is reported.
    private fun startCapture() {
        if (record != null || !started) return
        if (ownership.owner.value != MicOwner.WAKE_LISTENER) return
        val minBuffer = AudioRecord.getMinBufferSize(WakeDefaults.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) {
            fail("16 kHz microphone capture is not supported on this phone")
            return
        }
        val created = try {
            AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, WakeDefaults.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer, WakeDefaults.FRAME_SAMPLES * 2 * 4))
        } catch (e: RuntimeException) {
            null
        }
        if (created == null || created.state != AudioRecord.STATE_INITIALIZED) {
            created?.release()
            fail("The microphone could not be opened")
            return
        }
        val micLabel = applyMicSource(created)
        try {
            created.startRecording()
        } catch (e: RuntimeException) {
            created.release()
            restoreMicSource()
            fail("The microphone could not be started")
            return
        }
        record = created
        capturing = true
        for (engine in engines) engine.reset()
        captureThread = Thread({ captureLoop(created) }, "wake-capture").apply { isDaemon = true; start() }
        publish(WakeStatus.Listening(engines.map { it.language }.toSet(), micLabel))
    }

    private fun captureLoop(source: AudioRecord) {
        val buffer = ShortArray(WakeDefaults.FRAME_SAMPLES)
        while (capturing) {
            val n = source.read(buffer, 0, buffer.size)
            if (n < 0) {
                if (capturing) main.post { if (record === source) { stopCapture(); fail("Microphone read error ($n)") } }
                return
            }
            if (n > 0 && capturing) fanout.publish(buffer, n)
        }
    }

    private fun stopCapture() {
        capturing = false
        val r = record ?: return
        record = null
        try { r.stop() } catch (_: RuntimeException) {}
        captureThread?.let { try { it.join(500) } catch (_: InterruptedException) {} }
        captureThread = null
        r.release()
        restoreMicSource()
        fanout.clear()
    }

    /**
     * Phone microphone by default. "Prefer Bluetooth headset" routes capture to a Bluetooth SCO/LE headset (possibly the
     * glasses) by selecting it as the communication device. Trade-off: SCO switches the headset to the low-quality
     * call profile, so media audio on the headset is degraded while listening. Falls back to the phone mic.
     */
    private fun applyMicSource(r: AudioRecord): String {
        if (snapshot.micSource != WakeMicSource.BLUETOOTH_HEADSET) return "phone microphone"
        val am = getSystemService(AudioManager::class.java) ?: return "phone microphone"
        val device = am.availableCommunicationDevices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        } ?: return "phone microphone (no Bluetooth headset)"
        // Never override a call or another app's communication routing.
        if (am.mode == AudioManager.MODE_IN_CALL || am.communicationDevice?.type == device.type) {
            r.setPreferredDevice(inputFor(am, device.type))
            return "Bluetooth headset (" + device.productName + ")"
        }
        return if (am.setCommunicationDevice(device)) {
            setCommunicationDevice = true
            r.setPreferredDevice(inputFor(am, device.type))
            "Bluetooth headset (" + device.productName + ")"
        } else "phone microphone (Bluetooth headset unavailable)"
    }

    private fun inputFor(am: AudioManager, type: Int): AudioDeviceInfo? =
        am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == type }

    private fun restoreMicSource() {
        if (!setCommunicationDevice) return
        setCommunicationDevice = false
        try { getSystemService(AudioManager::class.java)?.clearCommunicationDevice() } catch (_: RuntimeException) {}
    }

    // ---- Detection and response ---------------------------------------------------------------------

    private fun onDetected(detection: WakeDetection) {
        if (!started || responding || record == null) return
        responding = true
        settings.recordDetection(detection.language)
        stopCapture()
        for (engine in engines) engine.reset()
        publish(WakeStatus.Detected(detection.language, detection.confidence))
        chime()
        // Let the chime finish so the recognizer does not hear it.
        main.postDelayed({ if (started && responding) listenForQuestion(detection.language) }, CHIME_MS + 150L)
    }

    private fun chime() {
        try {
            val t = tone ?: ToneGenerator(AudioManager.STREAM_MUSIC, 70).also { tone = it }
            t.startTone(ToneGenerator.TONE_PROP_BEEP2, CHIME_MS.toInt())
        } catch (e: RuntimeException) {
            Log.w(TAG, "Chime unavailable: " + e.message)
        }
    }

    private fun listenForQuestion(language: WakeLanguage) {
        publish(WakeStatus.Responding(language, "Listening for your question (" + language.speechTag + ")"))
        val input = AndroidSpeechInput(this, ownership, preferOnDevice = true, maxListenMs = QUESTION_MAX_MS)
        speechInput = input
        input.start(language.speechTag) { event ->
            when (event) {
                is SpeechInputEvent.Final -> {
                    closeInput(input)
                    val text = event.alternatives.firstOrNull()?.trim().orEmpty()
                    if (text.isEmpty()) finishWithError(language, WakeMessages.Key.NOT_HEARD, "No speech recognized")
                    else askClaude(language, text.take(8000))
                }
                is SpeechInputEvent.Error -> {
                    closeInput(input)
                    finishWithError(language, WakeMessages.Key.NOT_HEARD, event.message)
                }
                is SpeechInputEvent.Denied -> {
                    closeInput(input)
                    finishWithError(language, WakeMessages.Key.MIC_BUSY, event.reason.message)
                }
                is SpeechInputEvent.Cancelled -> {
                    closeInput(input)
                    finishWithError(language, WakeMessages.Key.NOT_HEARD, event.reason)
                }
                else -> Unit
            }
        }
    }

    private fun closeInput(input: AndroidSpeechInput) {
        if (speechInput === input) speechInput = null
        // Terminal events are delivered after the recognizer is destroyed; close() is then a no-op.
        main.post { input.close() }
    }

    private fun askClaude(language: WakeLanguage, question: String) {
        val profile = ServerProfiles(this).selected()
        if (profile == null) {
            finishWithError(language, WakeMessages.Key.NO_SERVER, "Select a remote server first")
            return
        }
        publish(WakeStatus.Responding(language, "Asking Claude…"))
        interaction = scope.launch {
            val reply = try {
                val token = withContext(Dispatchers.IO) { ServerCredentials(this@WakeListenerService).load(profile.id) }
                    ?: throw IllegalStateException("Missing server token")
                ClaudeChatClient(profile, token).ask(question)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                finishWithError(language, WakeMessages.Key.CLAUDE_FAILED, "Claude request failed or timed out")
                return@launch
            }
            speakReply(language, reply)
        }
    }

    private suspend fun speakReply(language: WakeLanguage, reply: String) {
        val voice = VoiceSettings(this).load()
        val tag = voice.resolveResponseLanguage(language.speechTag, Locale.getDefault().toLanguageTag())
        if (!voice.spokenResponses) {
            publish(WakeStatus.Responding(language, "Claude: " + reply.take(200)))
            delay(SHOW_MS)
            finishInteraction()
            return
        }
        publish(WakeStatus.Responding(language, "Speaking reply (" + tag + ")"))
        val problem = speak(reply, tag)
        if (problem != null) {
            publish(WakeStatus.Responding(language, "Reply not spoken: " + problem + ". Claude: " + reply.take(160)))
            delay(SHOW_MS)
        }
        finishInteraction()
    }

    /** Speak [text] in chunks and wait until done. Returns a problem description or null. */
    private suspend fun speak(text: String, tag: String): String? {
        val output = speechOutput ?: return "speech output unavailable"
        withTimeoutOrNull(5_000L) {
            while (output.status.value == SpeechOutputStatus.INITIALIZING) delay(100)
        }
        val max = minOf(TextToSpeech.getMaxSpeechInputLength(), 3_000)
        for (chunk in WakeText.chunks(text, max)) {
            while (output.queueDepth.value >= 6) delay(200)
            when (val result = output.speak(chunk, tag)) {
                is SpeakResult.Queued -> Unit
                is SpeakResult.Rejected -> return result.message
            }
        }
        withTimeoutOrNull(SPEAK_MAX_MS) {
            while (output.queueDepth.value > 0) delay(200)
        }
        return null
    }

    private fun finishWithError(language: WakeLanguage, key: WakeMessages.Key, detail: String) {
        val spoken = WakeMessages.text(key, language)
        publish(WakeStatus.Responding(language, "$detail. Listening again shortly."))
        interaction = scope.launch {
            val tag = language.speechTag
            if (speak(spoken, tag) != null) delay(SHOW_MS)
            finishInteraction()
        }
    }

    /** Back to wake listening if the arbiter still gives us the microphone; otherwise wait for it. */
    private fun finishInteraction() {
        if (!started) return
        responding = false
        if (ownership.owner.value == MicOwner.WAKE_LISTENER) {
            startCapture()
        } else {
            val s = ownership.snapshot()
            if (MicOwner.WAKE_LISTENER in s.suspended) {
                publish(WakeStatus.Suspended(if (s.externalActive) MicrophoneArbiter.describe(s.external) else "microphone in use"))
            } else {
                acquire()
            }
        }
    }

    private fun engineFailed(engine: WakeWordEngine, message: String) {
        if (!started) return
        engine.stop(0)
        engines.remove(engine)
        if (engines.isEmpty()) {
            fail(message)
        } else if (record != null) {
            publish(WakeStatus.Listening(engines.map { it.language }.toSet(), "phone microphone; " + message))
        }
    }

    // ---- Status and notification -------------------------------------------------------------------

    private fun publish(status: WakeStatus) {
        _status.value = status
        if (started) getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(status))
    }

    private fun fail(message: String) {
        _status.value = WakeStatus.Failed(message)
        stopSelf()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Wake phrase listening", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Shown while VisionClaude listens on this phone for a wake phrase"
            setShowBadge(false)
        })
    }

    private fun notification(status: WakeStatus): Notification {
        val stop = PendingIntent.getService(this, 1, Intent(this, WakeListenerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 2, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("VisionClaude wake phrase")
            .setContentText(status.describe() + " · on-device, no audio uploaded")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
    }

    override fun onDestroy() {
        val wasStarted = started
        started = false
        responding = false
        interaction?.cancel()
        stateWatcher?.cancel()
        speechInput?.close()
        speechInput = null
        stopCapture()
        for (engine in engines) engine.stop()
        engines.clear()
        speechOutput?.close()
        speechOutput = null
        tone?.release()
        tone = null
        if (wasStarted) {
            ownership.setListener(MicOwner.WAKE_LISTENER, null)
            ownership.release(MicOwner.WAKE_LISTENER)
            MicrophoneArbiter.release(MicrophoneArbiter.HOLD_WAKE_LISTENER)
        }
        scope.cancel()
        if (_status.value !is WakeStatus.Failed) _status.value = WakeStatus.Off
        super.onDestroy()
    }

    companion object {
        private const val TAG = "WakeListener"
        private const val ACTION_START = "com.visionclaude.wake.START"
        private const val ACTION_STOP = "com.visionclaude.wake.STOP"
        private const val CHANNEL_ID = "visionclaude_wake"
        private const val NOTIFICATION_ID = 4711
        private const val CHIME_MS = 150L
        private const val QUESTION_MAX_MS = 10_000L
        private const val SPEAK_MAX_MS = 180_000L
        private const val SHOW_MS = 4_000L

        private val _status = MutableStateFlow<WakeStatus>(WakeStatus.Off)
        /** Live status for the Voice dialog (process-wide). */
        val status: StateFlow<WakeStatus> = _status.asStateFlow()

        /**
         * Start listening. Call only from a visible activity (Android 14 forbids starting a microphone
         * foreground service from the background) after RECORD_AUDIO has been granted.
         */
        fun start(context: Context) {
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                _status.value = WakeStatus.Failed("Microphone permission not granted")
                return
            }
            _status.value = WakeStatus.Starting
            try {
                context.startForegroundService(Intent(context, WakeListenerService::class.java).setAction(ACTION_START))
            } catch (e: RuntimeException) {
                _status.value = WakeStatus.Failed("Could not start listening: " + (e.message ?: e.javaClass.simpleName).take(120))
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, WakeListenerService::class.java))
            if (_status.value !is WakeStatus.Failed) _status.value = WakeStatus.Off
        }
    }
}
