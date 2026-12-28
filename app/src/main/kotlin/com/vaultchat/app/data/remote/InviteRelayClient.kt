package com.vaultchat.app.data.remote

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

data class RelayIncomingFrame(
    val topic: String,
    val opaquePayload: String,
    val serverTimeSec: Long,
    val isRetained: Boolean = false,
    val isPresence: Boolean = false
)

/**
 * Bidirectional zero-knowledge MQTT 3.1.1 over WSS signaling client.
 *
 * - Single persistent 2-way TLS WebSocket for ALL topics (send + receive instantly with zero HTTP POSTs).
 * - Zero credit card, zero server setup, zero 250/day ntfy.sh IP cap.
 * - Uses QoS 0 + RETAIN=0 for all signaling/status packets so the broker stores nothing.
 * - Optional RETAIN=1 is used strictly on per-sender encrypted presence sub-topics (`<topic>/p/<senderId>`)
 *   holding only the opaque AES-256-GCM encrypted last-seen timestamp (zero messages, files, or media).
 * - Automatic failover across verified public WSS brokers (EMQX -> HiveMQ).
 */
class InviteRelayClient(
    baseHttpUrl: String = DEFAULT_HTTP_URL,
    baseWsUrl: String = DEFAULT_WS_URL,
    @Suppress("UNUSED_PARAMETER") private val json: Json = Json { ignoreUnknownKeys = true }
) {
    companion object {
        const val DEFAULT_HTTP_URL = "wss://broker.emqx.io:8084/mqtt"
        const val DEFAULT_WS_URL = "wss://broker.emqx.io:8084/mqtt"
        private const val TAG = "VaultChatRelay"
        private const val TOPIC_PREFIX = "vaultchat/v1/"
        private const val KEEPALIVE_SEC = 60
        private const val PING_INTERVAL_MS = 25_000L

        private val DEFAULT_BROKERS = listOf(
            "wss://broker.emqx.io:8084/mqtt",
            "wss://broker.hivemq.com:8884/mqtt"
        )
    }

    @Volatile
    private var brokerUrl: String = normalizeBrokerUrl(baseWsUrl.ifBlank { baseHttpUrl })
    @Volatile
    private var brokerIndex: Int = 0
    @Volatile
    private var customBrokerPinned: Boolean =
        brokerUrl != DEFAULT_WS_URL && !brokerUrl.contains("ntfy.sh")
    @Volatile
    var lastPublishError: String? = null
        private set

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wsClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    private val _incoming = MutableSharedFlow<RelayIncomingFrame>(extraBufferCapacity = 256)
    val incoming: SharedFlow<RelayIncomingFrame> = _incoming.asSharedFlow()

    private val _topicConnected = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val topicConnected: SharedFlow<String> = _topicConnected.asSharedFlow()

    private val _networkChanged = MutableSharedFlow<String>(extraBufferCapacity = 16)
    val networkChanged: SharedFlow<String> = _networkChanged.asSharedFlow()

    private val desiredTopics = ConcurrentHashMap.newKeySet<String>()
    private val presenceTopics = ConcurrentHashMap.newKeySet<String>()
    private val packetIdSeq = AtomicInteger(1)
    private val connectLock = Any()
    private val rxLock = Any()
    private val rxBuffer = ByteArrayOutputStream()
    private val connectWaiters = mutableListOf<CompletableDeferred<Boolean>>()

    @Volatile
    private var activeSocket: WebSocket? = null
    @Volatile
    private var isMqttConnected: Boolean = false
    @Volatile
    private var isConnecting: Boolean = false
    @Volatile
    private var lastBrokerRxMs: Long = 0L
    @Volatile
    private var reconnectAttempt: Int = 0
    private var pingJob: Job? = null
    private var reconnectJob: Job? = null
    private var networkCallbackRegistered = false
    @Volatile
    private var lastNetworkHandle: Long = 0L
    @Volatile
    private var lastLinkSignature: String = ""
    @Volatile
    private var lastNetworkLost: Boolean = false
    @Volatile
    private var lastNetworkNotifyMs: Long = 0L

    /**
     * Watches OS network switches (Wi-Fi <-> Mobile Data), IP renewals, and temporary drops
     * so half-open stale sockets are torn down immediately and P2P sessions reconnect cleanly.
     */
    fun attachNetworkMonitor(context: Context) {
        synchronized(connectLock) {
            if (networkCallbackRegistered) return
            networkCallbackRegistered = true
        }
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val handle = network.networkHandle
                    val changed = (lastNetworkHandle != 0L && lastNetworkHandle != handle) || lastNetworkLost
                    lastNetworkHandle = handle
                    lastNetworkLost = false
                    if (changed) {
                        Log.i(TAG, "Network switched/restored (handle=$handle) — reconnecting MQTT-WSS & P2P")
                        onNetworkChanged(reason = "network_available")
                    }
                }

                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
                    if (lastNetworkHandle != 0L && network.networkHandle != lastNetworkHandle) return
                    val sig = linkProperties.linkAddresses
                        .mapNotNull { it.address.hostAddress }
                        .sorted()
                        .joinToString(",")
                    val prev = lastLinkSignature
                    lastLinkSignature = sig
                    if (prev.isNotEmpty() && sig.isNotEmpty() && sig != prev) {
                        Log.i(TAG, "IP/link changed — reconnecting MQTT-WSS & P2P")
                        onNetworkChanged(reason = "ip_changed")
                    }
                }

                override fun onLost(network: Network) {
                    if (network.networkHandle == lastNetworkHandle) {
                        lastNetworkLost = true
                    }
                }
            })
        }.onFailure {
            Log.w(TAG, "NetworkCallback registration failed: ${it.message}")
        }
    }

    fun onNetworkChanged(reason: String = "manual") {
        val now = System.currentTimeMillis()
        if (reason != "manual" && now - lastNetworkNotifyMs < 400L) return
        lastNetworkNotifyMs = now
        synchronized(connectLock) {
            reconnectAttempt = 0
            if (!customBrokerPinned) {
                brokerIndex = 0
                brokerUrl = DEFAULT_BROKERS[0]
            }
        }
        closeActiveSocket(immediateCancel = true)
        if (desiredTopics.isNotEmpty() || connectWaiters.isNotEmpty()) {
            ensureSocketConnected()
        }
        _networkChanged.tryEmit(reason)
    }

    fun getHttpBaseUrl(): String = brokerUrl

    fun updateServerUrl(rawUrl: String) {
        val clean = rawUrl.trim()
        if (clean.isEmpty() || clean.contains("ntfy.sh")) {
            customBrokerPinned = false
            brokerIndex = 0
            brokerUrl = DEFAULT_BROKERS[0]
        } else {
            customBrokerPinned = true
            brokerUrl = normalizeBrokerUrl(clean)
        }
        reconnectAttempt = 0
        lastPublishError = null
        forceReconnect()
    }

    fun ensureSubscribed(topic: String, subscribePresence: Boolean = true) {
        if (topic.isBlank()) return
        val isNew = desiredTopics.add(topic)
        val isNewPresence = if (subscribePresence) presenceTopics.add(topic) else false
        if (isMqttConnected) {
            if (isNew) {
                sendSubscribe(activeSocket, topic)
                _topicConnected.tryEmit(topic)
            }
            if (isNewPresence) {
                sendSubscribe(activeSocket, "$topic/p/+")
            }
        } else {
            ensureSocketConnected()
        }
    }

    fun unsubscribe(topic: String) {
        desiredTopics.remove(topic)
        val hadPresence = presenceTopics.remove(topic)
        if (isMqttConnected) {
            sendUnsubscribe(activeSocket, topic)
            if (hadPresence) {
                sendUnsubscribe(activeSocket, "$topic/p/+")
            }
        }
    }

    fun unsubscribeAll() {
        val topics = desiredTopics.toList()
        val pTopics = presenceTopics.toList()
        desiredTopics.clear()
        presenceTopics.clear()
        if (isMqttConnected) {
            topics.forEach { sendUnsubscribe(activeSocket, it) }
            pTopics.forEach { sendUnsubscribe(activeSocket, "$it/p/+") }
        }
        closeActiveSocket()
    }

    fun ensureAllAlive() {
        if (desiredTopics.isEmpty()) return
        val ws = activeSocket
        if (isMqttConnected && ws != null) {
            val silentMs = System.currentTimeMillis() - lastBrokerRxMs
            if (lastBrokerRxMs > 0L && silentMs > 65_000L) {
                Log.w(TAG, "MQTT-WSS stale socket (${silentMs}ms without broker RX) — forcing reconnect")
                closeActiveSocket(immediateCancel = true)
                ensureSocketConnected()
                return
            }
            if (lastBrokerRxMs > 0L && silentMs > PING_INTERVAL_MS) {
                val ok = runCatching { ws.send(byteArrayOf(0xC0.toByte(), 0x00).toByteString()) }.getOrDefault(false)
                if (!ok) {
                    onSocketLost()
                }
            }
            return
        }
        if (!isMqttConnected && !isConnecting) {
            ensureSocketConnected()
        }
    }

    suspend fun publish(topic: String, opaquePayload: String, retain: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        if (topic.isBlank()) return@withContext false
        if (!isMqttConnected) {
            val ok = awaitConnected(timeoutMs = 6_000L)
            if (!ok) {
                lastPublishError = "Signaling broker unreachable"
                Log.w(TAG, "Publish failed — MQTT not connected topic=$topic")
                return@withContext false
            }
        }
        val ws = activeSocket ?: return@withContext false
        val frame = encodeMqttPublish(TOPIC_PREFIX + topic, opaquePayload.toByteArray(Charsets.UTF_8), retain = retain)
        val sent = runCatching { ws.send(frame.toByteString()) }.getOrDefault(false)
        if (sent) {
            lastPublishError = null
        } else {
            lastPublishError = "Signaling send failed"
            Log.w(TAG, "ws.send returned false topic=$topic")
        }
        sent
    }

    private suspend fun awaitConnected(timeoutMs: Long): Boolean {
        if (isMqttConnected) return true
        val waiter = CompletableDeferred<Boolean>()
        synchronized(connectWaiters) { connectWaiters.add(waiter) }
        ensureSocketConnected()
        if (isMqttConnected) {
            completeConnectWaiters(true)
            return true
        }
        return try {
            withTimeoutOrNull(timeoutMs) { waiter.await() } ?: false
        } finally {
            synchronized(connectWaiters) { connectWaiters.remove(waiter) }
        }
    }

    private fun completeConnectWaiters(connected: Boolean) {
        val copy = synchronized(connectWaiters) {
            val list = connectWaiters.toList()
            connectWaiters.clear()
            list
        }
        copy.forEach { it.complete(connected) }
    }

    private fun forceReconnect() {
        closeActiveSocket()
        ensureSocketConnected()
    }

    private fun closeActiveSocket(immediateCancel: Boolean = false) {
        synchronized(connectLock) {
            pingJob?.cancel()
            pingJob = null
            reconnectJob?.cancel()
            reconnectJob = null
            isMqttConnected = false
            isConnecting = false
            val ws = activeSocket
            activeSocket = null
            if (immediateCancel) {
                runCatching { ws?.cancel() }
            } else {
                runCatching { ws?.close(1000, "Reconnect") }
            }
        }
        synchronized(rxLock) { rxBuffer.reset() }
        completeConnectWaiters(false)
    }

    private fun ensureSocketConnected() {
        synchronized(connectLock) {
            if (isMqttConnected || isConnecting) return
            isConnecting = true
            synchronized(rxLock) { rxBuffer.reset() }

            val targetUrl = brokerUrl
            val request = Request.Builder()
                .url(targetUrl)
                .header("Sec-WebSocket-Protocol", "mqtt")
                .build()

            Log.i(TAG, "Connecting MQTT-WSS broker=$targetUrl")
            var createdWs: WebSocket? = null
            createdWs = wsClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    synchronized(connectLock) {
                        if (activeSocket !== webSocket) return
                    }
                    val clientId = "vc_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                    val connectPacket = encodeMqttConnect(clientId)
                    webSocket.send(connectPacket.toByteString())
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    if (activeSocket !== webSocket) return
                    handleIncomingBytes(webSocket, bytes.toByteArray())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    // Some brokers wrap MQTT binary frames if misconfigured; handle defensively
                    if (activeSocket !== webSocket) return
                    handleIncomingBytes(webSocket, text.toByteArray(Charsets.ISO_8859_1))
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (activeSocket !== webSocket) return
                    Log.w(TAG, "MQTT-WSS closed code=$code reason=$reason")
                    onSocketLost()
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (activeSocket !== webSocket) return
                    Log.w(TAG, "MQTT-WSS failure broker=$targetUrl code=${response?.code} err=${t.message}")
                    onSocketLost()
                }
            })
            activeSocket = createdWs
        }
    }

    private fun onSocketLost() {
        synchronized(connectLock) {
            pingJob?.cancel()
            pingJob = null
            activeSocket = null
            isMqttConnected = false
            isConnecting = false
        }
        synchronized(rxLock) { rxBuffer.reset() }
        completeConnectWaiters(false)
        scheduleReconnect()
    }

    private fun scheduleReconnect() {
        synchronized(connectLock) {
            if (reconnectJob?.isActive == true) return
            reconnectAttempt += 1
            // Keep both phones on the SAME primary broker (EMQX) to avoid split-brain after a single
            // Wi-Fi/mobile blip; only try backup HiveMQ after 6 consecutive failures.
            if (!customBrokerPinned) {
                val targetIndex = if (reconnectAttempt >= 6 && reconnectAttempt % 2 == 0) 1 else 0
                if (targetIndex != brokerIndex) {
                    brokerIndex = targetIndex
                    brokerUrl = DEFAULT_BROKERS[brokerIndex]
                    Log.i(TAG, "Switching MQTT-WSS broker=$brokerUrl after $reconnectAttempt attempts")
                }
            }
            val backoffMs = minOf(15_000L, 1_000L * reconnectAttempt)
            reconnectJob = scope.launch {
                delay(backoffMs)
                if (desiredTopics.isNotEmpty() || connectWaiters.isNotEmpty()) {
                    ensureSocketConnected()
                }
            }
        }
    }

    private fun startPingLoop(ws: WebSocket) {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive && activeSocket === ws && isMqttConnected) {
                delay(PING_INTERVAL_MS)
                if (activeSocket !== ws || !isMqttConnected) break
                val silentMs = System.currentTimeMillis() - lastBrokerRxMs
                if (lastBrokerRxMs > 0L && silentMs > 60_000L) {
                    Log.w(TAG, "MQTT-WSS PINGRESP timeout (${silentMs}ms) — dropping half-open socket")
                    onSocketLost()
                    break
                }
                val ok = runCatching { ws.send(byteArrayOf(0xC0.toByte(), 0x00).toByteString()) }.getOrDefault(false)
                if (!ok) {
                    onSocketLost()
                    break
                }
            }
        }
    }

    private fun handleIncomingBytes(ws: WebSocket, chunk: ByteArray) {
        val packets = mutableListOf<Pair<Int, ByteArray>>()
        synchronized(rxLock) {
            rxBuffer.write(chunk)
            var data = rxBuffer.toByteArray()
            var offset = 0
            while (offset < data.size) {
                if (data.size - offset < 2) break
                val header = data[offset].toInt() and 0xFF
                var multiplier = 1
                var remainingLen = 0
                var idx = offset + 1
                var lenComplete = false
                while (idx < data.size) {
                    val encoded = data[idx].toInt() and 0xFF
                    idx++
                    remainingLen += (encoded and 0x7F) * multiplier
                    if ((encoded and 0x80) == 0) {
                        lenComplete = true
                        break
                    }
                    multiplier *= 128
                    if (multiplier > 128 * 128 * 128) break
                }
                if (!lenComplete || data.size - idx < remainingLen) break
                val payload = data.copyOfRange(idx, idx + remainingLen)
                packets.add(header to payload)
                offset = idx + remainingLen
            }
            if (offset > 0) {
                rxBuffer.reset()
                if (offset < data.size) {
                    rxBuffer.write(data, offset, data.size - offset)
                }
            }
        }

        packets.forEach { (header, payload) ->
            lastBrokerRxMs = System.currentTimeMillis()
            when (header and 0xF0) {
                0x20 -> { // CONNACK
                    val rc = if (payload.size >= 2) payload[1].toInt() and 0xFF else 0xFF
                    if (rc == 0) {
                        Log.i(TAG, "MQTT-WSS CONNECTED broker=$brokerUrl topics=${desiredTopics.size}")
                        isMqttConnected = true
                        isConnecting = false
                        lastBrokerRxMs = System.currentTimeMillis()
                        reconnectAttempt = 0
                        lastPublishError = null
                        startPingLoop(ws)
                        desiredTopics.forEach { topic ->
                            sendSubscribe(ws, topic)
                            if (presenceTopics.contains(topic)) {
                                sendSubscribe(ws, "$topic/p/+")
                            }
                            _topicConnected.tryEmit(topic)
                        }
                        completeConnectWaiters(true)
                    } else {
                        Log.w(TAG, "MQTT CONNACK rejected rc=$rc")
                        lastPublishError = "Broker rejected connection (code $rc)"
                        onSocketLost()
                    }
                }

                0x30 -> { // PUBLISH
                    handleMqttPublishPacket(ws, header, payload)
                }

                0x90, 0xB0, 0xD0 -> {
                    // SUBACK / UNSUBACK / PINGRESP — nothing to do
                }
            }
        }
    }

    private fun handleMqttPublishPacket(ws: WebSocket, header: Int, payload: ByteArray) {
        if (payload.size < 2) return
        val qos = (header shr 1) and 0x03
        var pos = 0
        val topicLen = ((payload[pos].toInt() and 0xFF) shl 8) or (payload[pos + 1].toInt() and 0xFF)
        pos += 2
        if (pos + topicLen > payload.size) return
        val fullTopic = String(payload, pos, topicLen, Charsets.UTF_8)
        pos += topicLen

        if (qos > 0) {
            if (pos + 2 > payload.size) return
            val idHi = payload[pos]
            val idLo = payload[pos + 1]
            pos += 2
            if (qos == 1) {
                // Acknowledge QoS 1 if broker ever escalates
                ws.send(byteArrayOf(0x40, 0x02, idHi, idLo).toByteString())
            }
        }

        val isRetained = (header and 0x01) != 0
        val message = String(payload, pos, payload.size - pos, Charsets.UTF_8).trim()
        if (message.isEmpty()) return
        val strippedTopic = fullTopic.removePrefix(TOPIC_PREFIX)
        val presenceIdx = strippedTopic.indexOf("/p/")
        val isPresence = presenceIdx > 0
        val routedTopic = if (isPresence) strippedTopic.substring(0, presenceIdx) else strippedTopic
        _incoming.tryEmit(
            RelayIncomingFrame(
                topic = routedTopic,
                opaquePayload = message,
                serverTimeSec = System.currentTimeMillis() / 1000L,
                isRetained = isRetained,
                isPresence = isPresence
            )
        )
    }

    private fun sendSubscribe(ws: WebSocket?, topic: String) {
        ws ?: return
        val frame = encodeMqttSubscribe(TOPIC_PREFIX + topic, nextPacketId())
        runCatching { ws.send(frame.toByteString()) }
    }

    private fun sendUnsubscribe(ws: WebSocket?, topic: String) {
        ws ?: return
        val frame = encodeMqttUnsubscribe(TOPIC_PREFIX + topic, nextPacketId())
        runCatching { ws.send(frame.toByteString()) }
    }

    private fun nextPacketId(): Int {
        val id = packetIdSeq.getAndIncrement() and 0xFFFF
        return if (id == 0) 1 else id
    }

    private fun normalizeBrokerUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        if (trimmed.isEmpty() || trimmed.contains("ntfy.sh")) return DEFAULT_WS_URL
        return when {
            trimmed.startsWith("wss://") || trimmed.startsWith("ws://") -> trimmed
            trimmed.startsWith("https://") -> trimmed.replaceFirst("https://", "wss://")
            trimmed.startsWith("http://") -> trimmed.replaceFirst("http://", "ws://")
            else -> "wss://$trimmed"
        }
    }

    // ---- Pure-Kotlin MQTT 3.1.1 Packet Encoders ----

    private fun encodeMqttConnect(clientId: String): ByteArray {
        val varHeader = ByteArrayOutputStream().apply {
            writeUtf8("MQTT")
            write(0x04) // Protocol level 4 (MQTT 3.1.1)
            write(0x02) // Clean Session = 1
            write((KEEPALIVE_SEC shr 8) and 0xFF)
            write(KEEPALIVE_SEC and 0xFF)
        }
        val payload = ByteArrayOutputStream().apply {
            writeUtf8(clientId)
        }
        val body = varHeader.toByteArray() + payload.toByteArray()
        return wrapMqttPacket(0x10, body)
    }

    private fun encodeMqttSubscribe(topicFilter: String, packetId: Int): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write((packetId shr 8) and 0xFF)
            write(packetId and 0xFF)
            writeUtf8(topicFilter)
            write(0x00) // QoS 0 (ephemeral, zero broker storage)
        }.toByteArray()
        return wrapMqttPacket(0x82, body)
    }

    private fun encodeMqttUnsubscribe(topicFilter: String, packetId: Int): ByteArray {
        val body = ByteArrayOutputStream().apply {
            write((packetId shr 8) and 0xFF)
            write(packetId and 0xFF)
            writeUtf8(topicFilter)
        }.toByteArray()
        return wrapMqttPacket(0xA2, body)
    }

    private fun encodeMqttPublish(topic: String, payloadBytes: ByteArray, retain: Boolean = false): ByteArray {
        val body = ByteArrayOutputStream().apply {
            writeUtf8(topic)
            write(payloadBytes)
        }.toByteArray()
        // 0x30 = PUBLISH QoS=0 RETAIN=0 (ephemeral signaling); 0x31 = RETAIN=1 (encrypted presence timestamp only)
        val header = if (retain) 0x31 else 0x30
        return wrapMqttPacket(header, body)
    }

    private fun wrapMqttPacket(fixedHeader: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(2 + 4 + body.size)
        out.write(fixedHeader)
        var len = body.size
        do {
            var byte = len % 128
            len /= 128
            if (len > 0) byte = byte or 0x80
            out.write(byte)
        } while (len > 0)
        out.write(body)
        return out.toByteArray()
    }

    private fun ByteArrayOutputStream.writeUtf8(text: String) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        write((bytes.size shr 8) and 0xFF)
        write(bytes.size and 0xFF)
        write(bytes)
    }
}
