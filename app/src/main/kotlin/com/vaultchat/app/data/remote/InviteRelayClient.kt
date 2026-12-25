package com.vaultchat.app.data.remote

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class RelayIncomingFrame(
    val topic: String,
    val opaquePayload: String,
    val serverTimeSec: Long
)

@Serializable
private data class NtfyWsEvent(
    val id: String = "",
    val time: Long = 0L,
    val event: String = "",
    val topic: String = "",
    val message: String = ""
)

/**
 * Zero-knowledge real-time internet relay for 2-phone invite-link chats.
 * Uses opaque SHA-256 topic IDs and transmits strictly base64url AES-256-GCM ciphertext
 * over HTTPS POST + WSS WebSocket (default relay: ntfy.sh, swappable with any self-hosted server).
 */
class InviteRelayClient(
    private val baseHttpUrl: String = "https://ntfy.sh",
    private val baseWsUrl: String = "wss://ntfy.sh",
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val _incoming = MutableSharedFlow<RelayIncomingFrame>(extraBufferCapacity = 256)
    val incoming: SharedFlow<RelayIncomingFrame> = _incoming.asSharedFlow()

    private val _topicConnected = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val topicConnected: SharedFlow<String> = _topicConnected.asSharedFlow()

    private val activeSockets = ConcurrentHashMap<String, WebSocket>()
    private val desiredTopics = ConcurrentHashMap.newKeySet<String>()
    private val reconnectAttempts = ConcurrentHashMap<String, Int>()

    fun ensureSubscribed(topic: String) {
        if (!desiredTopics.add(topic) && activeSockets.containsKey(topic)) return
        openTopicSocket(topic)
    }

    private fun openTopicSocket(topic: String) {
        if (activeSockets.containsKey(topic)) return
        val request = Request.Builder()
            .url("$baseWsUrl/$topic/ws?since=all")
            .build()

        val ws = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempts[topic] = 0
                _topicConnected.tryEmit(topic)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val event = json.decodeFromString<NtfyWsEvent>(text)
                    if (event.event == "message" && event.message.isNotBlank()) {
                        _incoming.tryEmit(
                            RelayIncomingFrame(
                                topic = event.topic.ifBlank { topic },
                                opaquePayload = event.message.trim(),
                                serverTimeSec = event.time
                            )
                        )
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                activeSockets.remove(topic)
                scheduleReconnect(topic)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                activeSockets.remove(topic)
                scheduleReconnect(topic)
            }
        })
        activeSockets[topic] = ws
    }

    private fun scheduleReconnect(topic: String) {
        if (!desiredTopics.contains(topic)) return
        val attempt = (reconnectAttempts[topic] ?: 0) + 1
        reconnectAttempts[topic] = attempt
        val backoffMs = minOf(20_000L, 1_500L * attempt)
        scope.launch {
            delay(backoffMs)
            if (desiredTopics.contains(topic)) openTopicSocket(topic)
        }
    }

    suspend fun publish(topic: String, opaquePayload: String): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val request = Request.Builder()
                .url("$baseHttpUrl/$topic")
                .post(opaquePayload.toRequestBody("text/plain".toMediaType()))
                .build()
            httpClient.newCall(request).execute().use { response ->
                response.isSuccessful
            }
        }.getOrDefault(false)
    }

    fun unsubscribeAll() {
        desiredTopics.clear()
        activeSockets.values.forEach { it.close(1000, "Closing") }
        activeSockets.clear()
    }
}
