package com.vaultchat.app.data.remote

import android.util.Log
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
 * Zero-knowledge real-time internet relay for 2-phone invite-link chats and permanent contacts.
 * Uses opaque SHA-256 topic IDs and transmits strictly base64url AES-256-GCM ciphertext
 * over HTTPS POST + WSS WebSocket (default relay: ntfy.sh, swappable with any self-hosted server).
 */
class InviteRelayClient(
    baseHttpUrl: String = DEFAULT_HTTP_URL,
    baseWsUrl: String = DEFAULT_WS_URL,
    private val json: Json = Json { ignoreUnknownKeys = true }
) {
    companion object {
        const val DEFAULT_HTTP_URL = "https://ntfy.sh"
        const val DEFAULT_WS_URL = "wss://ntfy.sh"
        private const val TAG = "VaultChatRelay"
    }

    @Volatile
    private var httpBase: String = baseHttpUrl.trimEnd('/')
    @Volatile
    private var wsBase: String = baseWsUrl.trimEnd('/')
    @Volatile
    var lastPublishError: String? = null
        private set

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

    fun getHttpBaseUrl(): String = httpBase

    /**
     * Switches the relay server (e.g., to a self-hosted ntfy instance) and reconnects active topics.
     */
    fun updateServerUrl(rawHttpUrl: String) {
        val clean = rawHttpUrl.trim().trimEnd('/').ifEmpty { DEFAULT_HTTP_URL }
        val normalizedHttp = if (clean.startsWith("http://") || clean.startsWith("https://")) {
            clean
        } else {
            "https://$clean"
        }
        val normalizedWs = normalizedHttp
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://")
        if (normalizedHttp == httpBase) return
        httpBase = normalizedHttp
        wsBase = normalizedWs
        lastPublishError = null
        lastSeenServerTimeSec.clear()
        everConnected.clear()
        reconnectAttempts.clear()
        val topics = desiredTopics.toList()
        activeSockets.values.forEach { it.close(1000, "Relay changed") }
        activeSockets.clear()
        topics.forEach { openTopicSocket(it) }
    }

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
            .url("$wsBase/$topic/ws?since=$sinceParam")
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
                if (activeSockets.remove(topic, webSocket)) {
                    scheduleReconnect(topic)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "WS failure topic=$topic code=${response?.code} err=${t.message}")
                if (activeSockets.remove(topic, webSocket)) {
                    scheduleReconnect(topic)
                }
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
            val outcome = runCatching {
                val request = Request.Builder()
                    .url("$httpBase/$topic")
                    .post(opaquePayload.toRequestBody("text/plain".toMediaType()))
                    .build()
                postClient.newCall(request).execute().use { response ->
                    when {
                        response.isSuccessful -> {
                            lastPublishError = null
                            true
                        }
                        response.code == 429 -> {
                            val errMsg = "Relay daily limit reached (HTTP 429 on $httpBase). Wait for reset or change relay server in Profile."
                            lastPublishError = errMsg
                            Log.w(TAG, errMsg)
                            return@withContext false
                        }
                        else -> {
                            val body = runCatching { response.body?.string().orEmpty().take(160) }.getOrDefault("")
                            lastPublishError = "Relay error HTTP ${response.code}: $body"
                            Log.w(TAG, "POST failed topic=$topic HTTP ${response.code}: $body")
                            false
                        }
                    }
                }
            }.getOrElse { ex ->
                lastPublishError = "Network error: ${ex.message ?: ex::class.simpleName}"
                Log.w(TAG, "POST exception topic=$topic: ${ex.message}")
                false
            }
            if (outcome) return@withContext true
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
