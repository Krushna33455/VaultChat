package com.vaultchat.app.ui.chat

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.PressInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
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
import androidx.compose.material.icons.outlined.Schedule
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.vaultchat.app.ui.theme.VaultChatThemeTokens
import com.vaultchat.app.ui.theme.VaultDangerRed

private const val EMOJI_PREFS_NAME = "vaultchat_emoji_prefs"
private const val KEY_RECENT_EMOJIS = "recent_emojis"
private const val EMOJI_DELIMITER = "|"
private const val MAX_RECENT_EMOJIS = 21

private fun loadRecentEmojis(context: Context): List<String> {
    val raw = context.getSharedPreferences(EMOJI_PREFS_NAME, Context.MODE_PRIVATE)
        .getString(KEY_RECENT_EMOJIS, null)
        .orEmpty()
    if (raw.isBlank()) return emptyList()
    return raw.split(EMOJI_DELIMITER)
        .filter { it.isNotBlank() }
        .distinct()
        .take(MAX_RECENT_EMOJIS)
}

private fun saveRecentEmojis(context: Context, emojis: List<String>) {
    val encoded = emojis.distinct().take(MAX_RECENT_EMOJIS).joinToString(EMOJI_DELIMITER)
    context.getSharedPreferences(EMOJI_PREFS_NAME, Context.MODE_PRIVATE)
        .edit()
        .putString(KEY_RECENT_EMOJIS, encoded)
        .apply()
}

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
    val context = LocalContext.current
    val density = LocalDensity.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val inputFocusRequester = remember { FocusRequester() }
    val inputInteractionSource = remember { MutableInteractionSource() }
    val hasText = inputText.isNotBlank()
    var showEmojiPicker by remember { mutableStateOf(false) }
    var selectedCategory by remember { mutableIntStateOf(0) } // 0 = Recent + All
    var recentEmojis by remember { mutableStateOf(loadRecentEmojis(context)) }
    val allEmojis = remember { EMOJI_CATEGORIES.flatMap { it.second }.distinct() }

    // Manage cursor/selection explicitly so inserting/deleting emojis always advances the caret
    var fieldValue by remember {
        mutableStateOf(TextFieldValue(text = inputText, selection = TextRange(inputText.length)))
    }
    if (fieldValue.text != inputText) {
        fieldValue = TextFieldValue(text = inputText, selection = TextRange(inputText.length))
    }

    // Close emoji panel immediately if user taps inside an already-focused message box
    LaunchedEffect(inputInteractionSource) {
        inputInteractionSource.interactions.collect { interaction ->
            if (interaction is PressInteraction.Press && showEmojiPicker) {
                showEmojiPicker = false
            }
        }
    }

    // Also close emoji panel if the system keyboard opens via any external transition
    val isImeOpen = WindowInsets.ime.getBottom(density) > 0
    var wasImeOpen by remember { mutableStateOf(isImeOpen) }
    LaunchedEffect(isImeOpen) {
        if (isImeOpen && !wasImeOpen && showEmojiPicker) {
            showEmojiPicker = false
        }
        wasImeOpen = isImeOpen
    }

    fun onEmojiTapped(emoji: String) {
        val current = fieldValue
        val start = current.selection.min.coerceIn(0, current.text.length)
        val end = current.selection.max.coerceIn(0, current.text.length)
        val updatedText = current.text.replaceRange(start, end, emoji)
        val newCursor = start + emoji.length
        fieldValue = TextFieldValue(text = updatedText, selection = TextRange(newCursor))
        onInputChange(updatedText)
        val updated = (listOf(emoji) + recentEmojis.filterNot { it == emoji }).take(MAX_RECENT_EMOJIS)
        if (updated != recentEmojis) {
            recentEmojis = updated
            saveRecentEmojis(context, updated)
        }
    }

    fun onEmojiBackspace() {
        val current = fieldValue
        if (current.text.isEmpty()) return
        val start = current.selection.min.coerceIn(0, current.text.length)
        val end = current.selection.max.coerceIn(0, current.text.length)
        if (start != end) {
            val updatedText = current.text.removeRange(start, end)
            fieldValue = TextFieldValue(text = updatedText, selection = TextRange(start))
            onInputChange(updatedText)
        } else if (start > 0) {
            val before = current.text.substring(0, start)
            val codePointCount = before.codePointCount(0, before.length)
            val cut = before.offsetByCodePoints(0, (codePointCount - 1).coerceAtLeast(0))
            val updatedText = current.text.removeRange(cut, start)
            fieldValue = TextFieldValue(text = updatedText, selection = TextRange(cut))
            onInputChange(updatedText)
        }
    }

    // Intercept Back while emoji panel is open instead of leaving the chat screen
    BackHandler(enabled = showEmojiPicker && !isRecording) {
        showEmojiPicker = false
    }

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
                                value = fieldValue,
                                onValueChange = { next ->
                                    fieldValue = next
                                    if (next.text != inputText) {
                                        onInputChange(next.text)
                                    }
                                },
                                interactionSource = inputInteractionSource,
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
                    .height(290.dp)
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            val recentTabSelected = selectedCategory == 0
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (recentTabSelected) colors.chipActive else Color.Transparent)
                                    .clickable { selectedCategory = 0 }
                                    .padding(horizontal = 9.dp, vertical = 7.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Schedule,
                                    contentDescription = "Recent and all emojis",
                                    tint = if (recentTabSelected) colors.accentGreen else colors.textSecondary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            EMOJI_CATEGORIES.forEachIndexed { index, (tabEmoji, _) ->
                                val tabIndex = index + 1
                                val selected = tabIndex == selectedCategory
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (selected) colors.chipActive else Color.Transparent)
                                        .clickable { selectedCategory = tabIndex }
                                        .padding(horizontal = 9.dp, vertical = 6.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(text = tabEmoji, fontSize = 19.sp)
                                }
                            }
                        }
                        IconButton(
                            onClick = ::onEmojiBackspace,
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

                    LazyVerticalGrid(
                        columns = GridCells.Fixed(7),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        if (selectedCategory == 0) {
                            if (recentEmojis.isNotEmpty()) {
                                item(
                                    key = "header_recent",
                                    span = { GridItemSpan(maxLineSpan) }
                                ) {
                                    Text(
                                        text = "Recently used",
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.textSecondary,
                                        modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 4.dp)
                                    )
                                }
                                items(recentEmojis, key = { "rec_$it" }) { emoji ->
                                    Text(
                                        text = emoji,
                                        fontSize = 26.sp,
                                        textAlign = TextAlign.Center,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .clickable { onEmojiTapped(emoji) }
                                            .padding(vertical = 7.dp)
                                    )
                                }
                            }
                            item(
                                key = "header_all",
                                span = { GridItemSpan(maxLineSpan) }
                            ) {
                                Text(
                                    text = "All emojis",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = colors.textSecondary,
                                    modifier = Modifier.padding(
                                        start = 8.dp,
                                        top = if (recentEmojis.isNotEmpty()) 10.dp else 4.dp,
                                        bottom = 4.dp
                                    )
                                )
                            }
                            items(allEmojis, key = { "all_$it" }) { emoji ->
                                Text(
                                    text = emoji,
                                    fontSize = 26.sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onEmojiTapped(emoji) }
                                        .padding(vertical = 7.dp)
                                )
                            }
                        } else {
                            val emojis = EMOJI_CATEGORIES[selectedCategory - 1].second
                            items(emojis, key = { "cat_${selectedCategory}_$it" }) { emoji ->
                                Text(
                                    text = emoji,
                                    fontSize = 26.sp,
                                    textAlign = TextAlign.Center,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(8.dp))
                                        .clickable { onEmojiTapped(emoji) }
                                        .padding(vertical = 7.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
