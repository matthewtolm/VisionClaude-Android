package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Process-wide microphone arbiter (same `object` singleton pattern as upstream OnDeviceProcessorManager).
 *
 * [ownership] is the single [MicrophoneOwnership] every app microphone user must go through.
 * The [AndroidMicrophoneObserver] that feeds it call mode and capture silencing runs while at least one
 * hold is active: the activity is in the foreground ([HOLD_FOREGROUND]), remote recording holds
 * RECORDING_AUDIO ([HOLD_RECORDING_AUDIO]), the upstream mic mode is on ([HOLD_MIC_MODE]), or the wake listener
 * service runs ([HOLD_WAKE_LISTENER]).
 * The hold for an owner must be taken before [MicrophoneOwnership.request], so a call that started while
 * the observer was closed is re-read (and a call that ended is cleared) before the request is decided.
 *
 * Holds are keyed, so taking or releasing the same hold twice is harmless. Main thread only.
 * Not hardware validated.
 */
object MicrophoneArbiter {
    const val HOLD_FOREGROUND = "foreground"
    const val HOLD_RECORDING_AUDIO = "recording-audio"
    const val HOLD_MIC_MODE = "mic-mode"
    const val HOLD_WAKE_LISTENER = "wake-listener"
    private const val TAG = "MicrophoneArbiter"

    val ownership = MicrophoneOwnership()

    private val holds = LinkedHashSet<String>()
    private var observer: AndroidMicrophoneObserver? = null

    /** True while Android signals are being observed. */
    val observing: Boolean get() = observer != null

    fun hold(context: Context, key: String) {
        check(Looper.myLooper() == Looper.getMainLooper())
        holds.add(key)
        if (observer != null) return
        val created = AndroidMicrophoneObserver(context.applicationContext, ownership)
        try {
            created.start()
            observer = created
        } catch (e: RuntimeException) {
            // The arbiter still coordinates app owners; only external-use detection is unavailable.
            Log.w(TAG, "Microphone observer unavailable: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    fun release(key: String) {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (!holds.remove(key) || holds.isNotEmpty()) return
        val current = observer ?: return
        observer = null
        try { current.close() } catch (e: RuntimeException) {
            Log.w(TAG, "Microphone observer close failed: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    fun describe(reason: MicSuspendReason): String = when (reason) {
        is MicSuspendReason.External -> describe(reason.uses)
        is MicSuspendReason.Preempted -> reason.by.name.lowercase().replace('_', ' ')
    }

    fun describe(uses: Set<ExternalMicUse>): String = uses.joinToString { use ->
        when (use) {
            ExternalMicUse.PHONE_CALL -> "phone call"
            ExternalMicUse.COMMUNICATION_SESSION -> "call or communication app"
            ExternalMicUse.AUDIO_FOCUS_TRANSIENT_LOSS -> "another app took audio focus"
            ExternalMicUse.CAPTURE_SILENCED -> "another app or the system is using the microphone"
            ExternalMicUse.NATIVE_ASSISTANT -> "native assistant"
        }
    }
}

/**
 * Routes the upstream A11yGlass stream-screen microphone mode (VoiceCommandManager recognition plus
 * AudioStreamManager streaming) through [MicrophoneArbiter] as [MicOwner.MIC_MODE].
 *
 * MIC_MODE is not resumable: when external use (e.g. a phone call) suspends it, [onLost] is called on the
 * main thread with a user-facing message and the caller must turn the mode off. Main thread only.
 */
class MicModeGate(context: Context, private val onLost: (String) -> Unit) {
    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var held = false
    private var generation = 0

    /** @return null when granted (or already held), otherwise a user-facing reason; the mode must not start. */
    fun acquire(): String? {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (held) return null
        MicrophoneArbiter.hold(app, MicrophoneArbiter.HOLD_MIC_MODE)
        val id = ++generation
        val ownership = MicrophoneArbiter.ownership
        ownership.setListener(MicOwner.MIC_MODE, listener(id))
        return when (val result = ownership.request(MicOwner.MIC_MODE)) {
            is MicRequestResult.Granted -> {
                held = true
                null
            }
            is MicRequestResult.Denied -> {
                ownership.setListener(MicOwner.MIC_MODE, null)
                MicrophoneArbiter.release(MicrophoneArbiter.HOLD_MIC_MODE)
                "Microphone unavailable: " + result.reason.message
            }
        }
    }

    /** Idempotent; safe from every stop and cleanup path. */
    fun release() {
        check(Looper.myLooper() == Looper.getMainLooper())
        generation += 1
        if (!held) return
        held = false
        MicrophoneArbiter.ownership.setListener(MicOwner.MIC_MODE, null)
        MicrophoneArbiter.ownership.release(MicOwner.MIC_MODE)
        MicrophoneArbiter.release(MicrophoneArbiter.HOLD_MIC_MODE)
    }

    private fun listener(id: Int) = object : MicOwnershipListener {
        override fun onSuspended(owner: MicOwner, reason: MicSuspendReason, willResume: Boolean) {
            val text = MicrophoneArbiter.describe(reason)
            main.post {
                if (id != generation || !held) return@post
                release()
                onLost("Microphone turned off: $text. Turn it on again when it is free.")
            }
        }

        override fun onResumed(owner: MicOwner) {
            // MIC_MODE is not resumable; the arbiter never resumes it.
        }
    }
}
