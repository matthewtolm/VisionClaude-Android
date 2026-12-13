# Voice foundation (Phase 9, with opt-in wake phrases)

Status: source added under `android-overlay/` (package `com.meta.wearable.dat.externalsampleapps.cameraaccess.voice`). Since batch 3 the microphone arbiter is wired into the existing microphone users (remote recording audio and the upstream mic mode, see "Routed microphone users"); push-to-talk (`SpeechInput`) and `SpeechOutput` are used only by the opt-in wake listener (`WakeListenerService`, "Wake phrases" below), not by the chat screen. Batch 3 was compile-checked locally only (see below), **not by an Android Gradle build**, and **nothing is validated on a phone or on the glasses**. Nothing here establishes hardware, routing, latency or language-coverage claims.

## What exists

| File | Purpose | Android imports |
|---|---|---|
| `MicrophoneOwnership.kt` | Thread-safe arbiter for the single microphone: owners, external state, priority rules, `StateFlow`s, suspend/resume callbacks | none (pure Kotlin + kotlinx.coroutines) |
| `MicrophoneArbiter.kt` | Process-wide `MicrophoneArbiter` object (the single `MicrophoneOwnership` plus keyed observer holds) and `MicModeGate` for the upstream mic mode | yes |
| `MicrophoneOwnershipAndroid.kt` | `AndroidMicrophoneObserver`: feeds call mode, transient audio-focus loss and capture silencing into the arbiter | yes |
| `AudioRouteMonitor.kt` | Reports input/output route (Bluetooth SCO / LE headset, wired, USB, built-in) as a `StateFlow<AudioRoute>`; never changes routing | yes |
| `LanguageTags.kt` | BCP-47 validation (java.util.Locale round trip), RTL detection, explicit language fallback policy | none |
| `VoiceSettingsModel.kt` | `VoiceSettingsSnapshot` and language resolution rules; `VoiceFeatures.HEY_CLAUDE_AVAILABLE = true` (implemented), `HEY_CLAUDE_HARDWARE_VALIDATED = false` | none |
| `VoiceSettings.kt` | SharedPreferences persistence (`visionclaude_voice`) | yes |
| `SpeechInput.kt` | `SpeechInput` interface + `AndroidSpeechInput` (push-to-talk `SpeechRecognizer`) | yes |
| `SpeechOutput.kt` | `TextToSpeech` wrapper: language selection, disclosed fallback, bounded queue, `stop()` | yes |
| `WakeCore.kt` | Wake languages, lab defaults/thresholds, detection rules, grammar JSON, status model, bounded `PcmFanout` | none |
| `WakeArchive.kt` | Pinned model specs (URL, SHA-256, size caps), SHA-256, zip central-directory reader, safe extraction | none |
| `WakeSettings.kt` | Wake toggles (off by default), mic source, tuning, local-only diagnostics counters | yes |
| `WakeModelStore.kt` | User-initiated HTTPS download, verification, install and delete of the Vosk models | yes |
| `WakeEngines.kt` | `WakeWordEngine` interface; `SherpaWakeEngine`, `VoskRussianWakeEngine`, `VoskUkrainianWakeEngine` | yes (+ sherpa-onnx, Vosk) |
| `WakeListenerService.kt` | Microphone foreground service: one `AudioRecord`, arbiter integration, chime → question → Claude → spoken reply | yes |
| `VoiceWakeDialog.kt` (package `cameraaccess`) | "Voice" dialog from the main screen | Compose |
| `jvm-checks/WakeChecks.kt` | Plain-JVM checks for `WakeCore.kt` / `WakeArchive.kt`, optionally against the official model archives | none |
| `jvm-checks/VoiceCoreChecks.kt` | Plain-JVM checks for the pure files. Not copied into the app (the assembly script only copies `android-overlay/*.kt`) | none |

`scripts/assemble_android.py` places each top-level overlay file by its `package` line, so these land in a new `.../cameraaccess/voice/` directory of the pinned A11yGlass upstream (`0d323e2f8fe1d39e40c612b14dc8cda2f4251b33`, minSdk 31, compileSdk 35). Only existing dependencies are used (Android framework, kotlinx-coroutines).

## What does not exist

- No hardware validation of the wake phrases (see "Wake phrases" below). `VoiceFeatures.HEY_CLAUDE_AVAILABLE = true` means *implemented*; `HEY_CLAUDE_HARDWARE_VALIDATED = false`.
- No standby listening unless the user starts the wake listener; no follow-up listening (the follow-up setting exists, off by default, unused).
- No claims about native `Hey Meta`: nothing here interacts with it, and Android exposes no documented signal for it. `ExternalMicUse.NATIVE_ASSISTANT` is reserved for a future, explicitly supported signal; today Hey Meta could only be noticed indirectly if it causes a call-mode change, transient focus loss or silencing of our own capture.
- No routing changes: nothing starts Bluetooth SCO or sets a communication device.
- No push-to-talk UI and no wiring of `SpeechInput`/`SpeechOutput` into chat. (Microphone ownership itself is wired into `StreamViewModel` and `RemoteVideoCapture`; see below.)
- No hardware validation, no measured latency, no language-coverage validation.

## Microphone ownership rules

Owners: `VOICE_QUERY`, `RECORDING_AUDIO`, `LIVE_TRANSLATION`, `MIC_MODE` (explicit user actions) and `WAKE_LISTENER` (background, `WakeListenerService`). `MIC_MODE` (added in batch 3) is the upstream A11yGlass stream-screen "Start Audio" mode. External uses: `PHONE_CALL`, `COMMUNICATION_SESSION`, `AUDIO_FOCUS_TRANSIENT_LOSS`, `CAPTURE_SILENCED`, `NATIVE_ASSISTANT`.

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
| `wake-listener` | `WakeListenerService` start, before requesting `WAKE_LISTENER` | service destroyed |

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
- No live translation user exists yet.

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

UI locale (follow system | tag), recognition language (auto | tag), response language (follow spoken | tag), documentation language (follow response | tag), Hey Claude (English wake toggle, shared with `WakeSettings`; off), follow-up listening (off), spoken responses (on). Tags are validated by `Locale.forLanguageTag` round trip and stored canonically; invalid stored values read as default. `LanguageTags.isRtl` uses the script subtag when present, otherwise a list of RTL languages.

## Wake phrases (batch 3, implemented, not hardware-validated)

Owner decision (docs/wake-word-evaluation.md): English "Hey Claude" with sherpa-onnx KWS, Russian "Эй, Клод" and Ukrainian "Гей, Клод" with Vosk. All off by default, on-device, no standby upload, no firmware changes; native "Hey Meta" is untouched.

| Language | Engine | Model | Rule (lab defaults, tunable) |
|---|---|---|---|
| English | sherpa-onnx `KeywordSpotter` 2.0.4 (static-link ONNX Runtime) | gigaspeech 3.3M int8, **bundled** as `assets/wake/en` (~5.2 MB) | keyword `▁HE Y ▁C LA U DE @HEY_CLAUDE`, threshold 0.25, score 1.0, stream reset after each detection |
| Russian | Vosk 0.3.75 | `vosk-model-small-ru-0.22`, downloaded on request (46 MB, 91 MB installed) | UTF-8 grammar (phrase + `[unk]` + 16 distractors); consecutive `эй`,`клод`, min word conf ≥ 0.9 |
| Ukrainian | Vosk 0.3.75 | `vosk-model-small-uk-v3-nano`, downloaded on request (78 MB, 133 MB installed) | unrestricted recognition; `клод` among the first two words, conf ≥ 0.8 |

Vosk rules use only final results (endpoint reached), as in the lab, so detection follows a short pause after the phrase.

**Models.** `WakeModelStore` downloads only when the user taps "Download Russian/Ukrainian wake model" in the Voice dialog (one-time, Wi-Fi recommended, sizes shown). HTTPS from the official alphacephei.com URL, no redirects, exact `Content-Length`, pinned SHA-256 (`WakeModels`), free-space check, stored in `noBackupFilesDir/wake-models/<lang>`. `WakeArchive.extract` reads the zip central directory itself and rejects symlinks (Unix mode), encrypted/duplicate entries, absolute paths, `..`, backslashes, drive letters, entries outside the model's single top directory, more than 64 entries and more than the byte cap actually written; it extracts into a staging directory and renames only after required files are present. The archive is deleted after install; "Delete model" removes the directory. No automatic retry.

**Engines and audio.** `WakeListenerService` opens one `AudioRecord` (`VOICE_RECOGNITION`, 16 kHz mono 16-bit) and publishes 100 ms frames into `PcmFanout`; each enabled engine consumes its own bounded queue (3 s; oldest frames dropped when an engine falls behind) on its own thread. Audio is never written to storage, logged or uploaded. Engine load failures (e.g. unsupported CPU ABI, out of memory) disable only that language and are shown.

**Service and arbiter.** Foreground service, `foregroundServiceType="microphone"`, persistent low-importance notification with a Stop action, `START_NOT_STICKY`, no boot start. It can only be started from the Voice dialog while the app is visible (Android 14 while-in-use rule; `RECORD_AUDIO` and, on 13+, `POST_NOTIFICATIONS` are requested first). It takes the `wake-listener` observer hold and requests `WAKE_LISTENER`:
- pre-empted by an explicit owner or suspended by external use → capture stops, status "Suspended: <reason>", capture restarts on `onResumed`;
- if the first request is denied (e.g. recording audio is active) → status "Suspended", and it requests again only when the arbiter reports the microphone free (event-driven, not a retry loop).

**After a detection:** count it (local diagnostics), stop capture, 150 ms chime (`ToneGenerator`), then `AndroidSpeechInput` (10 s limit) in `en-US` / `ru-RU` / `uk-UA`. The question request for `VOICE_QUERY` pre-empts `WAKE_LISTENER` via the arbiter. The text goes to `ClaudeChatClient.ask` on the selected server; the reply is spoken with `SpeechOutput` in `VoiceSettings.resolveResponseLanguage(<wake language>)` (a fixed response language setting wins), chunked to the TTS limit, or only shown if spoken responses are off. Then capture resumes if the arbiter still gives the microphone to `WAKE_LISTENER`. Failures (nothing heard, no server, Claude error, mic busy) are spoken briefly in the wake language and shown once; there is no retry. Follow-up listening stays off.

**Microphone source.** Phone microphone by default. "Prefer Bluetooth headset" selects a Bluetooth SCO / LE headset (possibly the glasses) as communication device and preferred input; trade-off: SCO puts the headset in the call profile, so media audio on it is degraded while listening. It never overrides a call, and does not clear a communication device it did not set (e.g. the upstream TTS manager's).

**Voice dialog** ("Voice" button on the main screen, assembly patch): per-language toggles (off; enabled only when the model is present; English model bundled), download/delete, memory warning when ru and uk are both on (~300 MB each per the lab, not measured on Android), mic source, Start/Stop listening, live status (listening / suspended (reason) / detected / responding / stopped), local diagnostics (detections per language, "That was a false trigger", reset; never uploaded), and developer tuning of the four thresholds (sanitized ranges, applied at next start).

**Build.** `scripts/assemble_android.py` downloads (cached in `$VC_ASSEMBLY_CACHE`, default `~/.cache/visionclaude-assembly`) and SHA-256-verifies:
- `sherpa-onnx-static-link-onnxruntime-2.0.4.aar` (GitHub release v2.0.4, `0a8a733a…3975087`, 42,076,452 bytes). The static-link build is used because upstream already ships `onnxruntime-android` 1.17.0; the shared build would collide on `libonnxruntime.so`. The script rewrites it to `app/libs/…-arm64.aar` keeping only `jni/arm64-v8a`.
- `sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2` (GitHub `kws-models`, `f170013b…b6561a`): only the three int8 ONNX files and `tokens.txt` are copied to `assets/wake/en`; `keywords.txt` is generated from `WakeDefaults.SHERPA_KEYWORD_LINE` after checking each token is in `tokens.txt`.
- Gradle: `net.java.dev.jna:jna:5.18.1@aar`, `com.alphacephei:vosk-android:0.3.75@aar` (Maven Central; same lines as the official vosk-android-demo), the local sherpa AAR, and `packaging.jniLibs.excludes` for non-arm64 `libvosk.so`.
- Manifest: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`, and the `WakeListenerService` declaration.

**ABI and APK size (estimated, not measured by a Gradle build).** Wake phrases work on arm64-v8a only; on other ABIs the engine reports "not available on this phone's CPU". Added to the APK: `libsherpa-onnx-jni.so` 26.5 MB, `libvosk.so` 10.0 MB, JNA `libjnidispatch.so` ≈1 MB (all ABIs), English model 5.2 MB, classes ≈0.3 MB: roughly **+43 MB** (native libraries are stored uncompressed at minSdk 31). Including armeabi-v7a would add another ≈27 MB (18.1 + 9.0) and was left out.

**Not verified (needs the owner's hardware):** detection with real voices and accents, false-trigger rate, CPU/battery/memory (especially Ukrainian unrestricted recognition and ru+uk together), Bluetooth/glasses microphone routing, screen-off and locked-phone behaviour (including the speech recognizer started from the service), coexistence with native "Hey Meta", interaction with calls, and an Android Gradle build/lint of this batch.

## Running the pure checks

No Android SDK is needed. With a JDK 17, a Kotlin 2.1.x compiler and `kotlinx-coroutines-core-jvm-1.7.3.jar`:

```
cd android-overlay
kotlinc -jvm-target 17 -cp kotlinx-coroutines-core-jvm-1.7.3.jar \
  MicrophoneOwnership.kt LanguageTags.kt VoiceSettingsModel.kt jvm-checks/VoiceCoreChecks.kt -d /tmp/voice-checks
java -cp /tmp/voice-checks:kotlinx-coroutines-core-jvm-1.7.3.jar:$KOTLIN_HOME/lib/kotlin-stdlib.jar \
  com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.VoiceCoreChecksKt
```

Local result at the time of writing (batch 3): 65 checks, 0 failures. Wake checks:

```
kotlinc -jvm-target 17 -cp kotlinx-coroutines-core-jvm-1.7.3.jar MicrophoneOwnership.kt LanguageTags.kt VoiceSettingsModel.kt \
  WakeCore.kt WakeArchive.kt jvm-checks/WakeChecks.kt -d /tmp/wake-checks
java -cp /tmp/wake-checks:kotlinx-coroutines-core-jvm-1.7.3.jar:$KOTLIN_HOME/lib/kotlin-stdlib.jar \
  com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.WakeChecksKt [vosk-model-small-ru-0.22.zip vosk-model-small-uk-v3-nano.zip]
```

Result: 78 checks, 0 failures, including SHA-256 pins and full safe extraction of both official archives. Additionally, the voice files, `MicrophoneArbiter.kt`, `RemoteVideoCapture.kt` (with its network/safety dependencies, okhttp 4.12.0 and okio 3.6.0), the upstream `AudioStreamManager.kt`, the patched upstream `TextToSpeechManager.kt` and a harness containing the patched `StreamViewModel` / `MainActivity` members verbatim (with stub collaborators) compiled with kotlinc 2.1.20 against the Android API 35 `android.jar` and coroutines 1.7.3. That is not a Gradle/AGP build: the full patched `StreamViewModel.kt`, Android lint (API-level checks) and the real project compile still need Android CI.

## Next steps

1. Android CI compile of this batch.
2. Android CI build of batch 3 (microphone routing); hardware test of call interruption during recording and mic mode.
3. Push-to-talk UI in Ask Claude with route display, recognizer disclosure and permission flow; spoken responses via `SpeechOutput`.
4. Hardware tests: phone mic vs glasses route, calls during recording/query, Hey Meta coexistence, TTS through glasses, languages.
5. Android CI build of the wake-phrase batch; then the owner's hardware test of wake phrases (diagnostics counters in the Voice dialog) and threshold tuning.
