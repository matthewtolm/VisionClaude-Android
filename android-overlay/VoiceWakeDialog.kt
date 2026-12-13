package com.meta.wearable.dat.externalsampleapps.cameraaccess

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.meta.wearable.dat.externalsampleapps.cameraaccess.voice.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale

/** Voice settings: wake phrases (en/ru/uk), model downloads, microphone source, listening control, diagnostics. */
@Composable
fun VoiceWakeDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { WakeSettings(context) }
    val store = remember { WakeModelStore(context) }
    val scope = rememberCoroutineScope()
    val status by WakeListenerService.status.collectAsState()
    var snapshot by remember { mutableStateOf(settings.load()) }
    var modelStates by remember { mutableStateOf(WakeLanguage.values().associateWith { store.state(it) }) }
    var downloading by remember { mutableStateOf<WakeLanguage?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var message by remember { mutableStateOf("") }
    var diagnosticsVersion by remember { mutableStateOf(0) }
    var showTuning by remember { mutableStateOf(false) }
    val listening = status !is WakeStatus.Off && status !is WakeStatus.Failed

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted[Manifest.permission.RECORD_AUDIO] == true ||
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            WakeListenerService.start(context)
        } else {
            message = "Microphone permission is required for wake phrases."
        }
    }

    fun refresh() {
        snapshot = settings.load()
        modelStates = WakeLanguage.values().associateWith { store.state(it) }
    }

    AlertDialog(onDismissRequest = onClose, title = { Text("Voice") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Wake phrases are detected on this phone only. Standby audio is never stored or uploaded. " +
                "After a wake phrase, your question is recognized by the phone's speech recognizer (which may use " +
                "its own online service depending on device settings) and the text is sent to Claude Code.",
                style = MaterialTheme.typography.bodySmall)
            Text("Implemented, not hardware-validated: accuracy, false triggers, battery use and coexistence " +
                "with \"Hey Meta\" have not been measured on real hardware.", style = MaterialTheme.typography.bodySmall)
            Text("Status: " + status.describe(), style = MaterialTheme.typography.titleSmall)

            HorizontalDivider()
            Text("Wake phrases", style = MaterialTheme.typography.titleMedium)
            for (language in WakeLanguage.values()) {
                val state = modelStates[language]
                val available = state != WakeModelState.NotInstalled
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("\"" + language.phrase + "\" (" + language.engineName + ")")
                        Text(when (state) {
                            WakeModelState.Bundled -> "Model included in the app (5 MB)"
                            is WakeModelState.Installed -> "Model installed (" + state.bytes / 1_000_000 + " MB)"
                            else -> "Model not downloaded"
                        }, style = MaterialTheme.typography.bodySmall)
                    }
                    Switch(checked = language in snapshot.enabled, enabled = available && !listening, onCheckedChange = {
                        settings.setEnabled(language, it)
                        refresh()
                    })
                }
                val spec = WakeModels.spec(language)
                if (spec != null) {
                    if (downloading == language) {
                        LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                        Text("Downloading… keep this dialog open.", style = MaterialTheme.typography.bodySmall)
                    } else if (state == WakeModelState.NotInstalled) {
                        Text("One-time download from alphacephei.com: " + spec.sizeLabel + ". Wi-Fi recommended.",
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(enabled = downloading == null, onClick = {
                            downloading = language
                            progress = 0f
                            message = ""
                            scope.launch {
                                try {
                                    store.download(language) { done, total -> progress = done.toFloat() / total }
                                    message = language.phrase + " model installed and verified."
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    message = "Download failed: " + (e.message ?: e.javaClass.simpleName).take(160)
                                } finally {
                                    downloading = null
                                    refresh()
                                }
                            }
                        }) {
                            Text("Download " + (if (language == WakeLanguage.RUSSIAN) "Russian" else "Ukrainian") +
                                " wake model (" + spec.archiveBytes / 1_000_000 + " MB)")
                        }
                    } else {
                        TextButton(enabled = !listening && downloading == null, onClick = {
                            settings.setEnabled(language, false)
                            store.delete(language)
                            message = "Model deleted."
                            refresh()
                        }) { Text("Delete model") }
                    }
                }
            }
            if (WakeLanguage.RUSSIAN in snapshot.enabled && WakeLanguage.UKRAINIAN in snapshot.enabled) {
                Text("Russian and Ukrainian together load two Vosk models (roughly 300 MB of memory each, not measured on " +
                    "this phone). Enable one if the phone becomes slow.", style = MaterialTheme.typography.bodySmall)
            }
            if (WakeLanguage.UKRAINIAN in snapshot.enabled) {
                Text("Ukrainian uses unrestricted recognition, which needs more CPU and battery than the other phrases.",
                    style = MaterialTheme.typography.bodySmall)
            }

            HorizontalDivider()
            Text("Microphone", style = MaterialTheme.typography.titleMedium)
            for ((source, label) in listOf(
                WakeMicSource.PHONE to "Phone microphone (default)",
                WakeMicSource.BLUETOOTH_HEADSET to "Prefer Bluetooth headset (e.g. the glasses)"
            )) {
                Row(Modifier.selectable(selected = snapshot.micSource == source, enabled = !listening, onClick = {
                    settings.setMicSource(source)
                    refresh()
                }), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = snapshot.micSource == source, onClick = null, enabled = !listening)
                    Text(label)
                }
            }
            Text("A Bluetooth headset microphone uses the call (SCO) profile: music and other media on the headset " +
                "sound worse while listening. Falls back to the phone microphone.", style = MaterialTheme.typography.bodySmall)

            HorizontalDivider()
            if (listening) {
                Button(onClick = { WakeListenerService.stop(context) }) { Text("Stop listening") }
            } else {
                Button(enabled = snapshot.enabled.any { modelStates[it] != WakeModelState.NotInstalled } && downloading == null, onClick = {
                    message = ""
                    val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
                    if (Build.VERSION.SDK_INT >= 33) wanted += Manifest.permission.POST_NOTIFICATIONS
                    val missing = wanted.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                    if (missing.isEmpty()) WakeListenerService.start(context) else permissions.launch(missing.toTypedArray())
                }) { Text("Start listening") }
            }
            if (message.isNotEmpty()) Text(message)

            HorizontalDivider()
            Text("Local diagnostics (never uploaded)", style = MaterialTheme.typography.titleMedium)
            key(diagnosticsVersion) {
                for (language in WakeLanguage.values()) {
                    Text(language.phrase + ": " + settings.detections(language) + " detections, " +
                        settings.falseTriggers(language) + " marked false", style = MaterialTheme.typography.bodySmall)
                }
                val last = settings.lastDetected()
                Row {
                    TextButton(enabled = last != null, onClick = {
                        settings.recordFalseTrigger()
                        diagnosticsVersion++
                    }) { Text(if (last != null) "That was a false trigger (" + last.id + ")" else "That was a false trigger") }
                    TextButton(onClick = { settings.resetDiagnostics(); diagnosticsVersion++ }) { Text("Reset") }
                }
            }

            HorizontalDivider()
            TextButton(onClick = { showTuning = !showTuning }) { Text(if (showTuning) "Hide developer tuning" else "Developer tuning") }
            if (showTuning) WakeTuningEditor(snapshot.tuning, enabled = !listening) { tuning ->
                if (tuning == null) settings.resetTuning() else settings.setTuning(tuning)
                refresh()
            }
        }
    }, confirmButton = { TextButton(onClick = onClose) { Text("Done") } })
}

@Composable
private fun WakeTuningEditor(current: WakeTuning, enabled: Boolean, onSave: (WakeTuning?) -> Unit) {
    fun fmt(v: Float) = String.format(Locale.ROOT, "%.2f", v)
    var threshold by remember(current) { mutableStateOf(fmt(current.sherpaThreshold)) }
    var score by remember(current) { mutableStateOf(fmt(current.sherpaScore)) }
    var ru by remember(current) { mutableStateOf(fmt(current.ruMinConf)) }
    var uk by remember(current) { mutableStateOf(fmt(current.ukMinConf)) }
    Text("For hardware tuning. Defaults come from the synthetic-speech lab. Applied at the next start.",
        style = MaterialTheme.typography.bodySmall)
    for ((label, value, set) in listOf(
        Triple("English keyword threshold (lower = more sensitive)", threshold) { v: String -> threshold = v },
        Triple("English keyword score (boost)", score) { v: String -> score = v },
        Triple("Russian min word confidence", ru) { v: String -> ru = v },
        Triple("Ukrainian min word confidence", uk) { v: String -> uk = v }
    )) {
        OutlinedTextField(value = value, onValueChange = { if (it.length <= 5) set(it) }, label = { Text(label) },
            enabled = enabled, singleLine = true)
    }
    Row {
        TextButton(enabled = enabled, onClick = {
            onSave(WakeTuning(
                threshold.toFloatOrNull() ?: Float.NaN, score.toFloatOrNull() ?: Float.NaN,
                ru.toFloatOrNull() ?: Float.NaN, uk.toFloatOrNull() ?: Float.NaN
            ).sanitized())
        }) { Text("Save") }
        TextButton(enabled = enabled, onClick = { onSave(null) }) { Text("Defaults") }
    }
}
