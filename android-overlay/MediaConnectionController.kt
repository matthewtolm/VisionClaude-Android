package com.meta.wearable.dat.externalsampleapps.cameraaccess.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/** Call public methods on Main; callbacks are dispatched onto Main. */
class MediaConnectionController(
    private val scope: CoroutineScope,
    private val baseUrl: String,
    private val token: String,
    private val onEvent: (JSONObject) -> Unit
) {
    enum class State { OFFLINE, CONNECTING, READY, RETRYING, BLOCKED }
    private val mutableState = MutableStateFlow(State.OFFLINE)
    val state = mutableState.asStateFlow()
    private var socket: MediaSocket? = null
    private var task: Job? = null
    private var generation = 0L
    private var enabled = false
    private var delayMs = 1000L

    fun start() {
        if (enabled) return
        enabled = true
        delayMs = 1000
        connect()
    }

    private fun connect() {
        val id = ++generation
        mutableState.value = State.CONNECTING
        socket = MediaSocket(baseUrl, token, { event ->
            scope.launch(Dispatchers.Main.immediate) {
                if (!enabled || id != generation) return@launch
                if (event.optString("type") == "ready") {
                    mutableState.value = State.READY
                    delayMs = 1000
                    task?.cancel()
                    task = scope.launch(Dispatchers.Main.immediate) {
                        while (isActive) {
                            delay(10000)
                            if (socket?.heartbeat() != true) {
                                retry()
                                break
                            }
                        }
                    }
                }
                onEvent(event)
            }
        }, { code ->
            scope.launch(Dispatchers.Main.immediate) {
                if (!enabled || id != generation) return@launch
                if (code in listOf(401, 403, 1008)) {
                    stop()
                    mutableState.value = State.BLOCKED
                } else retry()
            }
        })
        socket?.connect()
        task = scope.launch(Dispatchers.Main.immediate) {
            delay(20000)
            if (id == generation && mutableState.value == State.CONNECTING) retry()
        }
    }

    private fun retry() {
        if (!enabled) return
        ++generation
        socket?.close()
        socket = null
        task?.cancel()
        mutableState.value = State.RETRYING
        val wait = delayMs
        delayMs = (delayMs * 2).coerceAtMost(30000)
        task = scope.launch(Dispatchers.Main.immediate) {
            delay(wait)
            connect()
        }
    }

    fun startRecording(fps: Int = 10) = socket?.startRecording(fps) == true
    fun startTimestampedRecording(fps: Int = 10, audio: Boolean = false) = socket?.startTimestampedRecording(fps, audio = audio) == true
    fun sendTimestampedFrame(timestampUs: Long, jpeg: ByteArray) = socket?.sendTimestampedFrame(timestampUs, jpeg) == true
    fun sendTimestampedAudio(timestampUs: Long, pcm: ByteArray) = socket?.sendTimestampedAudio(timestampUs, pcm) == true
    fun stopRecording() = socket?.stopRecording() == true
    fun sendFrame(jpeg: ByteArray) = socket?.sendFrame(jpeg) == true

    fun stop() {
        enabled = false
        ++generation
        task?.cancel()
        task = null
        socket?.close()
        socket = null
        mutableState.value = State.OFFLINE
    }
}
