package com.meta.wearable.dat.externalsampleapps.cameraaccess.stream

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

class RecordingAudioSettings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("visionclaude_recording", Context.MODE_PRIVATE)
    fun enabled(): Boolean = prefs.getBoolean("record_audio", false)
    fun setEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("record_audio", enabled).apply()
    }
}

@Composable
fun RecordingAudioToggle(enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row {
        Column(Modifier.weight(1f)) {
            Text("Record audio")
            Text("Include microphone audio in video recordings")
        }
        Switch(checked = enabled, onCheckedChange = onChange)
    }
}
