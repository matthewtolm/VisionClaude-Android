# Voice foundation (Phase 9, no wake word)

Status: source added under `android-overlay/` (package `com.meta.wearable.dat.externalsampleapps.cameraaccess.voice`). Since batch 3 the microphone arbiter is wired into the existing microphone users (remote recording audio and the upstream mic mode, see "Routed microphone users"); push-to-talk (`SpeechInput`) and `SpeechOutput` are still **not wired into any screen**. Batch 3 was compile-checked locally only (see below), **not by an Android Gradle build**, and **nothing is validated on a phone or on the glasses**. Nothing here establishes hardware, routing, latency or language-coverage claims.

## What exists

| File | Purpose | Android imports |
|---|---|---|
| `MicrophoneOwnership.kt` | Thread-safe arbiter for the single microphone: owners, external state, priority rules, `StateFlow`s, suspend/resume callbacks | none (pure Kotlin + kotlinx.coroutines) |
| `MicrophoneArbiter.kt` | Process-wide `MicrophoneArbiter` object (the single `MicrophoneOwnership` plus keyed observer holds) and `MicModeGate` for the upstream mic mode | yes |
| `MicrophoneOwnershipAndroid.kt` | `AndroidMicrophoneObserver`: feeds call mode, transient audio-focus loss and capture silencing into the arbiter | yes |
| `AudioRouteMonitor.kt` | Reports input/output route (Bluetooth SCO / LE headset, wired, USB, built-in) as a `StateFlow<AudioRoute>`; never changes routing | yes |
| `LanguageTags.kt` | BCP-47 validation (java.util.Locale round trip), RTL detection, explicit language fallback policy | none |
| `VoiceSettingsModel.kt` | `VoiceSettingsSnapshot` and language resolution rules; `VoiceFeatures.HEY_CLAUDE_AVAILABLE = false` | none |
| `VoiceSettings.kt` | SharedPreferences persistence (`visionclaude_voice`) | yes |
| `SpeechInput.kt` | `SpeechInput` interface + `AndroidSpeechInput` (push-to-talk `SpeechRecognizer`) | yes |
| `SpeechOutput.kt` | `TextToSpeech` wrapper: language selection, disclosed fallback, bounded queue, `stop()` | yes |
| `jvm-checks/VoiceCoreChecks.kt` | Plain-JVM checks for the pure files. Not copied into the app (the assembly script only copies `android-overlay/*.kt`) | none |

`scripts/assemble_android.py` places each top-level overlay file by its `package` line, so these land in a new `.../cameraaccess/voice/` directory of the pinned A11yGlass upstream (`0d323e2f8fe1d39e40c612b14dc8cda2f4251b33`, minSdk 31, compileSdk 35). Only existing dependencies are used (Android framework, kotlinx-coroutines).

## What does not exist

- No wake word. `Hey Claude` is stored only as a preference, labelled "not available yet", and has no effect (`heyClaudeEnabled` is always false).
- No standby listening and no follow-up listening (the follow-up setting exists, off by default, unused).
- No claims about native `Hey Meta`: nothing here interacts with it, and Android exposes no documented signal for it. `ExternalMicUse.NATIVE_ASSISTANT` is reserved for a future, explicitly supported signal; today Hey Meta could only be noticed indirectly if it causes a call-mode change, transient focus loss or silencing of our own capture.
- No routing changes: nothing starts Bluetooth SCO or sets a communication device.
- No push-to-talk UI and no wiring of `SpeechInput`/`SpeechOutput` into chat. (Microphone ownership itself is wired into `StreamViewModel` and `RemoteVideoCapture`; see below.)
- No hardware validation, no measured latency, no language-coverage validation.

## Microphone ownership rules

Owners: `VOICE_QUERY`, `RECORDING_AUDIO`, `LIVE_TRANSLATION`, `MIC_MODE` (explicit user actions) and `WAKE_LISTENER` (future, background). `MIC_MODE` (added in batch 3) is the upstream A11yGlass stream-screen "Start Audio" mode. External uses: `PHONE_CALL`, `COMMUNICATION_SESSION`, `AUDIO_FOCUS_TRANSIENT_LOSS`, `CAPTURE_SILENCED`, `NATIVE_ASSISTANT`.

1. External use always wins. The active owner is suspended and notified (`onSuspended`); every request is denied with `MicDenial.ExternalActive` until all external uses end. Resumable owners then get the microphone back (`onResumed`), most recent first.
2. `VOICE_QUERY` and `MIC_MODE` are not resumable: if interrupted, the query is cancelled (a new push-to-talk is required) and the mic mode is turned off (the user turns it on again).
3. Explicit user actions pre-empt `WAKE_LISTENER`, which resumes after the explicit owner releases.
4. Explicit owners never pre-empt each other. A voice query, live translation or mic mode while `RECORDING_AUDIO` is active is refused with `MicDenial.RecordingActive` and a user-facing message (only the voice-query message suggests typing instead); the recording is never silently stopped.
5. `release(owner)` is idempotent and safe in all cleanup paths; an owner released while suspended is dropped and not resumed.

Callbacks run on the thread that changed the state, outside the arbiter lock; Android users post to their own thread (`AndroidSpeechInput` does).

Android signals (`AndroidMicrophoneObserver`, main thread):
- `MODE_IN_CALL` / `MODE_CALL_SCREENING` -> `PHONE_CALL` (no `READ_PHONE_STATE` permission needed or added).
- `MODE_IN_COMMUNICATION` -> `COMMUNICATION_SESSION` only if `treatCommunicationModeAsExternal = true`. Default off because the upstream A11yGlass `TextToSpeechManager` sets this mode itself and Android does not report which app set it.
- Transient audio-focus loss while we hold focus via `requestFocus()` -> `AUDIO_FOCUS_TRANSIENT_LOSS`. Permanent loss (e.g. music) is not treated as microphone use.
- `AudioRecordingConfiguration.isClientSilenced` on one of our own captures -> `CAPTURE_SILENCED`. After our capture stops we cannot observe when the other client finishes, so owners resume after a 10 s hold-off (or immediately if a live capture is no longer silenced).
- Closing the observer clears focus loss and capture silencing (they belong to our own, released, focus and captures) but keeps `PHONE_CALL` / `COMMUNICATION_SESSION` (fail closed); the next `start()` re-reads the audio mode and clears them if the call is over.

## Process-wide arbiter and observer lifecycle

`MicrophoneArbiter` (an `object`, like upstream `OnDeviceProcessorManager`) owns the single `MicrophoneOwnership` instance. The `AndroidMicrophoneObserver` runs while at least one keyed hold exists and is closed when the last hold is released:

| Hold | Taken | Released |
|---|---|---|
| `foreground` | `MainActivity.onStart` (assembly patch) | `MainActivity.onStop` |
| `recording-audio` | `RemoteVideoCapture` just before requesting `RECORDING_AUDIO` | whenever `RECORDING_AUDIO` is released or denied |
| `mic-mode` | `MicModeGate.acquire` just before requesting `MIC_MODE` | `MicModeGate.release` or denial |

So the observer keeps running while recording audio or mic mode is active even when a phone call puts the dialer in the foreground. Every requester takes its hold before `request()`, so a call already in progress is read by `start()` and the request is denied. A hold that fails to start the observer (AudioManager unavailable or a registration exception) is logged; the arbiter still coordinates app owners and the next hold retries. Main thread only.

## Routed microphone users (batch 3)

| User | Captures with | Owner | On denial | On external use (call etc.) |
|---|---|---|---|---|
| Remote recording audio (`RemoteVideoCapture`) | upstream `AudioStreamManager` (`AudioRecord`, 24 kHz mono PCM) | `RECORDING_AUDIO` (resumable) | recording starts **video-only**; status shows `video only: <reason>` | capture stops, video continues, status shows `audio paused (<reason>), video continues`; audio restarts after the suspension only if the recording is still active |
| Upstream mic mode: `StreamViewModel.toggleAudioStreaming` and `startAudioStreaming` (upstream `VoiceCommandManager` continuous `SpeechRecognizer` + `AudioStreamManager` streaming to the A11yGlass server when connected) | `SpeechRecognizer` service, `AudioRecord` | `MIC_MODE` (not resumable) | mode does not start; `errorMessage` = `Microphone unavailable: <reason>` | mode turned off (voice commands and streaming stopped, `sendAudioStop` if connected), `errorMessage` = `Microphone turned off: <reason>. Turn it on again when it is free.` |
| Push-to-talk (`AndroidSpeechInput`) | `SpeechRecognizer` | `VOICE_QUERY` | `Denied` event | `Cancelled` event | 

`AndroidSpeechInput` is still not constructed anywhere; when it is wired, pass `MicrophoneArbiter.ownership` and take a hold first. `AudioPlaybackManager` and `TextToSpeechManager` only play audio and are not microphone owners. Native "Hey Meta" is untouched.

Remote recording details:
- `RECORDING_AUDIO` is requested in `RemoteVideoCapture.start()` before `record.start` is sent and before `AudioRecord` is opened (on `record.started`). Missing permission, the mic mode being on, or an arbiter denial all give a video-only recording (`record.start` with `audio:false`) and a visible reason. **Behaviour change:** previously these cases refused to start the recording at all.
- If the microphone cannot be opened, or `AudioStreamManager` stops on its own (read error), the recording continues video-only with `video only: microphone could not start` / `microphone interrupted`. **Behaviour change:** previously this finished the whole recording. Invalid PCM packets and audio transport failures still finish it as before.
- `RECORDING_AUDIO` is released on every path: `finish()`, `stop()` (disconnect, retry, auth block, server `record.stopped`, camera stopped, `onCleared`), safety stop, denial and microphone failure.
- Audio gaps: PCM2 timestamps come from the capture sample position. When capture restarts after a suspension, the next chunk is stamped with the current session time (never earlier than the end of audio already sent). Nothing is sent during the pause; the server's `SegmentAudio.append` fills the missing samples with silence, so elapsed time is never compressed. Stale chunks from before a suspension are discarded by a capture generation counter.
- The upstream mic-mode guard added earlier (`Stop remote recording before changing microphone mode`) stays; `microphoneReserved` now means "holds or is suspended holding `RECORDING_AUDIO`".

## Assembly patches (scripts/assemble_android.py)

All use `patch_once`, which exits with an error unless the anchor occurs exactly once.

| File | Anchor | Purpose |
|---|---|---|
| `stream/StreamViewModel.kt` | `private val voiceCommandManager = VoiceCommandManager(application)` | add `micGate` (`MicModeGate`) |
| `stream/StreamViewModel.kt` | `// Voice commands always start with the mic` (in `toggleAudioStreaming`) | request `MIC_MODE` before starting voice commands/streaming; on denial show the reason and return |
| `stream/StreamViewModel.kt` | `val started = audioStreamManager.startRecording { audioChunk ->` (in `startAudioStreaming`) | same request for the audio-only path |
| `stream/StreamViewModel.kt` | `errorMessage = "Failed to start audio recording"` | release `MIC_MODE` if `AudioRecord` failed |
| `stream/StreamViewModel.kt` | `fun stopAudioStreaming() {` and `private fun stopVoiceCommands() {` | release `MIC_MODE` (idempotent) on every stop path, including `stopStream` and `onCleared` |
| `stream/StreamViewModel.kt` | before `private fun stopVoiceCommands() {` | add `micModeLost(message)` that turns the mode off on external use |
| `MainActivity.kt` | `override fun onStart() {` + `super.onStart()` | `foreground` hold in `onStart`; new `onStop` releases it |
| `audio/TextToSpeechManager.kt` | `private var isInitialized = false`, `private fun routeAudioToBluetooth() {`, `audioManager.mode = AudioManager.MODE_IN_COMMUNICATION`, `tts?.shutdown()`… | remember the mode before setting `MODE_IN_COMMUNICATION`; on `cleanup()` clear the communication device and restore that mode if the mode is still `MODE_IN_COMMUNICATION` (never during a call); skip routing if TTS initialization completes after cleanup |

## TextToSpeechManager and MODE_IN_COMMUNICATION

Upstream `TextToSpeechManager` sets `MODE_IN_COMMUNICATION` and a Bluetooth SCO communication device once, at TTS initialization, and never restored them. It is now restored on `cleanup()` (`StreamViewModel.onCleared`). It is deliberately **not** restored after each utterance: TTS plays with `USAGE_VOICE_COMMUNICATION`, and toggling the mode around every phrase would re-negotiate SCO each time (likely clipping speech) and change upstream routing; that is not a small, safe change. Consequences while the stream view model is alive: Android stays in communication mode, so `COMMUNICATION_SESSION` attribution stays disabled (`treatCommunicationModeAsExternal = false`) and VoIP apps are not detected as external microphone use; regular phone calls (`MODE_IN_CALL`) still are.

## Remaining gaps

- Nothing is hardware validated: call interruption during recording or mic mode, resume after the call, the 10 s silenced hold-off, Bluetooth/glasses routing, Hey Meta coexistence.
- No Android Gradle build or lint has run on batch 3; only the local kotlinc compile check below.
- Native "Hey Meta" has no Android signal; it is only noticed if it causes call mode, focus loss or silencing of our own capture.
- `SpeechRecognizer` captures (upstream voice commands, push-to-talk) run in the recognizer service process: Android does not report them to us, so `CAPTURE_SILENCED` only covers our own `AudioRecord`.
- When the upstream mic mode runs voice commands and `AudioRecord` streaming at once (only while connected to the A11yGlass processing server), Android may silence our own `AudioRecord` in favour of the recognizer; the observer would report `CAPTURE_SILENCED` and the mic mode would turn itself off with a message. Unverified; check on hardware.
- VoIP calls are not detected (see above).
- If a recording's audio is paused or lost for an entire segment, that segment has no audio samples; the server then muxes it without audio (`"audio": false`), and merging such a session reports "Mixed audio and silent segments". Server-side handling (pad a silent track) is outside this workstream.
- No live translation or wake-word user exists yet.

## Audio route reporting

`AudioRouteMonitor` reports `input` with `InputEvidence`:
- `ACTIVE_CAPTURE`: Android's recording configuration for one of this app's own captures names the device. Only then is `bluetoothHeadsetMicInUse` true.
- `COMMUNICATION_DEVICE`: no own capture; this is the device Android would use for communication. Not proof of use.
- `NONE`.

A Bluetooth SCO/LE headset is described as "possibly the glasses": Android does not identify Meta glasses. Captures made by the system speech-recognizer service run in another process and are **not visible** to the monitor, so the microphone used for push-to-talk recognition is not confirmed by this class. Output uses `getAudioDevicesForAttributes` (Android 13+) or the communication device in communication mode.

## Speech input

`AndroidSpeechInput` is push-to-talk only: one utterance per `start()`, ended by `stopListening()`, `cancel()`, a 30 s listening limit or a 40 s hard limit. It checks `RECORD_AUDIO`, acquires `VOICE_QUERY` before creating the recognizer and releases it on every terminal path (result, error, cancel, close, external suspension, exceptions). Partial results are for captions only.

It prefers on-device recognition (`SpeechRecognizer.createOnDeviceSpeechRecognizer` when `isOnDeviceRecognitionAvailable`, plus `EXTRA_PREFER_OFFLINE`). If the on-device recognizer lacks the language it reports `ERROR_LANGUAGE_NOT_SUPPORTED/UNAVAILABLE`; it does not silently fall back. Automatic language uses `EXTRA_ENABLE_LANGUAGE_DETECTION` on Android 13+ and reads the detected language on Android 14+.

**Disclosure:** the app itself never records, streams or uploads audio for recognition. However, when the default recognizer service is used, that service (selected by the device, e.g. Google) may send audio to its own network service depending on device settings and language availability. The user-facing UI must say so before enabling voice input.

## Speech output

`SpeechOutput` uses the installed TTS engine with `USAGE_ASSISTANT`. `speak(text, tag)` returns `Queued` with a `LanguageMatch` (`Exact` or disclosed `RegionalFallback`, e.g. en-AU spoken with en) or a `Rejected` reason: not ready, empty, too long (engine limit, caller must chunk), queue full (default 8), invalid tag, `LanguageUnavailable` (missing voice data or unsupported) or engine error. It never speaks in a different language instead of the requested one. `stop()` stops speech and clears the queue. Whether TTS is offline and whether it plays through the glasses depends on the device and Android routing.

## Settings

UI locale (follow system | tag), recognition language (auto | tag), response language (follow spoken | tag), documentation language (follow response | tag), Hey Claude (stored, not available), follow-up listening (off), spoken responses (on). Tags are validated by `Locale.forLanguageTag` round trip and stored canonically; invalid stored values read as default. `LanguageTags.isRtl` uses the script subtag when present, otherwise a list of RTL languages.

## Open decision: wake-word engine (not chosen)

Candidates for the lead to evaluate; licensing statements below are unverified and must be checked against current license texts and terms before any use:
- **Picovoice Porcupine**: on-device, custom wake words, Android SDK. Commercial product; free tier and access-key terms, model training tied to their console. Verify licensing, account requirement and whether any network check-in occurs.
- **openWakeWord**: open-source detection code (reported Apache-2.0); some pre-trained models and training data reportedly carry non-commercial terms. Python-first; Android would need ONNX/TFLite porting (ONNX Runtime and LiteRT are already upstream dependencies). Verify model licenses.
- **Sensory TrulyHandsfree**: commercial SDK under negotiated license.
- **Vosk / Kaldi keyword spotting**: Apache-2.0 toolkit, larger models, grammar-restricted recognition rather than a dedicated wake-word model; battery cost to measure.
- **microWakeWord / TFLite keyword-spotting models**: small models, Apache-2.0 code reportedly; training data licensing and Android integration effort to verify.
- **Android platform hotword / Meta Voice Invocations**: platform hotword APIs are restricted to privileged assistant apps; Meta Voice Invocations depends on SDK support and approval (see docs/dual-assistant-roadmap.md).

Selection criteria: fully on-device, no standby audio upload, multilingual/localized phrases, false-activation and battery measurements, license compatible with distribution, and coexistence with native Hey Meta on real hardware.

## Running the pure checks

No Android SDK is needed. With a JDK 17, a Kotlin 2.1.x compiler and `kotlinx-coroutines-core-jvm-1.7.3.jar`:

```
cd android-overlay
kotlinc -jvm-target 17 -cp kotlinx-coroutines-core-jvm-1.7.3.jar \
  MicrophoneOwnership.kt LanguageTags.kt VoiceSettingsModel.kt jvm-checks/VoiceCoreChecks.kt -d /tmp/voice-checks
java -cp /tmp/voice-checks:kotlinx-coroutines-core-jvm-1.7.3.jar:$KOTLIN_HOME/lib/kotlin-stdlib.jar \
  com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.VoiceCoreChecksKt
```

Local result at the time of writing (batch 3): 64 checks, 0 failures. Additionally, the voice files, `MicrophoneArbiter.kt`, `RemoteVideoCapture.kt` (with its network/safety dependencies, okhttp 4.12.0 and okio 3.6.0), the upstream `AudioStreamManager.kt`, the patched upstream `TextToSpeechManager.kt` and a harness containing the patched `StreamViewModel` / `MainActivity` members verbatim (with stub collaborators) compiled with kotlinc 2.1.20 against the Android API 35 `android.jar` and coroutines 1.7.3. That is not a Gradle/AGP build: the full patched `StreamViewModel.kt`, Android lint (API-level checks) and the real project compile still need Android CI.

## Next steps

1. Android CI compile of this batch.
2. Android CI build of batch 3 (microphone routing); hardware test of call interruption during recording and mic mode.
3. Push-to-talk UI in Ask Claude with route display, recognizer disclosure and permission flow; spoken responses via `SpeechOutput`.
4. Hardware tests: phone mic vs glasses route, calls during recording/query, Hey Meta coexistence, TTS through glasses, languages.
5. Wake-word engine decision (above), then `WAKE_LISTENER`.
