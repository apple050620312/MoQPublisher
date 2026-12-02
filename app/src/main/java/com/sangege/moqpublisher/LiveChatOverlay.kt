package com.sangege.moqpublisher

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal class ChatOverlayState {
    var twitchStatus by mutableStateOf<ChatStatus?>(null)
    var streamerBotStatus by mutableStateOf<ChatStatus?>(null)
    var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        private set

    fun receive(message: ChatMessage) {
        messages = messages.appendChat(message)
    }
}

@Composable
internal fun rememberLiveChat(
    preferences: LiveChatPreferences,
    settings: LiveChatSettings,
    foreground: Boolean,
    localNetworkAllowed: Boolean
): ChatOverlayState {
    val chat = remember(settings) { ChatOverlayState() }
    LaunchedEffect(chat, foreground, localNetworkAllowed) {
        if (!foreground) return@LaunchedEffect
        if (settings.twitchEnabled) {
            twitchChannel(settings.twitchChannel)?.let { channel ->
                launch {
                    LiveChatClient.twitch(channel).collect { update ->
                        when (update) {
                            is ChatUpdate.State -> chat.twitchStatus = update.status
                            is ChatUpdate.Received -> chat.receive(update.message)
                        }
                    }
                }
            }
        }
        if (settings.streamerBotEnabled) {
            streamerBotEndpoint(settings.streamerBotAddress)?.let { endpoint ->
                if (!localNetworkAllowed && streamerBotNeedsLocalNetwork(endpoint)) {
                    chat.streamerBotStatus = ChatStatus.LOCAL_PERMISSION_REQUIRED
                } else {
                    launch {
                        LiveChatClient.streamerBot(endpoint, preferences::streamerBotPassword).collect { update ->
                            when (update) {
                                is ChatUpdate.State -> chat.streamerBotStatus = update.status
                                is ChatUpdate.Received -> chat.receive(update.message)
                            }
                        }
                    }
                }
            }
        }
    }
    return chat
}

/** A separate secure window keeps chat text out of Android display capture as well as the camera encoder. */
@Composable
internal fun LiveChatOverlay(
    settings: LiveChatSettings,
    state: ChatOverlayState,
    maxHeight: Dp,
    modifier: Modifier = Modifier
) {
    var collapsed by rememberSaveable { mutableStateOf(false) }
    val resources = LocalContext.current.resources
    BoxWithConstraints(
        modifier.width(if (collapsed) 48.dp else 292.dp)
            .height(if (collapsed) 48.dp else maxHeight)
    ) {
        val panel = Modifier.width(maxWidth).height(this.maxHeight)
        Popup(
            alignment = AbsoluteAlignment.BottomLeft,
            properties = PopupProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false,
                securePolicy = SecureFlagPolicy.SecureOn
            )
        ) {
            // Android supplies a separate resource scope for this window.
            CompositionLocalProvider(LocalResources provides resources) {
                ChatPanel(panel, settings, state, collapsed) { collapsed = !collapsed }
            }
        }
    }
}

@Composable
private fun ChatPanel(
    modifier: Modifier,
    settings: LiveChatSettings,
    state: ChatOverlayState,
    collapsed: Boolean,
    toggle: () -> Unit
) {
    Surface(modifier.testTag("live-chat-overlay"), shape = MaterialTheme.shapes.medium,
        color = Color(0xD921252F), contentColor = Color.White) {
        if (collapsed) {
            IconButton(onClick = toggle) {
                Icon(Icons.Default.ChatBubbleOutline, stringResource(R.string.chat_expand))
            }
        } else {
            Column(Modifier.padding(start = 10.dp, end = 4.dp, bottom = 7.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.chat_title), style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.weight(1f))
                    IconButton(onClick = toggle) {
                        Icon(Icons.Default.ExpandMore, stringResource(R.string.chat_collapse))
                    }
                }
                val twitchPending = settings.twitchEnabled && state.twitchStatus != ChatStatus.CONNECTED
                val streamerBotPending = settings.streamerBotEnabled && state.streamerBotStatus != ChatStatus.CONNECTED
                if (twitchPending) ChatStatusLine(R.string.chat_twitch, state.twitchStatus)
                if (streamerBotPending) ChatStatusLine(R.string.chat_streamer_bot, state.streamerBotStatus)
                if (state.messages.isEmpty()) {
                    if (!twitchPending && !streamerBotPending) {
                        Text(stringResource(R.string.chat_waiting_for_message), style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    LazyColumn(Modifier.fillMaxWidth().weight(1f), reverseLayout = true,
                        verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        items(state.messages.asReversed()) { message -> ChatMessageLine(message) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatMessageLine(message: ChatMessage) {
    val (label, color) = when (message.platform) {
        ChatPlatform.TWITCH -> R.string.chat_twitch to Color(0xFFD5BAFF)
        ChatPlatform.YOUTUBE -> R.string.chat_youtube to Color(0xFFFFB0B0)
        ChatPlatform.KICK -> R.string.chat_kick to Color(0xFFBBF4A8)
    }
    val platform = stringResource(label)
    Text(buildAnnotatedString {
        withStyle(SpanStyle(color = color, fontWeight = FontWeight.SemiBold)) {
            append(platform)
            append(" · ")
            append(message.author)
        }
        append("  ")
        append(message.text)
    }, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun ChatStatusLine(source: Int, status: ChatStatus?) {
    val resource = when (status) {
        null, ChatStatus.CONNECTING -> R.string.chat_connecting
        ChatStatus.CONNECTED -> R.string.chat_connected
        ChatStatus.RETRYING -> R.string.chat_reconnecting
        ChatStatus.AUTHENTICATION_FAILED -> R.string.chat_auth_failed
        ChatStatus.SUBSCRIPTION_FAILED -> R.string.chat_subscribe_failed
        ChatStatus.LOCAL_PERMISSION_REQUIRED -> R.string.chat_lan_required
        ChatStatus.TLS_FAILED -> R.string.chat_tls_failed
    }
    Text(stringResource(R.string.chat_status_format, stringResource(source), stringResource(resource)),
        style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun LiveChatSettingsContent(
    preferences: LiveChatPreferences,
    saved: LiveChatSettings,
    chat: ChatOverlayState,
    localNetworkAllowed: Boolean,
    onLocalNetworkPermission: (Boolean) -> Unit
) {
    var draft by remember(saved) { mutableStateOf(saved) }
    var password by remember { mutableStateOf("") }
    var clearPassword by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveFailed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission(), onLocalNetworkPermission)
    val validTwitch = twitchChannel(draft.twitchChannel) != null
    val endpoint = streamerBotEndpoint(draft.streamerBotAddress)
    val canSave = (draft != saved || password.isNotEmpty() || clearPassword) && !saving &&
        (!draft.twitchEnabled || validTwitch) && (!draft.streamerBotEnabled || endpoint != null)

    ChatSourceSwitch(R.string.chat_twitch, draft.twitchEnabled, !saving) { draft = draft.copy(twitchEnabled = it) }
    if (draft.twitchEnabled) {
        OutlinedTextField(
            value = draft.twitchChannel, onValueChange = { draft = draft.copy(twitchChannel = it) },
            label = { Text(stringResource(R.string.chat_twitch_channel)) },
            placeholder = { Text(stringResource(R.string.chat_twitch_channel_example)) },
            isError = draft.twitchChannel.isNotBlank() && !validTwitch, enabled = !saving, singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        if (saved.twitchEnabled) ChatStatusLine(R.string.chat_twitch, chat.twitchStatus)
    }
    ChatSourceSwitch(R.string.chat_streamer_bot, draft.streamerBotEnabled, !saving) {
        draft = draft.copy(streamerBotEnabled = it)
    }
    if (draft.streamerBotEnabled) {
        OutlinedTextField(
            value = draft.streamerBotAddress, onValueChange = { draft = draft.copy(streamerBotAddress = it) },
            label = { Text(stringResource(R.string.chat_streamer_bot_address)) },
            placeholder = { Text(stringResource(R.string.chat_streamer_bot_example)) },
            supportingText = { Text(stringResource(R.string.chat_streamer_bot_hint)) },
            isError = draft.streamerBotAddress.isNotBlank() && endpoint == null, enabled = !saving,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = password, onValueChange = { password = it.take(512); clearPassword = false },
            label = { Text(stringResource(R.string.chat_password)) },
            supportingText = { Text(stringResource(R.string.chat_password_hint)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            singleLine = true, enabled = !saving, modifier = Modifier.fillMaxWidth()
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = clearPassword, enabled = !saving, onCheckedChange = {
                clearPassword = it
                if (it) password = ""
            })
            Text(stringResource(R.string.chat_clear_password), style = MaterialTheme.typography.bodySmall)
        }
        if (saved.streamerBotEnabled) ChatStatusLine(R.string.chat_streamer_bot, chat.streamerBotStatus)
        if (!localNetworkAllowed && (endpoint?.let(::streamerBotNeedsLocalNetwork) == true ||
                chat.streamerBotStatus == ChatStatus.RETRYING)) {
            TextButton(onClick = {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) ==
                    PackageManager.PERMISSION_GRANTED) onLocalNetworkPermission(true)
                else permission.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            }) { Text(stringResource(R.string.chat_allow_lan)) }
        }
    }
    if (saveFailed) Text(stringResource(R.string.chat_save_failed), color = MaterialTheme.colorScheme.error)
    Button(onClick = {
        val replacement = if (clearPassword) "" else password.takeIf(String::isNotEmpty)
        saving = true
        saveFailed = false
        scope.launch {
            try {
                preferences.save(draft, replacement)
                password = ""
                clearPassword = false
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                saveFailed = true
            } finally {
                saving = false
            }
        }
    }, enabled = canSave) { Text(stringResource(R.string.chat_save)) }
}

@Composable
private fun ChatSourceSwitch(label: Int, enabled: Boolean, editable: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        val name = stringResource(label)
        Text(name, modifier = Modifier.weight(1f))
        Switch(checked = enabled, onCheckedChange = change, enabled = editable,
            modifier = Modifier.semantics { contentDescription = name })
    }
}

internal fun chatLocalNetworkAllowed(context: Context): Boolean = Build.VERSION.SDK_INT < 37 ||
    ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED
