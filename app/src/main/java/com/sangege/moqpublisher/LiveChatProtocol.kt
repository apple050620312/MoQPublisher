package com.sangege.moqpublisher

import android.util.Base64
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal enum class ChatPlatform { TWITCH, YOUTUBE, KICK }

internal enum class ChatStatus {
    CONNECTING, CONNECTED, RETRYING, AUTHENTICATION_FAILED, SUBSCRIPTION_FAILED, LOCAL_PERMISSION_REQUIRED, TLS_FAILED
}

internal data class ChatMessage(val platform: ChatPlatform, val author: String, val text: String, val id: String?)

internal fun List<ChatMessage>.appendChat(message: ChatMessage): List<ChatMessage> {
    if (message.id != null && any { it.platform == message.platform && it.id == message.id }) return this
    return takeLast(59) + message
}

internal data class ChatPacket(
    val reply: String? = null,
    val message: ChatMessage? = null,
    val ready: Boolean = false,
    val reconnect: Boolean = false,
    val error: ChatStatus? = null
)

internal interface ChatProtocol {
    fun openingFrames(): List<String>
    fun receive(frame: String): List<ChatPacket>
}

/** Twitch IRC over WSS, using Twitch's read-only guest login. */
internal class TwitchChat(private val channel: String, private val nickname: String) : ChatProtocol {
    private var joined = false

    override fun openingFrames() = listOf(
        "CAP REQ :twitch.tv/tags twitch.tv/commands\r\n",
        "PASS SCHMOOPIIE\r\n",
        "NICK $nickname\r\n",
        "JOIN #$channel\r\n"
    )

    override fun receive(frame: String): List<ChatPacket> = frame.lineSequence().mapNotNull { line ->
        val tags = if (line.startsWith('@')) line.substringAfter('@').substringBefore(' ') else ""
        val commandLine = if (tags.isEmpty()) line else line.substringAfter(' ')
        val sender = if (commandLine.startsWith(':')) commandLine.substringAfter(':').substringBefore(' ') else ""
        val commandAndArgs = if (sender.isEmpty()) commandLine else commandLine.substringAfter(' ')
        val command = commandAndArgs.substringBefore(' ')
        val args = commandAndArgs.substringAfter(' ', "")
        val login = sender.substringBefore('!')
        when (command) {
            "PING" -> ChatPacket(reply = "PONG $args\r\n")
            "RECONNECT" -> ChatPacket(reconnect = true)
            "JOIN" -> if (login == nickname && args.removePrefix(":") == "#$channel") join() else null
            "366" -> if (args.startsWith("$nickname #$channel ")) join() else null
            "NOTICE" -> when {
                "authentication failed" in args.lowercase() -> ChatPacket(error = ChatStatus.AUTHENTICATION_FAILED)
                !joined && args.startsWith("#$channel ") -> ChatPacket(error = ChatStatus.SUBSCRIPTION_FAILED)
                else -> null
            }
            "PRIVMSG" -> {
                if (args.substringBefore(' ') != "#$channel") return@mapNotNull null
                val entries = tags.split(';').associate { it.substringBefore('=') to it.substringAfter('=', "") }
                val author = entries["display-name"]?.takeIf(String::isNotBlank)
                    ?.replace("\\s", " ") ?: login
                val text = args.substringAfter(" :", "").removePrefix("\u0001ACTION ").removeSuffix("\u0001")
                chatMessage(ChatPlatform.TWITCH, author, text, entries["id"])?.let { ChatPacket(message = it) }
            }
            else -> null
        }
    }.toList()

    private fun join(): ChatPacket {
        joined = true
        return ChatPacket(ready = true)
    }
}

internal class StreamerBotChat(private val password: String) : ChatProtocol {
    private enum class Phase { WAITING, AUTHENTICATING, SUBSCRIBING, READY }

    private var phase = Phase.WAITING

    override fun openingFrames() = listOf(request("GetInfo", "info").toString())

    override fun receive(frame: String): List<ChatPacket> {
        val json = try { JSONObject(frame) } catch (_: JSONException) { return emptyList() }
        val ok = json.string("status") == "ok"
        val packet = when (phase) {
            Phase.WAITING -> when {
                json.string("request") == "Hello" -> {
                    val auth = json.optJSONObject("authentication")
                    if (auth != null && password.isNotEmpty()) authenticate(auth) else subscribe()
                }
                json.string("id") == "info" && ok -> subscribe()
                json.string("id") == "info" && password.isEmpty() -> ChatPacket(error = ChatStatus.AUTHENTICATION_FAILED)
                else -> null
            }
            Phase.AUTHENTICATING -> if (json.string("id") == "auth") {
                if (ok) subscribe() else ChatPacket(error = ChatStatus.AUTHENTICATION_FAILED)
            } else null
            Phase.SUBSCRIBING -> if (json.string("id") == "chat") {
                if (ok) {
                    phase = Phase.READY
                    ChatPacket(ready = true)
                } else ChatPacket(error = if (password.isEmpty() &&
                    json.string("error").contains("auth", ignoreCase = true)) ChatStatus.AUTHENTICATION_FAILED
                else ChatStatus.SUBSCRIPTION_FAILED)
            } else null
            Phase.READY -> readChat(json)?.let { ChatPacket(message = it) }
        }
        return listOfNotNull(packet)
    }

    private fun authenticate(auth: JSONObject): ChatPacket {
        val salt = auth.string("salt")
        val challenge = auth.string("challenge")
        if (salt.isBlank() || challenge.isBlank()) return ChatPacket(error = ChatStatus.AUTHENTICATION_FAILED)
        val proof = sha256Base64(sha256Base64(password + salt) + challenge)
        phase = Phase.AUTHENTICATING
        return ChatPacket(reply = request("Authenticate", "auth").put("authentication", proof).toString())
    }

    private fun subscribe(): ChatPacket {
        phase = Phase.SUBSCRIBING
        val events = JSONObject()
            .put("Twitch", JSONArray().put("ChatMessage"))
            .put("YouTube", JSONArray().put("Message"))
            .put("Kick", JSONArray().put("ChatMessage"))
        return ChatPacket(reply = request("Subscribe", "chat").put("events", events).toString())
    }

    private fun readChat(json: JSONObject): ChatMessage? {
        val event = json.optJSONObject("event") ?: return null
        val data = json.optJSONObject("data") ?: return null
        val platform = when (event.string("source") to event.string("type")) {
            "Twitch" to "ChatMessage" -> ChatPlatform.TWITCH
            "YouTube" to "Message" -> ChatPlatform.YOUTUBE
            "Kick" to "ChatMessage" -> ChatPlatform.KICK
            else -> return null
        }
        val user = data.optJSONObject("user")
        val legacy = data.optJSONObject("message")
        val author = user?.string("name").orEmpty().ifBlank { user?.string("login").orEmpty() }
            .ifBlank { legacy?.string("displayName").orEmpty() }.ifBlank { legacy?.string("username").orEmpty() }
        val text = data.string("text").ifBlank { data.string("message") }.ifBlank { legacy?.string("message").orEmpty() }
        val id = data.string("messageId").ifBlank { data.string("eventId") }.ifBlank { legacy?.string("msgId").orEmpty() }
        return chatMessage(platform, author, text, id)
    }

    private fun request(name: String, id: String) = JSONObject().put("request", name).put("id", id)
    private fun JSONObject.string(key: String): String = (opt(key) as? String).orEmpty()

    private fun sha256Base64(value: String): String = Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
    )
}

private fun chatMessage(platform: ChatPlatform, author: String, text: String, id: String?): ChatMessage? {
    val name = author.trim().take(64)
    val body = text.trim().take(600)
    if (name.isEmpty() || body.isEmpty()) return null
    return ChatMessage(platform, name, body, id?.take(100)?.takeIf(String::isNotBlank))
}
