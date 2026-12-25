package com.vaultchat.app.data.remote

import com.vaultchat.app.data.remote.dto.EncryptedMessageEnvelopeDto
import com.vaultchat.app.data.remote.dto.ReceiptAckDto
import com.vaultchat.app.data.remote.dto.SocketFrameDto
import com.vaultchat.app.data.remote.dto.TypingEventDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

sealed interface SocketEvent {
    data class EncryptedMessageReceived(val envelope: EncryptedMessageEnvelopeDto) : SocketEvent
    data class ReceiptReceived(val receipt: ReceiptAckDto) : SocketEvent
    data class TypingChanged(val event: TypingEventDto) : SocketEvent
    data class PresenceChanged(val userId: String, val isOnline: Boolean, val lastSeenAt: Long) : SocketEvent
}

interface MessageTransport {
    val events: SharedFlow<SocketEvent>
    val isConnected: StateFlow<Boolean>
    fun connect(userId: String, authToken: String = "")
    fun disconnect()
    suspend fun sendEncryptedEnvelope(envelope: EncryptedMessageEnvelopeDto): Boolean
    suspend fun sendTyping(chatId: String, userId: String, isTyping: Boolean)
    suspend fun sendReceipt(receipt: ReceiptAckDto)
}

/**
 * Production OkHttp WebSocket client with automatic exponential-backoff reconnection
 * and strictly encrypted JSON frame transport.
 */
class VaultChatWebSocketClient(
    private val wsUrl: String,
    private val json: Json,
    private val okHttpClient: OkHttpClient = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
) : MessageTransport {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _events = MutableSharedFlow<SocketEvent>(extraBufferCapacity = 64)
    override val events: SharedFlow<SocketEvent> = _events.asSharedFlow()

    private val _isConnected = MutableStateFlow(false)
    override val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private var webSocket: WebSocket? = null
    private var shouldReconnect = false
    private var reconnectAttempt = 0
    private var currentUserId: String = ""
    private var currentToken: String = ""

    override fun connect(userId: String, authToken: String) {
        currentUserId = userId
        currentToken = authToken
        shouldReconnect = true
        openSocket()
    }

    private fun openSocket() {
        val request = Request.Builder()
            .url("$wsUrl?userId=$currentUserId")
            .apply {
                if (currentToken.isNotBlank()) {
                    addHeader("Authorization", "Bearer $currentToken")
                }
            }
            .build()

        webSocket = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                _isConnected.value = true
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    val frame = json.decodeFromString<SocketFrameDto>(text)
                    when (frame.event) {
                        "MESSAGE" -> frame.message?.let {
                            _events.tryEmit(SocketEvent.EncryptedMessageReceived(it))
                        }
                        "RECEIPT" -> frame.receipt?.let {
                            _events.tryEmit(SocketEvent.ReceiptReceived(it))
                        }
                        "TYPING" -> frame.typing?.let {
                            _events.tryEmit(SocketEvent.TypingChanged(it))
                        }
                        "PRESENCE" -> if (frame.userId != null && frame.isOnline != null) {
                            _events.tryEmit(
                                SocketEvent.PresenceChanged(
                                    userId = frame.userId,
                                    isOnline = frame.isOnline,
                                    lastSeenAt = frame.lastSeenAt ?: System.currentTimeMillis()
                                )
                            )
                        }
                    }
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                _isConnected.value = false
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                _isConnected.value = false
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldReconnect) return
        val backoffMs = minOf(30_000L, 1_000L * (1L shl minOf(reconnectAttempt, 5)))
        reconnectAttempt += 1
        scope.launch {
            delay(backoffMs)
            if (shouldReconnect) openSocket()
        }
    }

    override fun disconnect() {
        shouldReconnect = false
        webSocket?.close(1000, "User disconnect")
        webSocket = null
        _isConnected.value = false
    }

    override suspend fun sendEncryptedEnvelope(envelope: EncryptedMessageEnvelopeDto): Boolean {
        val frame = SocketFrameDto(event = "MESSAGE", message = envelope)
        return webSocket?.send(json.encodeToString(frame)) ?: false
    }

    override suspend fun sendTyping(chatId: String, userId: String, isTyping: Boolean) {
        val frame = SocketFrameDto(
            event = "TYPING",
            typing = TypingEventDto(chatId = chatId, userId = userId, isTyping = isTyping)
        )
        webSocket?.send(json.encodeToString(frame))
    }

    override suspend fun sendReceipt(receipt: ReceiptAckDto) {
        val frame = SocketFrameDto(event = "RECEIPT", receipt = receipt)
        webSocket?.send(json.encodeToString(frame))
    }
}
