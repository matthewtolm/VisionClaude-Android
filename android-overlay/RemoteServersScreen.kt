package com.meta.wearable.dat.externalsampleapps.cameraaccess

import androidx.compose.foundation.layout.*
import kotlinx.coroutines.launch
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.ServerConnectionTest
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.ServerProfiles
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.ServerCredentials

@Composable
fun RemoteServersDialog(onClose: () -> Unit) {
    val context = LocalContext.current
    val profiles = remember { ServerProfiles(context) }
    val credentials = remember { ServerCredentials(context) }
    val recordingSettings = remember { com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingSettings(context) }
    val autoRecord by recordingSettings.autoRecord.collectAsState()
    val audioSettings = remember { com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingAudioSettings(context) }
    var recordAudio by remember { mutableStateOf(audioSettings.enabled()) }
    var entries by remember { mutableStateOf(profiles.list()) }
    var selected by remember { mutableStateOf(profiles.selected()?.id) }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf("") }
    fun refresh() {
        entries = profiles.list()
        selected = profiles.selected()?.id
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Remote servers") },
        text = {
            Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                entries.forEach { profile ->
                    Text(profile.name, style = MaterialTheme.typography.titleMedium)
                    Text(profile.baseUrl)
                    Row {
                        TextButton(onClick = { profiles.select(profile.id); refresh() }, enabled = selected != profile.id) {
                            Text(if (selected == profile.id) "Selected" else "Select")
                        }
                        TextButton(onClick = {
                            try { credentials.remove(profile.id); profiles.remove(profile.id); refresh(); error = "" }
                            catch (e: Exception) { error = "Could not remove server" }
                        }) { Text("Remove") }
                    }
                    HorizontalDivider()
                }
                val active = entries.firstOrNull { it.id == selected }
                Button(enabled = active != null && !testing, onClick = {
                    val profile = active ?: return@Button
                    testing = true
                    testResult = ""
                    scope.launch {
                        try {
                            val saved = credentials.load(profile.id)
                            testResult = profile.name + ": " + if (saved == null) "No access token" else ServerConnectionTest.check(profile, saved)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            testResult = "Unable to read server credentials"
                        } finally { testing = false }
                    }
                }) { Text(if (testing) "Testing..." else "Test selected server") }
                if (testResult.isNotEmpty()) Text(testResult)
                com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.AutoRecordingToggle(autoRecord, recordingSettings::setAutoRecord)
                Text("When enabled, camera sessions send video to the selected remote server.")
                com.meta.wearable.dat.externalsampleapps.cameraaccess.stream.RecordingAudioToggle(recordAudio) { enabled -> audioSettings.setEnabled(enabled); recordAudio = enabled }
                Text("Audio uses the Android microphone input route; changes apply to the next recording.")
                Text("Add server")
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                OutlinedTextField(address, { address = it }, label = { Text("HTTPS server URL") }, singleLine = true)
                OutlinedTextField(token, { token = it }, label = { Text("Access token") }, singleLine = true, visualTransformation = PasswordVisualTransformation())
                Button(onClick = {
                    try {
                        require(token.length in 32..4096 && token.none { it.isWhitespace() || it.isISOControl() })
                        val profile = profiles.add(name, address)
                        try { credentials.save(profile.id, token) }
                        catch (e: Exception) { profiles.remove(profile.id); throw e }
                        name = ""; address = ""; token = ""; error = ""; refresh()
                    } catch (e: Exception) { error = "Use a valid HTTPS root URL, name and access token of at least 32 characters." }
                }) { Text("Add server") }
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                Text("Connection testing verifies HTTPS and authentication. Live media transport is not yet enabled.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Done") } }
    )
}
