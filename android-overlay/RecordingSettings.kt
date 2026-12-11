package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.content.Context
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.runtime.Composable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class RecordingSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("visionclaude_recording", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(prefs.getBoolean("auto_record", false))
    val autoRecord = state.asStateFlow()
    fun setAutoRecord(enabled: Boolean) {
        prefs.edit().putBoolean("auto_record", enabled).apply()
        state.value = enabled
    }
}

@Composable
fun AutoRecordingToggle(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Automatic recording")
            Text("Record during active glasses camera sessions")
        }
        Switch(checked = enabled, onCheckedChange = onChange)
    }
}

/** Pure policy; the recording engine must serialize and acknowledge actual start/stop. */
fun shouldRecord(cameraActive: Boolean, autoRecord: Boolean, manualRecord: Boolean): Boolean =
    cameraActive && (autoRecord || manualRecord)
