package com.localasr.subtitle.net

import android.util.Log
import com.localasr.subtitle.SubtitleMode
import com.localasr.subtitle.model.SubtitleMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

enum class WsConnState(val label: String) {
    DISCONNECTED("未连接"),
    CONNECTING("连接中..."),
    CONNECTED("已连接")
}

class SubtitleWsClient(
    private val scope: CoroutineScope,
    private val onStateChanged: (WsConnState, String?) -> Unit,
    private val onMessage: (SubtitleMessage) -> Unit
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    @Volatile
    private var targetUrl: String = ""
    @Volatile
    private var currentMode: SubtitleMode = SubtitleMode.BILINGUAL
    @Volatile
    private var currentPartial: Boolean = true

    private val shouldReconnect = AtomicBoolean(false)
    private var reconnectJob: Job? = null
    private var retryDelayMs = 1000L

    fun connect(url: String, mode: SubtitleMode, enablePartial: Boolean) {
        targetUrl = url
        currentMode = mode
        currentPartial = enablePartial
        shouldReconnect.set(true)
        retryDelayMs = 1000L
        openSocket()
    }

    private fun openSocket() {
        webSocket?.cancel()
        onStateChanged(WsConnState.CONNECTING, null)
        val request = Request.Builder().url(targetUrl).build()
        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                retryDelayMs = 1000L
                onStateChanged(WsConnState.CONNECTED, null)
                sendConfig(currentMode, currentPartial)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                val parsed = SubtitleMessage.parse(text) ?: return
                onMessage(parsed)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                onStateChanged(WsConnState.DISCONNECTED, reason.ifBlank { null })
                scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WebSocket failure: ${t.message}")
                onStateChanged(WsConnState.DISCONNECTED, t.message ?: "连接失败")
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch(Dispatchers.IO) {
            delay(retryDelayMs)
            retryDelayMs = (retryDelayMs * 2).coerceAtMost(8000L)
            if (isActive && shouldReconnect.get()) {
                openSocket()
            }
        }
    }

    fun sendPcm(pcmBytes: ByteArray, length: Int) {
        val ws = webSocket ?: return
        // 避免网络卡顿时队列无限积压导致延迟雪崩（队列超过 ~1 秒 PCM 即丢弃）
        if (ws.queueSize() > 32000L) return
        ws.send(pcmBytes.toByteString(0, length))
    }

    fun sendConfig(mode: SubtitleMode, enablePartial: Boolean) {
        currentMode = mode
        currentPartial = enablePartial
        val json = JSONObject()
            .put("type", "config")
            .put("mode", mode.wireValue)
            .put("enable_partial", enablePartial)
            .toString()
        webSocket?.send(json)
    }

    fun sendFlush() {
        webSocket?.send("""{"type":"flush"}""")
    }

    fun disconnect() {
        shouldReconnect.set(false)
        reconnectJob?.cancel()
        webSocket?.close(1000, "user_stop")
        webSocket = null
        onStateChanged(WsConnState.DISCONNECTED, null)
    }

    companion object {
        private const val TAG = "SubtitleWsClient"
    }
}
