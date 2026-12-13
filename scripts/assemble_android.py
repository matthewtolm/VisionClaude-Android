"""Copy project Kotlin sources into a separately checked out upstream app."""
import pathlib
import re
import shutil
import sys

root = pathlib.Path(__file__).resolve().parents[1]
upstream = pathlib.Path(sys.argv[1]).resolve()
app = upstream / "samples/CameraAccess/app"
if not (app / "build.gradle.kts").is_file():
    raise SystemExit("Expected A11yGlass checkout")
for source in sorted((root / "android-overlay").glob("*.kt")):
    match = re.search(r"^package ([\w.]+)$", source.read_text(), re.M)
    if not match:
        raise SystemExit(f"Missing package: {source}")
    target = app / "src/main/java" / pathlib.Path(*match[1].split(".")) / source.name
    target.parent.mkdir(parents=True, exist_ok=True)
    if target.exists() and target.read_bytes() != source.read_bytes():
        raise SystemExit(f"Refusing to overwrite upstream source: {target}")
    shutil.copyfile(source, target)
    print(target)

# Migrate the pinned upstream dependency configuration to public Maven Central.
catalog = app.parent / "gradle/libs.versions.toml"
original = catalog.read_text()
updated, count = re.subn(r'^mwdat = "(?:0\.5\.0|1\.1\.1)"$', 'mwdat = "1.1.1"', original, flags=re.M)
if count != 1:
    raise SystemExit("Unexpected Meta SDK version catalog")
catalog.write_text(updated)
settings = app.parent / "settings.gradle.kts"
original = settings.read_text()
updated, count = re.subn(r'    maven \{\n      url = uri\("https://maven.pkg.github.com/facebook/meta-wearables-dat-android"\)\n      credentials \{\n[^}]*\}\n    \}\n', '', original)
if count != 1 and "maven.pkg.github.com" in original:
    raise SystemExit("Unexpected legacy Maven repository configuration")
settings.write_text(updated)

# SDK 1.1.1 requires at least JVM 11 for inline bytecode.
build = app / "build.gradle.kts"
source = build.read_text()
source = source.replace("JavaVersion.VERSION_1_8", "JavaVersion.VERSION_17")
source = source.replace('jvmTarget = "1.8"', 'jvmTarget = "17"')
build.write_text(source)

# SDK 1.1.1 registration and selector migration, preserving A11yGlass state.
wearables = app / "src/main/java/com/meta/wearable/dat/externalsampleapps/cameraaccess/wearables"
for name in ("WearablesUiState.kt", "WearablesViewModel.kt"):
    path = wearables / name
    source = path.read_text()
    source = source.replace("RegistrationState.Unavailable()", "RegistrationState.UNAVAILABLE")
    for old, new in (("Registered", "REGISTERED"), ("Registering", "REGISTERING"), ("Unregistering", "UNREGISTERING")):
        source = source.replace("is RegistrationState." + old, "== RegistrationState." + new)
    source = source.replace("deviceSelector.activeDevice(Wearables.devices)", "deviceSelector.activeDeviceFlow()")
    source = source.replace("val deviceSelector: DeviceSelector = AutoDeviceSelector()", "val deviceSelector: DeviceSelector by lazy { AutoDeviceSelector() }")
    path.write_text(source)

# Adapt mock-device APIs without replacing A11yGlass's debug UI.
mock = wearables.parent / "mockdevicekit"
for name in ("MockDeviceKitUiState.kt", "MockDeviceKitViewModel.kt"):
    path = mock / name
    source = path.read_text().replace("MockRaybanMeta", "MockGlasses")
    if name == "MockDeviceKitViewModel.kt":
        source = source.replace("import com.meta.wearable.dat.mockdevice.api.MockGlasses", "import com.meta.wearable.dat.mockdevice.api.MockGlasses\nimport com.meta.wearable.dat.mockdevice.api.GlassesModel")
        source = source.replace("val mockDevice = mockDeviceKit.pairRaybanMeta()", """mockDeviceKit.enable()
        val mockDevice = mockDeviceKit.pairGlasses(GlassesModel.RAYBAN_META).getOrNull()
            ?: error("Mock glasses pairing failed")""")
        source = source.replace(".getCameraKit()", ".services.camera")
    path.write_text(source)

# SDK 1.1.1 camera lifecycle: retain A11yGlass frame consumers and UI.
base = wearables.parent
for relative in ("stream/StreamUiState.kt", "ui/StreamScreen.kt", "stream/StreamViewModel.kt"):
    path = base / relative
    source = path.read_text().replace("StreamSessionState", "StreamState")
    if relative.endswith("StreamViewModel.kt"):
        source = source.replace("import com.meta.wearable.dat.camera.StreamSession", "import com.meta.wearable.dat.camera.Stream\nimport com.meta.wearable.dat.camera.Camera\nimport com.meta.wearable.dat.core.session.DeviceSession\nimport com.meta.wearable.dat.core.session.DeviceSessionState\nimport kotlinx.coroutines.flow.first\nimport kotlinx.coroutines.withTimeout")
        source = source.replace("import com.meta.wearable.dat.camera.startStreamSession", "import com.meta.wearable.dat.camera.addCamera")
        source = source.replace("private var streamSession: StreamSession? = null", """private var streamSession: Stream? = null
    private var deviceSession: DeviceSession? = null
    private var cameraCapability: Camera? = null
    private var sessionStartJob: Job? = null""")
        start = source.index("        val streamSession =\n", source.index("    fun startStream()"))
        end = source.index("    fun stopStream()", start)
        source = source[:start] + """        if (sessionStartJob?.isActive == true || deviceSession != null) return
        sessionStartJob = viewModelScope.launch {
            try {
                val session = Wearables.createSession(deviceSelector).getOrNull()
                    ?: error("Unable to create glasses session")
                deviceSession = session
                session.start()
                val ready = withTimeout(20000) {
                    session.state.first { it == DeviceSessionState.STARTED || it == DeviceSessionState.STOPPED }
                }
                check(ready == DeviceSessionState.STARTED)
                val camera = session.addCamera(StreamConfiguration(
                    videoQuality = VideoQuality.HIGH, frameRate = 24, compressVideo = false
                )).getOrNull() ?: error("Unable to add camera")
                cameraCapability = camera
                val stream = camera.stream
                streamSession = stream
                videoJob = viewModelScope.launch {
                    stream.videoStream.collect { handleVideoFrame(it) }
                }
                stateJob = viewModelScope.launch {
                    var active = false
                    stream.state.collect { current ->
                        _uiState.update { it.copy(streamSessionState = current) }
                        if (current != StreamState.STOPPED && current != StreamState.CLOSED) active = true
                        else if (active) {
                            stopStream()
                            wearablesViewModel.navigateToDeviceSelection()
                        }
                    }
                }
                check(stream.start().isSuccess) { "Unable to start camera stream" }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                wearablesViewModel.setRecentError(e.message ?: "Camera session failed")
                stopStream()
                wearablesViewModel.navigateToDeviceSelection()
            }
        }
    }

""" + source[end:]
        source = source.replace("        streamSession?.close()", """        sessionStartJob?.cancel()
        sessionStartJob = null
        cameraCapability?.close()
        cameraCapability = null
        deviceSession?.stop()
        deviceSession = null""")
    path.write_text(source)

# Keep the validated stream screen untouched; expose settings before streaming.
scaffold = base / "ui/CameraAccessScaffold.kt"
source = scaffold.read_text()
source = source.replace("import androidx.compose.runtime.Composable", """import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.material3.TextButton
import com.meta.wearable.dat.externalsampleapps.cameraaccess.RemoteServersDialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.RecordingGalleryDialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ClaudeSetupDialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ClaudeChatDialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.ClaudeSessionsDialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.GarageDialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.PartsResultsDialog
import com.meta.wearable.dat.externalsampleapps.cameraaccess.DocumentsDialog""")
anchor = "  val snackbarHostState = remember { SnackbarHostState() }"
assert anchor in source
source = source.replace(anchor, anchor + "\n  var showRemoteServers by remember { mutableStateOf(false) }\n  var showRecordingGallery by remember { mutableStateOf(false) }\n  var showClaudeSetup by remember { mutableStateOf(false) }\n  var showClaudeChat by remember { mutableStateOf(false) }\n  var showClaudeSessions by remember { mutableStateOf(false) }\n  var showGarage by remember { mutableStateOf(false) }\n  var showParts by remember { mutableStateOf(false) }\n  var showDocuments by remember { mutableStateOf(false) }")
anchor = "      SnackbarHost("
assert anchor in source
source = source.replace(anchor, """      if (!uiState.isStreaming) {
        TextButton(
            onClick = { showRemoteServers = true },
            modifier = Modifier.align(Alignment.TopEnd).padding(top = 48.dp, end = 8.dp)
        ) { Text("Remote servers") }
        TextButton(onClick = { showRecordingGallery = true },\n            modifier = Modifier.align(Alignment.TopEnd).padding(top = 96.dp, end = 8.dp)\n        ) { Text("Recordings") }\n        if (showRecordingGallery) RecordingGalleryDialog(onClose = { showRecordingGallery = false })\n        TextButton(onClick = { showClaudeSetup = true }, modifier = Modifier.align(Alignment.TopEnd).padding(top = 144.dp, end = 8.dp)) { Text("Claude Code") }
        TextButton(onClick = { showClaudeChat = true }, modifier = Modifier.align(Alignment.TopEnd).padding(top = 192.dp, end = 8.dp)) { Text("Ask Claude") }
        TextButton(onClick = { showClaudeSessions = true }, modifier = Modifier.align(Alignment.TopEnd).padding(top = 240.dp, end = 8.dp)) { Text("Conversations") }
        if (showClaudeSessions) ClaudeSessionsDialog(onClose = { showClaudeSessions = false })
        TextButton(onClick = { showGarage = true }, modifier = Modifier.align(Alignment.TopEnd).padding(top = 288.dp, end = 8.dp)) { Text("Garage") }
        if (showGarage) GarageDialog(onClose = { showGarage = false })
        TextButton(onClick = { showParts = true }, modifier = Modifier.align(Alignment.TopEnd).padding(top = 336.dp, end = 8.dp)) { Text("Part searches") }
        if (showParts) PartsResultsDialog(onClose = { showParts = false })
        TextButton(onClick = { showDocuments = true }, modifier = Modifier.align(Alignment.TopEnd).padding(top = 384.dp, end = 8.dp)) { Text("Manuals") }
        if (showDocuments) DocumentsDialog(onClose = { showDocuments = false })
        if (showClaudeChat) ClaudeChatDialog(onClose = { showClaudeChat = false })
        if (showClaudeSetup) ClaudeSetupDialog(onClose = { showClaudeSetup = false })
        if (showRemoteServers) RemoteServersDialog(onClose = { showRemoteServers = false })
      }

""" + anchor)
scaffold.write_text(source)

vm = base / "stream/StreamViewModel.kt"
source = vm.read_text()
anchor = "    fun startStream() {"
assert anchor in source
source = source.replace(anchor, """    private val remoteCapture by lazy {
        com.meta.wearable.dat.externalsampleapps.cameraaccess.network.RemoteVideoCapture(getApplication(), viewModelScope, audioStreamManager) { _uiState.value.isAudioStreaming || _uiState.value.isVoiceListening }
    }
    private var claudeFrame: ByteArray? = null
    private var claudeFrameTime = 0L
    fun currentClaudeFrame(): ByteArray? = claudeFrame?.takeIf { android.os.SystemClock.elapsedRealtime() - claudeFrameTime <= 2000 }
    val remoteCaptureStatus get() = remoteCapture.status
    fun startRemoteCapture() = remoteCapture.start()
    fun finishRemoteCapture() = remoteCapture.finish()

""" + anchor)
for anchor, addition in [
    ("    fun startStream() {", "        remoteCapture.cameraStarted()"),
    ("    fun stopStream() {", "        claudeFrame = null\n        remoteCapture.cameraStopped()"),
    ("    override fun onCleared() {", "        remoteCapture.cameraStopped()"),
    ("        val bitmap = BitmapFactory.decodeByteArray(out, 0, out.size)", "        claudeFrame = out.takeIf { it.size <= 1048576 && videoFrame.width.toLong() * videoFrame.height <= 2100000 }\n        claudeFrameTime = android.os.SystemClock.elapsedRealtime()\n        remoteCapture.frame(out, videoFrame.width, videoFrame.height)")
]:
    assert anchor in source
    source = source.replace(anchor, anchor + "\n" + addition, 1)
vm.write_text(source)

screen = base / "ui/StreamScreen.kt"
source = screen.read_text()
anchor = "    StreamScreenContent("
assert anchor in source
source = source.replace(anchor, """    val visualQuestion = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<ByteArray?>(null) }
    val remoteStatus by streamViewModel.remoteCaptureStatus.collectAsStateWithLifecycle()
    androidx.compose.foundation.layout.Box(Modifier.fillMaxSize()) {
    StreamScreenContent(""", 1)
anchor = "        modifier = modifier\n    )\n}"
assert anchor in source
source = source.replace(anchor, """        modifier = modifier
    )
    androidx.compose.foundation.layout.Column(
        Modifier.align(Alignment.CenterStart).padding(8.dp)
            .background(Color.Black.copy(alpha = 0.75f))
    ) {
        androidx.compose.material3.Text(remoteStatus, color = Color.White)
        androidx.compose.material3.TextButton(onClick = { visualQuestion.value = streamViewModel.currentClaudeFrame() }) {
            androidx.compose.material3.Text("Ask Claude about view")
        }
        visualQuestion.value?.let { frame ->
            com.meta.wearable.dat.externalsampleapps.cameraaccess.ClaudeChatDialog(image = frame, onClose = { visualQuestion.value = null })
        }
        androidx.compose.material3.TextButton(onClick = { streamViewModel.startRemoteCapture() }) {
            androidx.compose.material3.Text("Remote record")
        }
        androidx.compose.material3.TextButton(onClick = { streamViewModel.finishRemoteCapture() }) {
            androidx.compose.material3.Text("Stop remote")
        }
    }
    }
}""", 1)
screen.write_text(source)

# Reserve the existing microphone manager while remote recording owns audio.
vm = base / "stream/StreamViewModel.kt"
source = vm.read_text()
for method in ("startAudioStreaming", "toggleAudioStreaming"):
    anchor = "    fun " + method + "() {"
    assert anchor in source
    source = source.replace(anchor, anchor + """
        if (remoteCapture.microphoneReserved) {
            _uiState.update { it.copy(errorMessage = "Stop remote recording before changing microphone mode") }
            return
        }
""", 1)
vm.write_text(source)

# Route upstream microphone users through the process-wide MicrophoneArbiter (docs/voice-foundation.md).
def patch_once(path, source, anchor, replacement):
    """Replace exactly one occurrence of anchor; fail loudly if upstream changed."""
    count = source.count(anchor)
    if count != 1:
        raise SystemExit(f"Microphone routing anchor found {count} times in {path}: {anchor!r}")
    return source.replace(anchor, replacement, 1)

voice_package = "com.meta.wearable.dat.externalsampleapps.cameraaccess.voice"

# Upstream mic mode (VoiceCommandManager + AudioStreamManager) owns MicOwner.MIC_MODE while on.
vm = base / "stream/StreamViewModel.kt"
source = vm.read_text()
anchor = "    private val voiceCommandManager = VoiceCommandManager(application)\n"
source = patch_once(vm, source, anchor, anchor + f"""    private val micGate = {voice_package}.MicModeGate(application) {{ message -> micModeLost(message) }}
""")
anchor = "            // Voice commands always start with the mic\n"
source = patch_once(vm, source, anchor, """            micGate.acquire()?.let { message ->
                _uiState.update { it.copy(errorMessage = message) }
                return
            }
""" + anchor)
anchor = "        val started = audioStreamManager.startRecording { audioChunk ->\n"
source = patch_once(vm, source, anchor, """        micGate.acquire()?.let { message ->
            _uiState.update { it.copy(errorMessage = message) }
            return
        }
""" + anchor)
anchor = '            _uiState.update { it.copy(errorMessage = "Failed to start audio recording") }\n'
source = patch_once(vm, source, anchor, anchor + "            micGate.release()\n")
anchor = "    fun stopAudioStreaming() {\n"
source = patch_once(vm, source, anchor, anchor + "        micGate.release()\n")
anchor = "    private fun stopVoiceCommands() {\n"
source = patch_once(vm, source, anchor, """    /** External microphone use (e.g. a phone call) took the mic: turn the non-resumable mic mode off. */
    private fun micModeLost(message: String) {
        if (_uiState.value.isAudioStreaming || _uiState.value.isVoiceListening) {
            stopVoiceCommands()
            audioStreamManager.stopRecording()
            if (wearablesViewModel.serverRepository.isConnected()) {
                wearablesViewModel.serverRepository.sendAudioStop()
            }
            _uiState.update { it.copy(isAudioStreaming = false, statusMessage = "Microphone off", errorMessage = message) }
        }
        micGate.release()
    }

""" + anchor + "        micGate.release()\n")
vm.write_text(source)

# Observe calls and capture silencing while the activity is in the foreground; mic users add their own holds.
activity = base / "MainActivity.kt"
source = activity.read_text()
anchor = "    override fun onStart() {\n        super.onStart()\n"
source = patch_once(activity, source, anchor, f"""    override fun onStop() {{
        {voice_package}.MicrophoneArbiter.release({voice_package}.MicrophoneArbiter.HOLD_FOREGROUND)
        super.onStop()
    }}

""" + anchor + f"        {voice_package}.MicrophoneArbiter.hold(this, {voice_package}.MicrophoneArbiter.HOLD_FOREGROUND)\n")
activity.write_text(source)

# TextToSpeechManager sets MODE_IN_COMMUNICATION and a communication device at init and never restores them.
# Restore both on cleanup (not per utterance: that would re-negotiate SCO for every phrase), and do not
# apply routing if initialization completes after cleanup.
tts = base / "audio/TextToSpeechManager.kt"
source = tts.read_text()
anchor = "    private var isInitialized = false\n"
source = patch_once(tts, source, anchor, anchor + "    private var previousAudioMode: Int? = null\n")
anchor = "    private fun routeAudioToBluetooth() {\n"
source = patch_once(tts, source, anchor, anchor + "        if (tts == null) return\n")
anchor = "            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION\n"
source = patch_once(tts, source, anchor, "            if (previousAudioMode == null) previousAudioMode = audioManager.mode\n" + anchor)
anchor = "        tts?.shutdown()\n        tts = null\n        isInitialized = false\n"
source = patch_once(tts, source, anchor, anchor + """        previousAudioMode?.let { mode ->
            previousAudioMode = null
            try {
                val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                // Only undo our own mode; never touch a call that is in progress.
                if (audioManager.mode == AudioManager.MODE_IN_COMMUNICATION) {
                    audioManager.clearCommunicationDevice()
                    audioManager.mode = mode
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error restoring audio mode: ${e.message}")
            }
        }
""")
tts.write_text(source)

# ---- Wake phrases (docs/wake-word-evaluation.md, docs/voice-foundation.md) -------------------------------
# English "Hey Claude": sherpa-onnx KWS. Russian/Ukrainian: Vosk (models downloaded in-app on user request).
# Binaries are fetched here at assembly time over HTTPS and verified against pinned SHA-256; nothing is vendored.
import hashlib
import io
import os
import tarfile
import urllib.request
import zipfile

SHERPA_AAR = ("https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar",
              "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087", 42076452)
SHERPA_KWS = ("https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2",
              "f170013b4716e41b62b9bfd809687c207cef798ef9bc6534d524e17af9b6561a", 17626723)
WAKE_ABI = "arm64-v8a"

def fetch_pinned(url, sha256, size):
    """Download once into a cache directory; refuse anything that does not match the pinned digest."""
    cache = pathlib.Path(os.environ.get("VC_ASSEMBLY_CACHE", pathlib.Path.home() / ".cache/visionclaude-assembly"))
    cache.mkdir(parents=True, exist_ok=True)
    target = cache / url.rsplit("/", 1)[1]
    if target.is_file() and target.stat().st_size == size and hashlib.sha256(target.read_bytes()).hexdigest() == sha256:
        return target.read_bytes()
    if not url.startswith("https://"):
        raise SystemExit(f"Refusing non-HTTPS download: {url}")
    with urllib.request.urlopen(url, timeout=120) as response:
        if not response.geturl().startswith("https://"):
            raise SystemExit(f"Refusing non-HTTPS redirect for {url}")
        data = response.read(size + 1)
    digest = hashlib.sha256(data).hexdigest()
    if len(data) != size or digest != sha256:
        raise SystemExit(f"Pinned download mismatch for {url}: {len(data)} bytes, sha256 {digest}")
    partial = target.with_suffix(target.suffix + ".part")
    partial.write_bytes(data)
    partial.replace(target)
    return data

# sherpa-onnx static-link build (its own ONNX Runtime is linked in, so it cannot clash with upstream's
# onnxruntime-android 1.17.0 libonnxruntime.so). Keep only arm64-v8a native code to limit APK size.
aar_data = fetch_pinned(*SHERPA_AAR)
libs = app / "libs"
libs.mkdir(exist_ok=True)
trimmed = libs / "sherpa-onnx-static-link-onnxruntime-2.0.4-arm64.aar"
kept_abis = set()
with zipfile.ZipFile(io.BytesIO(aar_data)) as source_aar, zipfile.ZipFile(trimmed, "w", zipfile.ZIP_DEFLATED) as out_aar:
    for info in source_aar.infolist():
        parts = info.filename.split("/")
        if parts[0] == "jni" and len(parts) > 2:
            if parts[1] != WAKE_ABI:
                continue
            kept_abis.add(parts[1])
        if parts[0] == "classes.jar" or parts[0] == "AndroidManifest.xml" or parts[0] == "jni" or parts[0] in ("R.txt", "proguard.txt", "META-INF"):
            out_aar.writestr(info, source_aar.read(info))
        else:
            raise SystemExit(f"Unexpected sherpa-onnx AAR entry: {info.filename}")
if kept_abis != {WAKE_ABI}:
    raise SystemExit("sherpa-onnx AAR is missing arm64-v8a native code")
print(trimmed)

# English KWS model (int8, ~5.2 MB) bundled as assets/wake/en; keywords.txt comes from WakeCore.kt.
kws_files = ["encoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx", "decoder-epoch-12-avg-2-chunk-16-left-64.int8.onnx",
             "joiner-epoch-12-avg-2-chunk-16-left-64.int8.onnx", "tokens.txt"]
kws_dir = app / "src/main/assets/wake/en"
kws_dir.mkdir(parents=True, exist_ok=True)
prefix = "sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01/"
with tarfile.open(fileobj=io.BytesIO(fetch_pinned(*SHERPA_KWS)), mode="r:bz2") as tar:
    for name in kws_files:
        member = tar.getmember(prefix + name)
        if not member.isfile() or member.size > 8_000_000:
            raise SystemExit(f"Unexpected KWS model member: {member.name}")
        (kws_dir / name).write_bytes(tar.extractfile(member).read())
wake_core = (root / "android-overlay/WakeCore.kt").read_text(encoding="utf-8")
keyword = re.search(r'^    const val SHERPA_KEYWORD_LINE = "([^"\\]+)"$', wake_core, re.M)
if not keyword:
    raise SystemExit("SHERPA_KEYWORD_LINE not found in WakeCore.kt")
tokens = {line.split()[0] for line in (kws_dir / "tokens.txt").read_text(encoding="utf-8").splitlines() if line.strip()}
keyword_tokens = keyword[1].split(" @")[0].split()
if not keyword_tokens or not all(t in tokens for t in keyword_tokens):
    raise SystemExit("Wake keyword tokens are not in the KWS model vocabulary")
(kws_dir / "keywords.txt").write_text(keyword[1] + "\n", encoding="utf-8")
print(kws_dir)

# Gradle: Vosk from Maven Central (same coordinates as the official vosk-android-demo), sherpa-onnx local AAR.
build = app / "build.gradle.kts"
source = build.read_text()
anchor = '  implementation("com.microsoft.onnxruntime:onnxruntime-android:1.17.0")\n'
source = patch_once(build, source, anchor, anchor + """
  // Wake phrases: Vosk (ru/uk) and sherpa-onnx KWS (en), arm64-v8a native code only.
  implementation("net.java.dev.jna:jna:5.18.1@aar")
  implementation("com.alphacephei:vosk-android:0.3.75@aar")
  implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.4-arm64.aar"))
""")
anchor = '  packaging { resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" } }\n'
source = patch_once(build, source, anchor, anchor + """  packaging {
    jniLibs {
      excludes += listOf("lib/armeabi-v7a/libvosk.so", "lib/x86/libvosk.so", "lib/x86_64/libvosk.so")
    }
  }
""")
build.write_text(source)

# Manifest: microphone foreground service for the opt-in wake listener.
manifest = app / "src/main/AndroidManifest.xml"
source = manifest.read_text()
anchor = '<uses-permission android:name="android.permission.RECORD_AUDIO" />\n'
source = patch_once(manifest, source, anchor, anchor + """<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
""")
anchor = "</application>"
source = patch_once(manifest, source, anchor, """    <service
        android:name="com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.WakeListenerService"
        android:exported="false"
        android:foregroundServiceType="microphone" />

""" + anchor)
manifest.write_text(source)

# Main screen: "Voice" button using the existing button pattern.
scaffold = base / "ui/CameraAccessScaffold.kt"
source = scaffold.read_text()
anchor = "import com.meta.wearable.dat.externalsampleapps.cameraaccess.GarageDialog\n"
source = patch_once(scaffold, source, anchor, anchor + "import com.meta.wearable.dat.externalsampleapps.cameraaccess.VoiceWakeDialog\n")
anchor = "  var showGarage by remember { mutableStateOf(false) }"
source = patch_once(scaffold, source, anchor, anchor + "\n  var showVoice by remember { mutableStateOf(false) }")
anchor = "        if (showGarage) GarageDialog(onClose = { showGarage = false })\n"
source = patch_once(scaffold, source, anchor, anchor + """        TextButton(onClick = { showVoice = true }, modifier = Modifier.align(Alignment.TopEnd).padding(top = 336.dp, end = 8.dp)) { Text("Voice") }
        if (showVoice) VoiceWakeDialog(onClose = { showVoice = false })
""")
scaffold.write_text(source)
