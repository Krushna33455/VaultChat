package com.vaultchat.app.ui.chat

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.outlined.AttachFile
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.SentimentSatisfied
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.ui.text.style.TextOverflow
import com.vaultchat.app.domain.model.ReplyQuote
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.FloatingActionButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import com.vaultchat.app.ui.theme.VaultDangerRed

private val EMOJI_CATEGORIES: List<Pair<String, List<String>>> = listOf(
    "😀" to listOf(
        "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂",
        "🙂", "🙃", "😉", "😊", "😇", "🥰", "😍", "🤩",
        "😘", "😗", "😚", "😋", "😛", "😜", "🤪", "😝",
        "🤑", "🤗", "🤭", "🤫", "🤔", "🤐", "🤨", "😐",
        "😑", "😶", "😏", "😒", "🙄", "😬", "😌", "😔",
        "😪", "🤤", "😴", "😷", "🤒", "🤕", "🤢", "🤮",
        "🤧", "🥵", "🥶", "😵", "🤯", "🤠", "🥳", "😎",
        "🤓", "🧐", "😕", "😟", "🙁", "😮", "😯", "😲",
        "😳", "🥺", "😦", "😧", "😨", "😰", "😥", "😢",
        "😭", "😱", "😖", "😣", "😞", "😓", "😩", "😫"
    ),
    "👍" to listOf(
        "👍", "👎", "👌", "🤌", "🤏", "✌️", "🤞", "🤟",
        "🤘", "🤙", "👈", "👉", "👆", "👇", "☝️", "✋",
        "🤚", "🖐️", "🖖", "👋", "🤝", "🙏", "✍️", "💪",
        "👏", "🙌", "👐", "🤲", "👊", "✊", "🤛", "🤜"
    ),
    "❤️" to listOf(
        "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍",
        "🤎", "💔", "❤️‍🔥", "💕", "💞", "💓", "💗", "💖",
        "💘", "💝", "💟", "❣️", "💯", "✨", "🔥", "⭐"
    ),
    "🎉" to listOf(
        "🎉", "🎊", "🎁", "🎈", "🎂", "🎵", "🎶", "🎧",
        "📷", "🎥", "📱", "💻", "🔒", "🔑", "🛡️", "📎",
        "📝", "💡", "⚡", "🚀", "🌍", "☀️", "🌙", "☕"
    ),
    "🐶" to listOf(
        "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼",
        "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵", "🙈",
        "🙉", "🙊", "🐔", "🐧", "🐦", "🦅", "🦉", "🦋"
    )
)

@Composable
fun ChatInputBar(
    inputText: String,
    isRecording: Boolean,
    recordingElapsedMs: Long,
    replyQuote: ReplyQuote? = null,
    onCancelReply: () -> Unit = {},
    onInputChange: (String) -> Unit,
    onSendText: () -> Unit,
    onAttachClick: () -> Unit,
    onCameraClick: () -> Unit,
    onStartRecording: () -> Unit,
    onCancelRecording: () -> Unit,
    onFinishAndSendRecording: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = VaultChatThemeTokens.colors
    val keyboardController = LocalSoftwareKeyboardController.current
    val inputFocusRequester = remember { FocusRequester() }
    val hasText = inputText.isNotBlank()
    var showEmojiPicker by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableIntStateOf(0) }

    // Auto-focus message box & open keyboard whenever user quotes/replies to a message
    LaunchedEffect(replyQuote?.messageId) {
        if (replyQuote != null && !isRecording) {
            showEmojiPicker = false
            runCatching { inputFocusRequester.requestFocus() }
            keyboardController?.show()
        }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .imePadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            Surface(
                shape = RoundedCornerShape(if (replyQuote != null && !isRecording) 20.dp else 26.dp),
                color = colors.receivedBubble,
                shadowElevation = 1.dp,
                modifier = Modifier.weight(1f)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    // WhatsApp-style quoted reply card tucked INSIDE the same rounded input pill
                    AnimatedVisibility(visible = replyQuote != null && !isRecording) {
                        replyQuote?.let { quote ->
                            val accent = if (quote.isSelf) colors.accentGreen else Color(0xFF9C8CFF)
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 7.dp, end = 7.dp, top = 7.dp, bottom = 2.dp)
                                    .clip(RoundedCornerShape(13.dp))
                                    .background(Color.Black.copy(alpha = 0.22f))
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(IntrinsicSize.Min)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .width(4.dp)
                                            .fillMaxHeight()
                                            .background(accent)
                                    )
                                    Column(
                                        modifier = Modifier
                                            .weight(1f)
                                            .padding(start = 10.dp, top = 7.dp, bottom = 7.dp, end = 34.dp)
                                    ) {
                                        Text(
                                            text = quote.authorName,
                                            fontSize = 13.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            color = accent,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(modifier = Modifier.height(1.dp))
                                        Text(
                                            text = quote.snippet.ifBlank { "Message" },
                                            fontSize = 12.5.sp,
                                            lineHeight = 16.sp,
                                            color = colors.textSecondary,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                IconButton(
                                    onClick = onCancelReply,
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(2.dp)
                                        .size(28.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "Cancel reply",
                                        tint = colors.textSecondary,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }

                    if (isRecording) {
                    val pulse = rememberInfiniteTransition(label = "rec_pulse")
                    val dotAlpha by pulse.animateFloat(
                        initialValue = 0.25f, targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(500), RepeatMode.Reverse),
                        label = "rec_alpha"
                    )
                    val sec = (recordingElapsedMs / 1000L).toInt()
                    val timerText = "%d:%02d".format(sec / 60, sec % 60)

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .alpha(dotAlpha)
                                    .clip(CircleShape)
                                    .background(VaultDangerRed)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Recording $timerText",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.textPrimary
                            )
                        }
                        IconButton(onClick = onCancelRecording) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Cancel recording",
                                tint = VaultDangerRed
                            )
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                showEmojiPicker = !showEmojiPicker
                                if (showEmojiPicker) {
                                    keyboardController?.hide()
                                } else {
                                    keyboardController?.show()
                                }
                            },
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = if (showEmojiPicker) {
                                    Icons.Outlined.Keyboard
                                } else {
                                    Icons.Outlined.SentimentSatisfied
                                },
                                contentDescription = "Emoji",
                                tint = colors.textSecondary
                            )
                        }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.CenterStart
                        ) {
                            if (inputText.isEmpty()) {
                                Text(
                                    text = "Message",
                                    fontSize = 16.sp,
                                    color = colors.textSecondary
                                )
                            }
                            BasicTextField(
                                value = inputText,
                                onValueChange = onInputChange,
                                textStyle = TextStyle(
                                    fontSize = 16.sp,
                                    color = colors.textPrimary
                                ),
                                maxLines = 5,
                                cursorBrush = SolidColor(colors.accentGreen),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .focusRequester(inputFocusRequester)
                                    .onFocusChanged { if (it.isFocused) showEmojiPicker = false }
                            )
                        }

                        IconButton(
                            onClick = onAttachClick,
                            modifier = Modifier.size(38.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AttachFile,
                                contentDescription = "Attach media",
                                tint = colors.textSecondary
                            )
                        }
                            if (!hasText) {
                                IconButton(
                                    onClick = onCameraClick,
                                    modifier = Modifier.size(38.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.CameraAlt,
                                        contentDescription = "Open camera",
                                        tint = colors.textSecondary
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.width(6.dp))

            // WhatsApp-style solid green circular Mic / Send button next to the pill
            FloatingActionButton(
                onClick = {
                    when {
                        isRecording -> onFinishAndSendRecording()
                        hasText -> {
                            showEmojiPicker = false
                            onSendText()
                        }
                        else -> onStartRecording()
                    }
                },
                shape = CircleShape,
                containerColor = colors.accentGreen,
                contentColor = Color(0xFF0B141A),
                elevation = FloatingActionButtonDefaults.elevation(defaultElevation = 1.dp),
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    imageVector = if (hasText || isRecording) Icons.AutoMirrored.Rounded.Send else Icons.Rounded.Mic,
                    contentDescription = when {
                        isRecording -> "Send voice note"
                        hasText -> "Send encrypted message"
                        else -> "Record voice note"
                    }
                )
            }
        }

        // Built-in WhatsApp-style Emoji Picker panel
        AnimatedVisibility(visible = showEmojiPicker && !isRecording) {
            Surface(
                color = colors.receivedBubble,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(250.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            EMOJI_CATEGORIES.forEachIndexed { index, (tabEmoji, _) ->
                                val selected = index == selectedCategory
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) colors.chipActive else Color.Transparent)
                                        .clickable { selectedCategory = index }
                                        .padding(horizontal = 10.dp, vertical = 6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(text = tabEmoji, fontSize = 18.sp)
                                }
                            }
                        }
                        IconButton(
                            onClick = {
                                if (inputText.isNotEmpty()) {
                                    val codePointCount = inputText.codePointCount(0, inputText.length)
                                    val cut = inputText.offsetByCodePoints(0, codePointCount - 1)
                                    onInputChange(inputText.substring(0, cut))
                                }
                            },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Backspace,
                                contentDescription = "Backspace",
                                tint = colors.textSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }

                    val emojis = EMOJI_CATEGORIES[selectedCategory].second
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(8),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        items(emojis) { emoji ->
                            Text(
                                text = emoji,
                                fontSize = 24.sp,
                                textAlign = TextAlign.Center,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { onInputChange(inputText + emoji) }
                                    .padding(vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
