package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.nio.ByteBuffer

/** Single connection transport. Callbacks run on OkHttp threads. */
class MediaSocket(
    baseUrl: String,
    token: String,
    private val onEvent: (JSONObject) -> Unit,
    private val onDisconnected: (Int?) -> Unit
) {
    private val url = baseUrl.toHttpUrl().also {
        require(it.isHttps && it.username.isEmpty() && it.password.isEmpty())
    }.newBuilder().encodedPath("/ws/media").query(null).fragment(null).build()
    private val request = Request.Builder().url(url)
        .header("Authorization", "Bearer " + token.also { require(it.length >= 32) }).build()
    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false)
        .pingInterval(15, TimeUnit.SECONDS).build()
    private var socket: WebSocket? = null
    private var ready = false

    @Synchronized fun connect() {
        if (socket != null) return
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(ws: WebSocket, text: String) {
                val event = runCatching { JSONObject(text) }.getOrNull() ?: return
                synchronized(this@MediaSocket) {
                    if (socket !== ws) return
                    if (event.optString("type") == "ready") ready = true
                }
                onEvent(event)
            }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(code, null)
            }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) = disconnected(ws, code)
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) = disconnected(ws, response?.code)
        })
    }

    private fun disconnected(ws: WebSocket, code: Int?) {
        synchronized(this) {
            if (socket !== ws) return
            socket = null
            ready = false
        }
        onDisconnected(code)
    }

    @Synchronized private fun command(json: JSONObject): Boolean =
        ready && socket?.send(json.toString()) == true

    fun heartbeat(): Boolean = command(JSONObject().put("type", "ping"))
    fun startRecording(fps: Int = 10): Boolean {
        require(fps in 1..30)
        return command(JSONObject().put("type", "record.start").put("fps", fps))
    }
    fun startTimestampedRecording(fps: Int = 10, audio: Boolean = false,
        segmentSeconds: Int = 600, durationSeconds: Int? = null): Boolean {
        require(fps in 1..30 && segmentSeconds in 1..600)
        require(durationSeconds == null || durationSeconds in 1..86400)
        return command(JSONObject().put("type", "record.start").put("version", 2)
            .put("fps", fps).put("audio", audio).put("segment_seconds", segmentSeconds)
            .put("duration_seconds", durationSeconds ?: JSONObject.NULL))
    }

    fun sendTimestampedFrame(timestampUs: Long, jpeg: ByteArray): Boolean {
        require(timestampUs >= 0 && jpeg.size in 4..2097140)
        return sendFrame(packet("VID2", timestampUs, jpeg))
    }

    fun sendTimestampedAudio(timestampUs: Long, pcm: ByteArray): Boolean {
        require(timestampUs >= 0 && pcm.size in 2..48000 && pcm.size % 2 == 0)
        return sendFrame(packet("PCM2", timestampUs, pcm))
    }

    private fun packet(tag: String, timestampUs: Long, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(12 + payload.size).put(tag.toByteArray(Charsets.US_ASCII))
            .putLong(timestampUs).put(payload).array()

    fun stopRecording(): Boolean = command(JSONObject().put("type", "record.stop"))

    @Synchronized fun sendFrame(jpeg: ByteArray): Boolean {
        val ws = socket ?: return false
        if (!ready || jpeg.size !in 4..2097152 || ws.queueSize() + jpeg.size > 4194304L) return false
        return ws.send(jpeg.toByteString())
    }

    @Synchronized fun close() {
        ready = false
        socket?.cancel()
        socket = null
    }
}
