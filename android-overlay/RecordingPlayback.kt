package com.meta.wearable.dat.externalsampleapps.cameraaccess

import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.meta.wearable.dat.externalsampleapps.cameraaccess.network.ServerProfile
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.UUID

@Composable
fun RecordingPlaybackDialog(profile: ServerProfile, token: String, id: UUID, onClose: () -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember { mutableStateOf<VideoView?>(null) }
    var status by remember { mutableStateOf("Loading video...") }
    val url = remember(profile, id) {
        profile.baseUrl.toHttpUrl().also { require(it.isHttps) }.newBuilder()
            .addPathSegment("videos").addPathSegment(id.toString()).build().toString()
    }
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) player?.pause()
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            player?.stopPlayback()
        }
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Recording playback") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                AndroidView(
                    modifier = Modifier.fillMaxWidth().height(240.dp),
                    factory = { context ->
                        VideoView(context).apply {
                            val controls = MediaController(context)
                            controls.setAnchorView(this)
                            setMediaController(controls)
                            setOnPreparedListener { status = "Ready"; controls.show(3000) }
                            setOnCompletionListener { status = "Playback completed" }
                            setOnErrorListener { _, _, _ -> status = "Playback failed; check server and connection"; true }
                            setVideoURI(Uri.parse(url), mapOf(
                                "Authorization" to "Bearer " + token,
                                "android-allow-cross-domain-redirect" to "0"
                            ))
                            player = this
                        }
                    }
                )
                Text(status)
                Row {
                    TextButton(onClick = { player?.start() }) { Text("Play") }
                    TextButton(onClick = { player?.pause() }) { Text("Pause") }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } }
    )
}
