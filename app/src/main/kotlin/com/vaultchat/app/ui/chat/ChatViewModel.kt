package com.vaultchat.app.ui.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.vaultchat.app.core.media.EncryptedMediaStore
import com.vaultchat.app.domain.model.EncryptionSessionInfo
import com.vaultchat.app.domain.model.Message
import com.vaultchat.app.domain.model.MessageStatus
import com.vaultchat.app.domain.repository.ChatRepository
import com.vaultchat.app.domain.repository.EncryptionRepository
import com.vaultchat.app.domain.repository.UserRepository
import com.vaultchat.app.domain.usecase.DeleteChatHistoryUseCase
import com.vaultchat.app.domain.usecase.MarkChatReadUseCase
import com.vaultchat.app.domain.usecase.ObserveMessagesUseCase
import com.vaultchat.app.domain.usecase.SendMessageUseCase
import com.vaultchat.app.domain.usecase.ToggleMuteChatUseCase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream

class ChatViewModel(
    private val chatId: String,
    private val chatRepository: ChatRepository,
    private val userRepository: UserRepository,
    private val encryptionRepository: EncryptionRepository,
    private val mediaStore: EncryptedMediaStore,
    observeMessagesUseCase: ObserveMessagesUseCase,
    private val sendMessageUseCase: SendMessageUseCase,
    private val markChatReadUseCase: MarkChatReadUseCase,
    private val toggleMuteChatUseCase: ToggleMuteChatUseCase,
    private val deleteChatHistoryUseCase: DeleteChatHistoryUseCase
) : ViewModel() {

    private val inputText = MutableStateFlow("")
    private val isRecordingVoice = MutableStateFlow(false)
    private val recordingElapsedMs = MutableStateFlow(0L)
    private val isAttachmentSheetVisible = MutableStateFlow(false)
    private val sessionInfo = MutableStateFlow<EncryptionSessionInfo?>(null)
    private val isSecuritySheetVisible = MutableStateFlow(false)
    private val inspectedMessage = MutableStateFlow<Message?>(null)
    private val replyingTo = MutableStateFlow<Message?>(null)
    private val fullscreenImageBytes = MutableStateFlow<ByteArray?>(null)
    private val snackbarMessage = MutableStateFlow<String?>(null)

    private var typingStopJob: Job? = null
    private var recordingTimerJob: Job? = null

    private data class ChatOverlays(
        val input: String,
        val recording: Boolean,
        val elapsed: Long,
        val attachmentSheet: Boolean,
        val security: EncryptionSessionInfo?,
        val securityVisible: Boolean,
        val inspected: Message?,
        val replyingTo: Message?,
        val fullscreen: ByteArray?,
        val snackbar: String?
    )

    private val overlays = combine(
        combine(inputText, isRecordingVoice, recordingElapsedMs, isAttachmentSheetVisible, replyingTo) { i, r, e, a, rp ->
            arrayOf<Any?>(i, r, e, a, rp)
        },
        combine(sessionInfo, isSecuritySheetVisible, inspectedMessage, fullscreenImageBytes, snackbarMessage) { s, sv, m, img, sn ->
            arrayOf<Any?>(s, sv, m, img, sn)
        }
    ) { a, b ->
        ChatOverlays(
            input = a[0] as String,
            recording = a[1] as Boolean,
            elapsed = a[2] as Long,
            attachmentSheet = a[3] as Boolean,
            replyingTo = a[4] as Message?,
            security = b[0] as EncryptionSessionInfo?,
            securityVisible = b[1] as Boolean,
            inspected = b[2] as Message?,
            fullscreen = b[3] as ByteArray?,
            snackbar = b[4] as String?
        )
    }

    private val isTransitionSettled = MutableStateFlow(false)

    private val initialChat = chatRepository.getCachedChat(chatId)
    private val initialMessages = chatRepository.getCachedMessages(chatId)

    @Suppress("OPT_IN_USAGE")
    val uiState: StateFlow<ChatUiState> = combine(
        isTransitionSettled,
        overlays
    ) { settled, ov ->
        settled to ov
    }.let { controlFlow ->
        combine(
            controlFlow,
            chatRepository.observeChat(chatId),
            observeMessagesUseCase(chatId)
        ) { (settled, ov), chat, messages ->
            // During the slide transition, freeze to the preloaded snapshot so Room's
            // initial emission never triggers a mid-animation recomposition stall!
            if (!settled) {
                ChatUiState(
                    chat = initialChat,
                    messages = initialMessages,
                    hasLoadedMessages = initialMessages.isNotEmpty(),
                    inputText = ov.input,
                    isRecordingVoice = ov.recording,
                    recordingElapsedMs = ov.elapsed,
                    isAttachmentSheetVisible = ov.attachmentSheet,
                    sessionInfo = ov.security,
                    isSecuritySheetVisible = ov.securityVisible,
                    inspectedMessage = ov.inspected,
                    replyingTo = ov.replyingTo,
                    fullscreenImageBytes = ov.fullscreen,
                    snackbarMessage = ov.snackbar
                )
            } else {
                ChatUiState(
                    chat = chat ?: initialChat,
                    messages = messages,
                    hasLoadedMessages = true,
                    inputText = ov.input,
                    isRecordingVoice = ov.recording,
                    recordingElapsedMs = ov.elapsed,
                    isAttachmentSheetVisible = ov.attachmentSheet,
                    sessionInfo = ov.security,
                    isSecuritySheetVisible = ov.securityVisible,
                    inspectedMessage = ov.inspected,
                    replyingTo = ov.replyingTo,
                    fullscreenImageBytes = ov.fullscreen,
                    snackbarMessage = ov.snackbar
                )
            }
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ChatUiState(
            chat = initialChat,
            messages = initialMessages,
            hasLoadedMessages = initialMessages.isNotEmpty()
        )
    )

    private var didPostTransitionWork = false

    fun onEnterTransitionFinished() {
        if (didPostTransitionWork) return
        didPostTransitionWork = true
        isTransitionSettled.value = true
        viewModelScope.launch(Dispatchers.IO) {
            chatRepository.ensureInitialized()
            chatRepository.purgeExpiredMessagesAndRooms()
            markChatReadUseCase(chatId)
            chatRepository.syncPendingFiles(chatId)
        }
    }

    init {
        // Fallback if shown without an animated slide (e.g., direct notification open)
        viewModelScope.launch {
            delay(450L)
            onEnterTransitionFinished()
        }
    }

    fun onInputChanged(value: String) {
        inputText.value = value
        typingStopJob?.cancel()
        viewModelScope.launch {
            chatRepository.sendTypingIndicator(chatId, value.isNotBlank())
        }
        if (value.isNotBlank()) {
            typingStopJob = viewModelScope.launch {
                delay(2_000)
                chatRepository.sendTypingIndicator(chatId, false)
            }
        }
    }

    fun onReplyToMessage(message: Message) {
        if (message.isDeleted || message.isSystemMessage || message.type == com.vaultchat.app.domain.model.MessageType.SYSTEM) {
            return
        }
        replyingTo.value = message
    }

    fun onCancelReply() {
        replyingTo.value = null
    }

    fun onSendText() {
        val rawText = inputText.value.trim()
        if (rawText.isEmpty()) return
        val replyTarget = replyingTo.value
        val peerName = uiState.value.chat?.peerUser?.shownName.orEmpty()
        val payloadText = if (replyTarget != null && !replyTarget.isDeleted) {
            val quote = com.vaultchat.app.domain.model.ReplyCodec.buildQuote(replyTarget, peerName)
            com.vaultchat.app.domain.model.ReplyCodec.encode(quote, rawText)
        } else {
            rawText
        }
        inputText.value = ""
        replyingTo.value = null
        viewModelScope.launch {
            chatRepository.sendTypingIndicator(chatId, false)
            runCatching {
                sendMessageUseCase.sendText(chatId, payloadText)
            }.onSuccess { msg ->
                if (msg.status == MessageStatus.FAILED) {
                    snackbarMessage.value = chatRepository.getLastConnectionError(chatId)
                        ?: "User offline. Tap to resend."
                }
            }.onFailure {
                snackbarMessage.value = it.message ?: "User offline. Unable to send."
            }
        }
    }

    fun onSendImage(imageBytes: ByteArray, mimeType: String = "image/jpeg", caption: String = "") {
        isAttachmentSheetVisible.value = false
        viewModelScope.launch {
            runCatching {
                sendMessageUseCase.sendImage(chatId, imageBytes, mimeType, caption)
            }.onSuccess { msg ->
                if (msg.status == MessageStatus.FAILED) {
                    snackbarMessage.value = "User offline. Tap to resend."
                }
            }.onFailure {
                snackbarMessage.value = "User offline. Unable to send image."
            }
        }
    }

    fun onSendImages(images: List<Pair<ByteArray, String>>) {
        if (images.isEmpty()) return
        isAttachmentSheetVisible.value = false
        val batch = images.take(MAX_CAMERA_MULTI_SELECT)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                chatRepository.sendImagesBatch(chatId, batch)
            }.onFailure {
                snackbarMessage.value = it.message ?: "Unable to send photos."
            }
        }
    }

    fun onSendVideo(
        inputStreamProvider: () -> InputStream?,
        fileName: String,
        mimeType: String = "video/mp4",
        durationMs: Long = 0L,
        caption: String = ""
    ) {
        isAttachmentSheetVisible.value = false
        viewModelScope.launch {
            runCatching {
                sendMessageUseCase.sendVideo(chatId, inputStreamProvider, fileName, mimeType, durationMs, caption)
            }.onSuccess { msg ->
                if (msg.status == MessageStatus.FAILED) {
                    snackbarMessage.value = "User offline. Tap to resend."
                }
            }.onFailure {
                snackbarMessage.value = "User offline. Unable to send video."
            }
        }
    }

    fun onSendFile(
        inputStreamProvider: () -> InputStream?,
        fileName: String,
        mimeType: String = "application/octet-stream",
        caption: String = ""
    ) {
        isAttachmentSheetVisible.value = false
        viewModelScope.launch {
            runCatching {
                sendMessageUseCase.sendFile(chatId, inputStreamProvider, fileName, mimeType, caption)
            }.onSuccess { msg ->
                if (msg.status == MessageStatus.FAILED) {
                    snackbarMessage.value = "User offline. Tap to resend."
                }
            }.onFailure {
                snackbarMessage.value = "User offline. Unable to send file."
            }
        }
    }

    fun onResendMessage(message: Message) {
        viewModelScope.launch {
            runCatching {
                chatRepository.resendMessage(message.id)
            }.onSuccess { updated ->
                if (updated == null || updated.status == MessageStatus.FAILED) {
                    snackbarMessage.value = chatRepository.getLastConnectionError(chatId)
                        ?: "User offline. Try again when online."
                } else {
                    snackbarMessage.value = "Message sent"
                }
            }.onFailure {
                snackbarMessage.value = it.message ?: "User offline. Try again when online."
            }
        }
    }

    fun isPeerBlocked(): Boolean {
        val peer = uiState.value.chat?.peerUser ?: return false
        return chatRepository.isUserBlocked(peer.id)
    }

    fun onToggleBlockPeer() {
        val peer = uiState.value.chat?.peerUser ?: return
        viewModelScope.launch {
            if (chatRepository.isUserBlocked(peer.id)) {
                chatRepository.unblockUser(peer.id)
                snackbarMessage.value = "Unblocked ${peer.shownName}"
            } else {
                chatRepository.blockUser(
                    userId = peer.id,
                    hashId = peer.hashId,
                    savedName = peer.shownName,
                    username = peer.username
                )
                snackbarMessage.value = "Blocked ${peer.shownName}"
            }
        }
    }

    fun onSyncPendingFiles() {
        viewModelScope.launch {
            runCatching {
                chatRepository.syncPendingFiles(chatId)
                snackbarMessage.value = "Syncing pending P2P files..."
            }.onFailure {
                snackbarMessage.value = "Sync failed: ${it.message}"
            }
        }
    }

    fun onReceiveOrResumeFile(transferId: String) {
        viewModelScope.launch {
            runCatching {
                chatRepository.requestFileTransfer(chatId, transferId)
                snackbarMessage.value = "Connecting directly via WebRTC P2P..."
            }.onFailure {
                snackbarMessage.value = "Transfer request failed: ${it.message}"
            }
        }
    }

    fun onDeleteLocalFile(message: Message) {
        viewModelScope.launch {
            runCatching {
                chatRepository.deleteLocalFileOnly(message.id)
                snackbarMessage.value = "Local encrypted copy deleted"
            }.onFailure {
                snackbarMessage.value = "Delete failed: ${it.message}"
            }
        }
    }

    fun onDeleteMessageForMe(message: Message) {
        viewModelScope.launch {
            runCatching {
                chatRepository.deleteMessageForMe(message.id)
            }.onFailure {
                snackbarMessage.value = "Delete failed: ${it.message}"
            }
        }
    }

    fun onDeleteMessageForEveryone(message: Message) {
        viewModelScope.launch {
            runCatching {
                chatRepository.deleteMessageForEveryone(message.id)
            }.onFailure {
                snackbarMessage.value = "Delete for everyone failed: ${it.message}"
            }
        }
    }

    fun onDeleteMessagesForMe(messages: List<Message>) {
        if (messages.isEmpty()) return
        val ids = messages.map { it.id }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                chatRepository.deleteMessagesForMe(ids)
            }.onFailure {
                snackbarMessage.value = "Delete failed: ${it.message}"
            }
        }
    }

    val availableChats: StateFlow<List<com.vaultchat.app.domain.model.Chat>> =
        chatRepository.observeChats().stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList()
        )

    fun onForwardMessages(targetChatId: String, cacheDir: File, messages: List<Message>) {
        if (messages.isEmpty()) return
        viewModelScope.launch {
            var forwarded = 0
            var failed = 0
            for (msg in messages) {
                if (msg.isDeleted || msg.isSystemMessage) continue
                val ok = runCatching {
                    when (msg.type) {
                        com.vaultchat.app.domain.model.MessageType.TEXT -> {
                            val cleanText = com.vaultchat.app.domain.model.ReplyCodec.stripHeader(msg.content)
                            if (cleanText.isBlank()) false
                            else {
                                sendMessageUseCase.sendText(targetChatId, cleanText)
                                true
                            }
                        }
                        com.vaultchat.app.domain.model.MessageType.IMAGE -> {
                            val path = msg.mediaPath ?: return@runCatching false
                            val bytes = withContext(Dispatchers.IO) { mediaStore.readDecryptedMedia(path) }
                                ?: return@runCatching false
                            sendMessageUseCase.sendImage(
                                chatId = targetChatId,
                                imageBytes = bytes,
                                mimeType = msg.mediaMimeType ?: "image/jpeg",
                                caption = ""
                            )
                            true
                        }
                        com.vaultchat.app.domain.model.MessageType.VIDEO -> {
                            val path = msg.mediaPath ?: return@runCatching false
                            val tempFile = exportDecryptedToTempFile(cacheDir, path, msg.originalFileName)
                                ?: return@runCatching false
                            try {
                                sendMessageUseCase.sendVideo(
                                    chatId = targetChatId,
                                    inputStreamProvider = { tempFile.inputStream() },
                                    fileName = msg.originalFileName?.ifBlank { null } ?: "video.mp4",
                                    mimeType = msg.mediaMimeType ?: "video/mp4",
                                    durationMs = msg.mediaDurationMs,
                                    caption = ""
                                )
                                true
                            } finally {
                                runCatching { tempFile.delete() }
                            }
                        }
                        com.vaultchat.app.domain.model.MessageType.FILE -> {
                            val path = msg.mediaPath ?: return@runCatching false
                            val tempFile = exportDecryptedToTempFile(cacheDir, path, msg.originalFileName)
                                ?: return@runCatching false
                            try {
                                sendMessageUseCase.sendFile(
                                    chatId = targetChatId,
                                    inputStreamProvider = { tempFile.inputStream() },
                                    fileName = msg.originalFileName?.ifBlank { null } ?: "file",
                                    mimeType = msg.mediaMimeType ?: "application/octet-stream",
                                    caption = ""
                                )
                                true
                            } finally {
                                runCatching { tempFile.delete() }
                            }
                        }
                        com.vaultchat.app.domain.model.MessageType.VOICE_NOTE -> {
                            val path = msg.mediaPath ?: return@runCatching false
                            val bytes = withContext(Dispatchers.IO) { mediaStore.readDecryptedMedia(path) }
                                ?: return@runCatching false
                            sendMessageUseCase.sendVoiceNote(
                                chatId = targetChatId,
                                audioBytes = bytes,
                                durationMs = msg.mediaDurationMs,
                                waveformSamples = msg.waveformSamples
                            )
                            true
                        }
                        com.vaultchat.app.domain.model.MessageType.SYSTEM -> false
                    }
                }.getOrDefault(false)
                if (ok) forwarded++ else failed++
            }
            snackbarMessage.value = when {
                forwarded > 0 && failed == 0 -> if (forwarded == 1) "Forwarded" else "Forwarded $forwarded items"
                forwarded > 0 -> "Forwarded $forwarded item(s), $failed unavailable"
                else -> "Unable to forward selected item(s)"
            }
        }
    }

    fun onDeleteMessagesForEveryone(messages: List<Message>) {
        if (messages.isEmpty()) return
        val ids = messages.map { it.id }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                chatRepository.deleteMessagesForEveryone(ids)
            }.onFailure {
                snackbarMessage.value = "Delete for everyone failed: ${it.message}"
            }
        }
    }

    fun onRequestResendFile(transferId: String) {
        viewModelScope.launch {
            runCatching {
                chatRepository.requestResendFile(chatId, transferId)
                snackbarMessage.value = "Asked sender to re-send cached file"
            }.onFailure {
                snackbarMessage.value = "Resend request failed: ${it.message}"
            }
        }
    }

    suspend fun exportDecryptedToTempFile(cacheDir: File, mediaFileName: String, displayName: String?): File? =
        withContext(Dispatchers.IO) {
            val capturesDir = File(cacheDir, "captures").apply { mkdirs() }
            val ext = mediaFileName.removeSuffix(".enc").substringAfterLast('.', "bin")
            val safeBase = (displayName ?: "vaultchat_file")
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")
                .take(48)
            val targetName = if (safeBase.contains('.')) safeBase else "$safeBase.$ext"
            val target = File(capturesDir, targetName)
            if (mediaStore.writeDecryptedToFile(mediaFileName, target)) target else null
        }

    fun onStartVoiceRecording() {
        isRecordingVoice.value = true
        recordingElapsedMs.value = 0L
        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (isRecordingVoice.value) {
                delay(100)
                recordingElapsedMs.value += 100L
            }
        }
    }

    fun onCancelVoiceRecording() {
        isRecordingVoice.value = false
        recordingTimerJob?.cancel()
        recordingElapsedMs.value = 0L
    }

    fun onSendVoiceNote(audioBytes: ByteArray, durationMs: Long, waveformSamples: List<Float>) {
        isRecordingVoice.value = false
        recordingTimerJob?.cancel()
        recordingElapsedMs.value = 0L
        viewModelScope.launch {
            runCatching {
                sendMessageUseCase.sendVoiceNote(
                    chatId = chatId,
                    audioBytes = audioBytes,
                    durationMs = durationMs,
                    waveformSamples = waveformSamples
                )
            }.onSuccess { msg ->
                if (msg.status == MessageStatus.FAILED) {
                    snackbarMessage.value = "User offline. Tap to resend."
                }
            }.onFailure {
                snackbarMessage.value = "User offline. Unable to send voice note."
            }
        }
    }

    fun onShowAttachmentSheet(visible: Boolean) {
        isAttachmentSheetVisible.value = visible
    }

    fun onOpenSecuritySheet() {
        val currentChat = uiState.value.chat ?: return
        viewModelScope.launch {
            sessionInfo.value = encryptionRepository.getSessionInfo(
                chatId = chatId,
                peerUserId = currentChat.peerUser.id,
                peerName = currentChat.peerUser.displayName
            )
            isSecuritySheetVisible.value = true
        }
    }

    fun onDismissSecuritySheet() {
        isSecuritySheetVisible.value = false
    }

    fun onToggleVerified(verified: Boolean) {
        val peerId = uiState.value.chat?.peerUser?.id ?: return
        viewModelScope.launch {
            userRepository.setUserVerified(peerId, verified)
            sessionInfo.value = sessionInfo.value?.copy(isVerified = verified)
            snackbarMessage.value = if (verified) {
                "Safety number marked as verified"
            } else {
                "Safety number marked as unverified"
            }
        }
    }

    fun onInspectMessage(message: Message?) {
        inspectedMessage.value = message
    }

    fun onToggleMute() {
        val currentChat = uiState.value.chat ?: return
        viewModelScope.launch {
            val next = !currentChat.isMuted
            toggleMuteChatUseCase(chatId, next)
            snackbarMessage.value = if (next) {
                "Notifications muted"
            } else {
                "Notifications & vibration unmuted"
            }
        }
    }

    fun getInviteLink(): String? = chatRepository.getInviteLinkForChat(chatId)
    fun getInviteRoom() = chatRepository.getInviteRoom(chatId)

    fun onToggleMemberCanSend(memberSenderId: String, canSend: Boolean) {
        viewModelScope.launch {
            chatRepository.setGroupMemberCanSend(chatId, memberSenderId, canSend)
        }
    }

    fun onRemoveGroupMember(memberSenderId: String) {
        viewModelScope.launch {
            chatRepository.removeGroupMember(chatId, memberSenderId)
        }
    }

    fun onTerminateRoom(onDone: () -> Unit) {
        viewModelScope.launch {
            chatRepository.terminateRoom(chatId)
            onDone()
        }
    }

    fun onSetPrivateMessageExpiry(durationMs: Long) {
        viewModelScope.launch {
            chatRepository.setPrivateMessageExpiry(chatId, durationMs)
        }
    }

    fun onPurgeExpired() {
        viewModelScope.launch {
            chatRepository.purgeExpiredMessagesAndRooms()
        }
    }

    fun onClearChat() {
        viewModelScope.launch {
            deleteChatHistoryUseCase(chatId)
            snackbarMessage.value = "Chat history cleared"
        }
    }

    fun onOpenFullscreenImage(mediaFileName: String) {
        viewModelScope.launch {
            fullscreenImageBytes.value = mediaStore.readDecryptedMedia(mediaFileName)
        }
    }

    fun onCloseFullscreenImage() {
        fullscreenImageBytes.value = null
    }

    // Dedicated high-quality cache (up to 1080px ARGB_8888) for single-photo chat bubbles only;
    // grouped album tiles stay on the lightweight 280px RGB_565 thumbnail cache.
    private val singlePhotoCache = object : android.util.LruCache<String, android.graphics.Bitmap>(16 * 1024 * 1024) {
        override fun sizeOf(key: String, value: android.graphics.Bitmap): Int =
            if (value.isRecycled) 0 else value.byteCount
    }

    fun getCachedThumbnail(fileName: String?): android.graphics.Bitmap? {
        if (fileName == null) return null
        return chatRepository.getCachedThumbnail(fileName)
    }

    fun getCachedSinglePhoto(fileName: String?): android.graphics.Bitmap? {
        if (fileName == null) return null
        return singlePhotoCache.get(fileName)?.takeUnless { it.isRecycled }
    }

    suspend fun loadOrDecodeSinglePhoto(fileName: String?): android.graphics.Bitmap? {
        if (fileName == null) return null
        getCachedSinglePhoto(fileName)?.let { return it }
        while (!isTransitionSettled.value) delay(25L)
        return withContext(Dispatchers.IO) {
            getCachedSinglePhoto(fileName)?.let { return@withContext it }
            val bytes = chatRepository.getCachedMediaBytes(fileName)
                ?: mediaStore.readDecryptedMedia(fileName)
                ?: return@withContext null
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            var sample = 1
            while (bounds.outWidth / sample > 1080 || bounds.outHeight / sample > 1080) {
                sample *= 2
            }
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.also {
                singlePhotoCache.put(fileName, it)
            }
        }
    }

    suspend fun loadOrDecodeThumbnail(fileName: String?): android.graphics.Bitmap? {
        if (fileName == null) return null
        chatRepository.getCachedThumbnail(fileName)?.let { return it }
        // Don't compete with the 280ms slide animation for CPU/GPU/IO
        while (!isTransitionSettled.value) delay(25L)
        return withContext(Dispatchers.IO) {
            chatRepository.getCachedThumbnail(fileName)?.let { return@withContext it }
            val bytes = chatRepository.getCachedMediaBytes(fileName)
                ?: mediaStore.readDecryptedMedia(fileName)
                ?: return@withContext null
            val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / sample > 280 || bounds.outHeight / sample > 280) {
                sample *= 2
            }
            val opts = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.also {
                chatRepository.cacheThumbnail(fileName, it)
            }
        }
    }

    suspend fun loadOrExtractVideoThumbnail(cacheDir: File, fileName: String?): android.graphics.Bitmap? {
        if (fileName == null) return null
        chatRepository.getCachedThumbnail(fileName)?.let { return it }
        while (!isTransitionSettled.value) delay(25L)
        return withContext(Dispatchers.IO) {
            chatRepository.getCachedThumbnail(fileName)?.let { return@withContext it }
            val tempDir = File(cacheDir, "video_thumbs").apply { mkdirs() }
            val ext = fileName.removeSuffix(".enc").substringAfterLast('.', "mp4")
            val tempFile = File(tempDir, "thumb_${fileName.hashCode()}.$ext")
            val retriever = android.media.MediaMetadataRetriever()
            try {
                if (!mediaStore.writeDecryptedToFile(fileName, tempFile)) return@withContext null
                retriever.setDataSource(tempFile.absolutePath)
                val raw = retriever.getFrameAtTime(500_000L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0L)
                    ?: return@withContext null
                val maxDim = 320
                val scaled = if (raw.width > maxDim || raw.height > maxDim) {
                    val ratio = minOf(maxDim.toFloat() / raw.width, maxDim.toFloat() / raw.height)
                    android.graphics.Bitmap.createScaledBitmap(
                        raw,
                        (raw.width * ratio).toInt().coerceAtLeast(1),
                        (raw.height * ratio).toInt().coerceAtLeast(1),
                        true
                    ).also { if (it !== raw) raw.recycle() }
                } else {
                    raw
                }
                chatRepository.cacheThumbnail(fileName, scaled)
                scaled
            } catch (_: Throwable) {
                null
            } finally {
                runCatching { retriever.release() }
                runCatching { tempFile.delete() }
            }
        }
    }

    suspend fun awaitTransitionSettled() {
        while (!isTransitionSettled.value) delay(25L)
    }

    fun loadDecryptedMedia(fileName: String?): ByteArray? {
        if (fileName == null) return null
        return chatRepository.getCachedMediaBytes(fileName) ?: mediaStore.readDecryptedMedia(fileName)
    }

    fun onMarkReadIfVisible() {
        viewModelScope.launch {
            markChatReadUseCase(chatId)
        }
    }

    fun onSnackbarDismissed() {
        snackbarMessage.value = null
    }

    override fun onCleared() {
        typingStopJob?.cancel()
        recordingTimerJob?.cancel()
        super.onCleared()
    }
}
