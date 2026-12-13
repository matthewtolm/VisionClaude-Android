package com.meta.wearable.dat.externalsampleapps.cameraaccess.voice

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/*
 * Pure Kotlin microphone arbiter. Deliberately free of android.* imports so the
 * policy can be exercised on a plain JVM. Android observation (call mode, audio
 * focus, capture silencing) lives in MicrophoneOwnershipAndroid.kt.
 *
 * The process-wide instance is MicrophoneArbiter.ownership (MicrophoneArbiter.kt). Not hardware validated.
 */

/** App-side users of the single phone/glasses microphone. */
enum class MicOwner {
    /** Push-to-talk question for Claude Code. Explicit user action. */
    VOICE_QUERY,
    /** Microphone audio included in a recording. Explicit user action. */
    RECORDING_AUDIO,
    /** Live translation pipeline. Explicit user action. */
    LIVE_TRANSLATION,
    /**
     * Upstream A11yGlass stream-screen microphone mode ("Start Audio"): continuous VoiceCommandManager
     * recognition plus, when connected, AudioStreamManager PCM streaming to the A11yGlass processing server.
     * Explicit user action. Not resumable: a suspension turns the mode off and the user must re-enable it.
     */
    MIC_MODE,
    /** Local wake-phrase listener (WakeListenerService). Background, lowest priority. Not hardware-validated. */
    WAKE_LISTENER;

    val isExplicitUserAction: Boolean get() = this != WAKE_LISTENER

    /** Whether the owner may be handed the microphone back after a suspension. */
    val resumable: Boolean get() = this != VOICE_QUERY && this != MIC_MODE
}

/** Observed use of the microphone or audio path by something outside this app. */
enum class ExternalMicUse {
    /** Telephony call in progress (AudioManager MODE_IN_CALL / call screening). */
    PHONE_CALL,
    /** VoIP or other communication session (AudioManager MODE_IN_COMMUNICATION), when attribution is enabled. */
    COMMUNICATION_SESSION,
    /** Transient audio focus loss to another app, e.g. an assistant prompt. */
    AUDIO_FOCUS_TRANSIENT_LOSS,
    /** Android silenced this app's capture because a higher-priority client (call, assistant) is capturing. */
    CAPTURE_SILENCED,
    /** Native assistant activity reported by a future, explicitly supported signal. No such signal exists yet. */
    NATIVE_ASSISTANT
}

sealed class MicDenial {
    abstract val message: String

    data class ExternalActive(val uses: Set<ExternalMicUse>) : MicDenial() {
        override val message: String
            get() = "The microphone is in use outside VisionClaude (" +
                uses.joinToString { it.name.lowercase().replace('_', ' ') } + ")"
    }

    /** A recording owns the microphone; it is never silently stopped for a query. */
    data class RecordingActive(val requester: MicOwner) : MicDenial() {
        override val message: String
            get() = if (requester == MicOwner.VOICE_QUERY)
                "Recording is using the microphone. Stop recording audio first, or type the question instead."
            else "Recording is using the microphone. Stop recording audio first."
    }

    data class Busy(val holder: MicOwner, val requester: MicOwner) : MicDenial() {
        override val message: String
            get() = "The microphone is busy with " + holder.name.lowercase().replace('_', ' ')
    }
}

sealed class MicRequestResult {
    /** [preempted] is the background owner (only ever WAKE_LISTENER) that was suspended to make room. */
    data class Granted(val preempted: MicOwner? = null) : MicRequestResult()
    data class Denied(val reason: MicDenial) : MicRequestResult()
}

sealed class MicSuspendReason {
    data class External(val uses: Set<ExternalMicUse>) : MicSuspendReason()
    data class Preempted(val by: MicOwner) : MicSuspendReason()
}

interface MicOwnershipListener {
    /**
     * The owner no longer holds the microphone and must stop capturing immediately.
     * If [willResume] is false (VOICE_QUERY) the session is over and the owner must not expect onResumed.
     */
    fun onSuspended(owner: MicOwner, reason: MicSuspendReason, willResume: Boolean)

    /** The owner holds the microphone again after a suspension and may restart capture. */
    fun onResumed(owner: MicOwner)
}

data class MicOwnershipState(
    /** App owner currently allowed to capture, or null. */
    val active: MicOwner? = null,
    /** External uses currently observed. Non-empty means no app owner may capture. */
    val external: Set<ExternalMicUse> = emptySet(),
    /** Suspended resumable owners, oldest first; the last entry resumes first. */
    val suspended: List<MicOwner> = emptyList()
) {
    val externalActive: Boolean get() = external.isNotEmpty()
}

/**
 * Thread-safe arbiter. Rules:
 * - Observed external use (call, native assistant, capture silencing, transient focus loss) always wins:
 *   the active app owner is suspended and notified; requests are denied until it ends.
 * - Explicit user actions (VOICE_QUERY, RECORDING_AUDIO, LIVE_TRANSLATION) pre-empt WAKE_LISTENER,
 *   which resumes when the explicit owner releases.
 * - Explicit owners never pre-empt each other. In particular, RECORDING_AUDIO is never stopped by a
 *   VOICE_QUERY; the query is denied with [MicDenial.RecordingActive].
 * - WAKE_LISTENER never pre-empts anything.
 *
 * Listener callbacks are delivered outside the internal lock on the calling thread; listeners that
 * touch Android objects must post to their own thread.
 */
class MicrophoneOwnership {
    private val lock = Any()
    private var current = MicOwnershipState()
    private val listeners = HashMap<MicOwner, MicOwnershipListener>()

    private val _state = MutableStateFlow(current)
    val state: StateFlow<MicOwnershipState> = _state.asStateFlow()

    private val _owner = MutableStateFlow<MicOwner?>(null)
    /** Current app owner (null when free, external or all owners suspended). */
    val owner: StateFlow<MicOwner?> = _owner.asStateFlow()

    private sealed class Note {
        data class Suspended(val owner: MicOwner, val reason: MicSuspendReason, val willResume: Boolean) : Note()
        data class Resumed(val owner: MicOwner) : Note()
    }

    fun setListener(owner: MicOwner, listener: MicOwnershipListener?) {
        synchronized(lock) {
            if (listener == null) listeners.remove(owner) else listeners[owner] = listener
        }
    }

    fun snapshot(): MicOwnershipState = synchronized(lock) { current }

    fun request(owner: MicOwner): MicRequestResult {
        val notes = ArrayList<Note>()
        val result: MicRequestResult
        synchronized(lock) {
            val s = current
            val active = s.active
            result = when {
                s.externalActive -> MicRequestResult.Denied(MicDenial.ExternalActive(s.external))
                active == owner -> MicRequestResult.Granted()
                active == null -> {
                    // A suspended owner re-requesting simply takes it back; drop it from the stack.
                    publish(s.copy(active = owner, suspended = s.suspended - owner))
                    MicRequestResult.Granted()
                }
                active == MicOwner.WAKE_LISTENER && owner.isExplicitUserAction -> {
                    publish(s.copy(active = owner, suspended = s.suspended - owner - active + active))
                    notes.add(Note.Suspended(active, MicSuspendReason.Preempted(owner), true))
                    MicRequestResult.Granted(preempted = active)
                }
                active == MicOwner.RECORDING_AUDIO -> MicRequestResult.Denied(MicDenial.RecordingActive(owner))
                else -> MicRequestResult.Denied(MicDenial.Busy(active, owner))
            }
        }
        deliver(notes)
        return result
    }

    /** Release ownership. Safe to call when not holding it (no-op), including from cleanup paths. */
    fun release(owner: MicOwner) {
        val notes = ArrayList<Note>()
        synchronized(lock) {
            val s = current
            if (s.active == owner) {
                if (!s.externalActive && s.suspended.isNotEmpty()) {
                    val next = s.suspended.last()
                    publish(s.copy(active = next, suspended = s.suspended.dropLast(1)))
                    notes.add(Note.Resumed(next))
                } else {
                    publish(s.copy(active = null))
                }
            } else if (owner in s.suspended) {
                publish(s.copy(suspended = s.suspended - owner))
            }
        }
        deliver(notes)
    }

    /** Report that an external use started. Idempotent per [use]. */
    fun externalStarted(use: ExternalMicUse) {
        val notes = ArrayList<Note>()
        synchronized(lock) {
            val s = current
            if (use in s.external) return
            val external = s.external + use
            val active = s.active
            if (active == null) {
                publish(s.copy(external = external))
            } else {
                val stack = if (active.resumable) s.suspended - active + active else s.suspended
                publish(MicOwnershipState(active = null, external = external, suspended = stack))
                notes.add(Note.Suspended(active, MicSuspendReason.External(external), active.resumable))
            }
        }
        deliver(notes)
    }

    /** Report that an external use ended. When none remain, the most recent suspended owner resumes. */
    fun externalEnded(use: ExternalMicUse) {
        val notes = ArrayList<Note>()
        synchronized(lock) {
            val s = current
            if (use !in s.external) return
            val external = s.external - use
            if (external.isEmpty() && s.active == null && s.suspended.isNotEmpty()) {
                val next = s.suspended.last()
                publish(MicOwnershipState(active = next, external = external, suspended = s.suspended.dropLast(1)))
                notes.add(Note.Resumed(next))
            } else {
                publish(s.copy(external = external))
            }
        }
        deliver(notes)
    }

    /** Called with the lock held. */
    private fun publish(next: MicOwnershipState) {
        current = next
        _state.value = next
        _owner.value = next.active
    }

    private fun deliver(notes: List<Note>) {
        for (note in notes) {
            when (note) {
                is Note.Suspended -> {
                    val listener = synchronized(lock) { listeners[note.owner] }
                    listener?.onSuspended(note.owner, note.reason, note.willResume)
                }
                is Note.Resumed -> {
                    val listener = synchronized(lock) { listeners[note.owner] }
                    listener?.onResumed(note.owner)
                }
            }
        }
    }
}
