package com.sangege.moqpublisher

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.net.URI

internal data class LiveChatSettings(
    val twitchEnabled: Boolean = false,
    val twitchChannel: String = "",
    val streamerBotEnabled: Boolean = false,
    val streamerBotAddress: String = "",
    val passwordRevision: Long = 0
) {
    val enabled: Boolean get() = twitchEnabled || streamerBotEnabled
}

internal class LiveChatPreferences(private val prefs: SharedPreferences, private val tokens: ConnectionTokenStore) {
    private val updates = Mutex()
    private val saved = MutableStateFlow(LiveChatSettings(
        twitchEnabled = prefs.getBoolean("chat_twitch_enabled", false),
        twitchChannel = prefs.getString("chat_twitch_channel", null).orEmpty(),
        streamerBotEnabled = prefs.getBoolean("chat_streamer_bot_enabled", false),
        streamerBotAddress = prefs.getString("chat_streamer_bot_address", null).orEmpty()
    ))
    val settings = saved.asStateFlow()

    fun streamerBotPassword(): String = tokens.read("chat_streamer_bot_password")

    suspend fun save(next: LiveChatSettings, password: String?) = withContext(Dispatchers.IO) {
        updates.withLock {
            val channel = twitchChannel(next.twitchChannel)
            val address = streamerBotEndpoint(next.streamerBotAddress)
            require(!next.twitchEnabled || channel != null)
            require(!next.streamerBotEnabled || address != null)
            val addressChanged = address?.toString().orEmpty() != saved.value.streamerBotAddress
            if (password != null || addressChanged) tokens.write("chat_streamer_bot_password", password.orEmpty())
            val normalized = next.copy(
                twitchChannel = channel.orEmpty(),
                streamerBotAddress = address?.toString().orEmpty(),
                passwordRevision = saved.value.passwordRevision + if (password == null) 0 else 1
            )
            prefs.edit {
                putBoolean("chat_twitch_enabled", normalized.twitchEnabled)
                putString("chat_twitch_channel", normalized.twitchChannel)
                putBoolean("chat_streamer_bot_enabled", normalized.streamerBotEnabled)
                putString("chat_streamer_bot_address", normalized.streamerBotAddress)
            }
            saved.value = normalized
        }
    }
}

private val channelName = Regex("[a-z0-9_]{1,25}")

internal fun twitchChannel(value: String): String? {
    val input = value.trim().lowercase()
    val name = if ("://" in input) {
        val url = runCatching { URI(input) }.getOrNull() ?: return null
        if (url.scheme != "https" || url.host !in listOf("twitch.tv", "www.twitch.tv", "m.twitch.tv") ||
            url.userInfo != null || url.port != -1) return null
        url.path.trim('/')
    } else input.removePrefix("#").removePrefix("@")
    return name.takeIf(channelName::matches)
}

internal fun streamerBotEndpoint(value: String): URI? {
    val input = value.trim()
    if (input.isEmpty() || input.length > 400) return null
    val url = runCatching { URI(if ("://" in input) input else "ws://$input") }.getOrNull() ?: return null
    val host = url.host ?: return null
    if (url.userInfo != null || url.query != null || url.fragment != null ||
        (url.port != -1 && url.port !in 1..65535)) return null
    return when (url.scheme) {
        "wss" -> url
        "ws" -> url.takeIf { privateChatAddress(host) }
        else -> null
    }
}

private fun privateChatAddress(host: String): Boolean {
    if (host == "localhost" || host == "[::1]") return true
    val fields = host.split('.')
    if (fields.size != 4) return false
    val octets = fields.map { entry -> entry.toIntOrNull()?.takeIf { it in 0..255 } ?: return false }
    val (first, second) = octets
    return first == 10 || first == 127 || (first == 172 && second in 16..31) ||
        (first == 192 && second == 168) || (first == 169 && second == 254) ||
        (first == 100 && second in 64..127)
}

internal fun streamerBotNeedsLocalNetwork(endpoint: URI): Boolean =
    privateChatAddress(endpoint.host) || endpoint.host.endsWith(".local", ignoreCase = true)

internal fun showLiveChat(enabled: Boolean, foreground: Boolean, settings: Boolean, screenCapture: Boolean): Boolean =
    enabled && foreground && !settings && !screenCapture
