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

    // Dedicated WebSocket client (infinite read timeout + keepalive pings)
    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    // Dedicated HTTP POST client with bounded timeouts so publish() never hangs on stale sockets
    private val postClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _incoming = MutableSharedFlow<RelayIncomingFrame>(extraBufferCapacity = 256)
    val incoming: SharedFlow<RelayIncomingFrame> = _incoming.asSharedFlow()

    private val _topicConnected = MutableSharedFlow<String>(extraBufferCapacity = 32)
    val topicConnected: SharedFlow<String> = _topicConnected.asSharedFlow()

    private val activeSockets = ConcurrentHashMap<String, WebSocket>()
    private val desiredTopics = ConcurrentHashMap.newKeySet<String>()
    private val reconnectAttempts = ConcurrentHashMap<String, Int>()
    private val lastSeenServerTimeSec = ConcurrentHashMap<String, Long>()
    private val everConnected = ConcurrentHashMap.newKeySet<String>()

    fun ensureSubscribed(topic: String) {
        if (!desiredTopics.add(topic) && activeSockets.containsKey(topic)) return
        openTopicSocket(topic)
    }

    /**
     * Re-opens any desired WebSocket whose connection dropped while the device slept.
     */
    fun ensureAllAlive() {
        desiredTopics.forEach { topic ->
            if (!activeSockets.containsKey(topic)) {
                openTopicSocket(topic)
            }
        }
    }

    private fun openTopicSocket(topic: String) {
        if (activeSockets.containsKey(topic)) return
        val sinceParam = if (everConnected.contains(topic)) {
            val last = lastSeenServerTimeSec[topic]
            if (last != null && last > 0L) (last - 5L).coerceAtLeast(1L).toString() else "10m"
        } else {
            "all"
        }
        val request = Request.Builder()
            .url("$baseWsUrl/$topic/ws?since=$sinceParam")
            .build()

        val ws = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempts[topic] = 0
                everConnected.add(topic)
                _topicConnected.tryEmit(topic)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val event = json.decodeFromString<NtfyWsEvent>(text)
                    if (event.event == "message" && event.message.isNotBlank()) {
                        val eventTopic = event.topic.ifBlank { topic }
                        if (event.time > 0L) {
                            lastSeenServerTimeSec.merge(eventTopic, event.time) { old, nw -> maxOf(old, nw) }
                        }
                        _incoming.tryEmit(
                            RelayIncomingFrame(
                                topic = eventTopic,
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
        val backoffMs = minOf(30_000L, 2_000L * attempt)
        scope.launch {
            delay(backoffMs)
            if (desiredTopics.contains(topic)) openTopicSocket(topic)
        }
    }

    suspend fun publish(topic: String, opaquePayload: String): Boolean = withContext(Dispatchers.IO) {
        repeat(2) { attempt ->
            val result = runCatching {
                val request = Request.Builder()
                    .url("$baseHttpUrl/$topic")
                    .post(opaquePayload.toRequestBody("text/plain".toMediaType()))
                    .build()
                postClient.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful -> true
                        response.code == 429 -> return@withContext false // rate-limited; don't retry-hammer
                        else -> false
                    }
                }
            }.getOrDefault(false)
            if (result) return@withContext true
            if (attempt == 0) delay(1_200L)
        }
        false
    }

    fun unsubscribe(topic: String) {
        desiredTopics.remove(topic)
        reconnectAttempts.remove(topic)
        lastSeenServerTimeSec.remove(topic)
        everConnected.remove(topic)
        activeSockets.remove(topic)?.close(1000, "Chat deleted")
    }

    fun unsubscribeAll() {
        desiredTopics.clear()
        activeSockets.values.forEach { it.close(1000, "Closing") }
        activeSockets.clear()
    }
}
