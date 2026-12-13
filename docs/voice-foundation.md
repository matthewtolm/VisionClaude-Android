# Voice foundation (Phase 9, no wake word)

Status: source added under `android-overlay/` (package `com.meta.wearable.dat.externalsampleapps.cameraaccess.voice`). It is **not wired into any screen**, **not compiled by Android CI yet** (as of this commit), and **not validated on a phone or on the glasses**. Nothing here establishes hardware, routing, latency or language-coverage claims.

## What exists

| File | Purpose | Android imports |
|---|---|---|
| `MicrophoneOwnership.kt` | Thread-safe arbiter for the single microphone: owners, external state, priority rules, `StateFlow`s, suspend/resume callbacks | none (pure Kotlin + kotlinx.coroutines) |
| `MicrophoneOwnershipAndroid.kt` | `AndroidMicrophoneObserver`: feeds call mode, transient audio-focus loss and capture silencing into the arbiter | yes |
| `AudioRouteMonitor.kt` | Reports input/output route (Bluetooth SCO / LE headset, wired, USB, built-in) as a `StateFlow<AudioRoute>`; never changes routing | yes |
| `LanguageTags.kt` | BCP-47 validation (java.util.Locale round trip), RTL detection, explicit language fallback policy | none |
| `VoiceSettingsModel.kt` | `VoiceSettingsSnapshot` and language resolution rules; `VoiceFeatures.HEY_CLAUDE_AVAILABLE = false` | none |
| `VoiceSettings.kt` | SharedPreferences persistence (`visionclaude_voice`) | yes |
| `SpeechInput.kt` | `SpeechInput` interface + `AndroidSpeechInput` (push-to-talk `SpeechRecognizer`) | yes |
| `SpeechOutput.kt` | `TextToSpeech` wrapper: language selection, disclosed fallback, bounded queue, `stop()` | yes |
| `jvm-checks/VoiceCoreChecks.kt` | Plain-JVM checks for the pure files. Not copied into the app (the assembly script only copies `android-overlay/*.kt`) | none |

`scripts/assemble_android.py` needed no change: it places each top-level overlay file by its `package` line, so these land in a new `.../cameraaccess/voice/` directory of the pinned A11yGlass upstream (`0d323e2f8fe1d39e40c612b14dc8cda2f4251b33`, minSdk 31, compileSdk 35). Only existing dependencies are used (Android framework, kotlinx-coroutines).

## What does not exist

- No wake word. `Hey Claude` is stored only as a preference, labelled "not available yet", and has no effect (`heyClaudeEnabled` is always false).
- No standby listening and no follow-up listening (the follow-up setting exists, off by default, unused).
- No claims about native `Hey Meta`: nothing here interacts with it, and Android exposes no documented signal for it. `ExternalMicUse.NATIVE_ASSISTANT` is reserved for a future, explicitly supported signal; today Hey Meta could only be noticed indirectly if it causes a call-mode change, transient focus loss or silencing of our own capture.
- No routing changes: nothing starts Bluetooth SCO or sets a communication device.
- No UI, no wiring into `StreamViewModel`, `RemoteVideoCapture`, recording or chat.
- No hardware validation, no measured latency, no language-coverage validation.

## Microphone ownership rules

Owners: `VOICE_QUERY`, `RECORDING_AUDIO`, `LIVE_TRANSLATION` (explicit user actions) and `WAKE_LISTENER` (future, background). External uses: `PHONE_CALL`, `COMMUNICATION_SESSION`, `AUDIO_FOCUS_TRANSIENT_LOSS`, `CAPTURE_SILENCED`, `NATIVE_ASSISTANT`.

1. External use always wins. The active owner is suspended and notified (`onSuspended`); every request is denied with `MicDenial.ExternalActive` until all external uses end. Resumable owners then get the microphone back (`onResumed`), most recent first.
2. `VOICE_QUERY` is not resumable: if interrupted, the query is cancelled and a new push-to-talk is required.
3. Explicit user actions pre-empt `WAKE_LISTENER`, which resumes after the explicit owner releases.
4. Explicit owners never pre-empt each other. A voice query (or live translation) while `RECORDING_AUDIO` is active is refused with `MicDenial.RecordingActive` and a user-facing message; the recording is never silently stopped.
5. `release(owner)` is idempotent and safe in all cleanup paths; an owner released while suspended is dropped and not resumed.

Callbacks run on the thread that changed the state, outside the arbiter lock; Android users post to their own thread (`AndroidSpeechInput` does).

Android signals (`AndroidMicrophoneObserver`, main thread):
- `MODE_IN_CALL` / `MODE_CALL_SCREENING` -> `PHONE_CALL` (no `READ_PHONE_STATE` permission needed or added).
- `MODE_IN_COMMUNICATION` -> `COMMUNICATION_SESSION` only if `treatCommunicationModeAsExternal = true`. Default off because the upstream A11yGlass `TextToSpeechManager` sets this mode itself and Android does not report which app set it.
- Transient audio-focus loss while we hold focus via `requestFocus()` -> `AUDIO_FOCUS_TRANSIENT_LOSS`. Permanent loss (e.g. music) is not treated as microphone use.
- `AudioRecordingConfiguration.isClientSilenced` on one of our own captures -> `CAPTURE_SILENCED`. After our capture stops we cannot observe when the other client finishes, so owners resume after a 10 s hold-off (or immediately if a live capture is no longer silenced).
- Closing the observer clears the external uses it reported, because it can no longer observe them.

Existing upstream/overlay microphone users (`AudioStreamManager`, upstream continuous `VoiceCommandManager`, `RemoteVideoCapture` audio) are **not yet** routed through the arbiter. Until they are, the arbiter only coordinates the new classes. Wiring them is the next integration step and needs review of `StreamViewModel` and `RemoteVideoCapture`.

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

Local result at the time of writing: 54 checks, 0 failures. Additionally, all voice files compiled with kotlinc 2.1.20 against the Android API 35 `android.jar` and coroutines 1.7.3. That is not a Gradle/AGP build: Android lint (API-level checks) and the real project compile still need Android CI.

## Next steps

1. Android CI compile of this batch.
2. Route existing microphone users (remote recording audio, upstream audio streaming and voice commands) through `MicrophoneOwnership`.
3. Push-to-talk UI in Ask Claude with route display, recognizer disclosure and permission flow; spoken responses via `SpeechOutput`.
4. Hardware tests: phone mic vs glasses route, calls during recording/query, Hey Meta coexistence, TTS through glasses, languages.
5. Wake-word engine decision (above), then `WAKE_LISTENER`.
