package com.sangege.moqpublisher

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class LiveChatTest {
    @Test
    fun twitchJoinsAsAGuestAndReadsOnlyTheSelectedRoom() {
        val twitch = TwitchChat("blusewill", "justinfan123456")
        assertEquals(listOf("CAP REQ :twitch.tv/tags twitch.tv/commands", "PASS SCHMOOPIIE",
            "NICK justinfan123456", "JOIN #blusewill"), twitch.openingFrames().map { it.trimEnd() })
        assertEquals(ChatPacket(reply = "PONG :tmi.twitch.tv\r\n"),
            twitch.receive("PING :tmi.twitch.tv").single())
        assertEquals(ChatPacket(ready = true),
            twitch.receive(":justinfan123456!j@tmi.twitch.tv JOIN #blusewill").single())
        val frames = twitch.receive(
            "@id=id1;display-name=小\\s狼 :wolf!w@tmi.twitch.tv PRIVMSG #blusewill :你好 👋\r\n" +
                ":wolf!w@tmi.twitch.tv PRIVMSG #elsewhere :not this channel"
        )
        assertEquals(listOf(ChatPacket(message = ChatMessage(ChatPlatform.TWITCH, "小 狼", "你好 👋", "id1"))), frames)
    }

    @Test
    fun streamerBotAuthenticatesBeforeSubscribingToChat() {
        val bot = StreamerBotChat("test-password")
        assertEquals("GetInfo", JSONObject(bot.openingFrames().single()).getString("request"))
        val hello = """{"request":"Hello","info":{"version":"1.0.0"},"authentication":{"salt":"salt","challenge":"challenge"}}"""
        val auth = JSONObject(bot.receive(hello).single().reply!!)
        assertEquals("Authenticate", auth.getString("request"))
        assertEquals("3Z430HfPPGk0ZjvYPAB1t4EM70Y2vwxE4vJz3SBbx2I=", auth.getString("authentication"))
        val subscribed = JSONObject(bot.receive("""{"id":"auth","status":"ok"}""").single().reply!!)
        val events = subscribed.getJSONObject("events")
        assertEquals("ChatMessage", events.getJSONArray("Twitch").getString(0))
        assertEquals("Message", events.getJSONArray("YouTube").getString(0))
        assertEquals("ChatMessage", events.getJSONArray("Kick").getString(0))
        assertEquals(ChatPacket(ready = true), bot.receive("""{"id":"chat","status":"ok"}""").single())
    }

    @Test
    fun streamerBotHandlesCurrentAndLegacyMessagesAndIgnoresOtherEvents() {
        val bot = StreamerBotChat("")
        assertNotNull(bot.receive("""{"id":"info","status":"ok","info":{"version":"0.2.4"}}""").single().reply)
        bot.receive("""{"id":"chat","status":"ok"}""")
        val twitch = """{"event":{"source":"Twitch","type":"ChatMessage"},"data":{"message":{"msgId":"abc","displayName":"Wolf","message":"現在直播"}}}"""
        val youtube = """{"event":{"source":"YouTube","type":"Message"},"data":{"eventId":"yt","user":{"name":"YT"},"message":"hello"}}"""
        val kick = """{"event":{"source":"Kick","type":"ChatMessage"},"data":{"messageId":"kick","user":{"name":"K"},"text":"hi"}}"""
        assertEquals(ChatMessage(ChatPlatform.TWITCH, "Wolf", "現在直播", "abc"), bot.receive(twitch).single().message)
        assertEquals(ChatMessage(ChatPlatform.YOUTUBE, "YT", "hello", "yt"), bot.receive(youtube).single().message)
        assertEquals(ChatMessage(ChatPlatform.KICK, "K", "hi", "kick"), bot.receive(kick).single().message)
        assertTrue(bot.receive("""{"event":{"source":"Twitch","type":"Whisper"},"data":{"text":"private"}}""").isEmpty())
        assertTrue(bot.receive("invalid json").isEmpty())
    }

    @Test
    fun streamerBotAuthenticationRejectionIsReported() {
        val bot = StreamerBotChat("bad-password")
        bot.receive("""{"request":"Hello","authentication":{"salt":"salt","challenge":"challenge"}}""")
        assertEquals(ChatPacket(error = ChatStatus.AUTHENTICATION_FAILED),
            bot.receive("""{"id":"auth","status":"error","error":"Authentication failed"}""").single())
    }

    @Test
    fun duplicateIdsAreScopedToThePlatformAndTheHistoryIsBounded() {
        val twitch = ChatMessage(ChatPlatform.TWITCH, "Wolf", "hi", "same-id")
        val youtube = twitch.copy(platform = ChatPlatform.YOUTUBE)
        var history = emptyList<ChatMessage>().appendChat(twitch).appendChat(twitch).appendChat(youtube)
        assertEquals(listOf(twitch, youtube), history)
        repeat(100) { history = history.appendChat(twitch.copy(id = it.toString())) }
        assertEquals(60, history.size)
        assertEquals("99", history.last().id)
    }

    @Test
    fun connectionSettingsAcceptPrivateLanAndVerifiedTlsAddresses() {
        assertEquals("blusewill", twitchChannel(" #Blusewill "))
        assertEquals("blusewill", twitchChannel("https://www.twitch.tv/blusewill/"))
        assertNull(twitchChannel("foo\r\nJOIN #other"))
        assertEquals("ws://192.168.1.25:8080/", streamerBotEndpoint("192.168.1.25:8080/").toString())
        assertNotNull(streamerBotEndpoint("wss://chat.example.com/custom"))
        assertNull(streamerBotEndpoint("ws://chat.example.com:8080/"))
        assertNull(streamerBotEndpoint("ws://8.8.8.8:8080/"))
        assertNull(streamerBotEndpoint("wss://abc:secret@chat.example.com/"))
        assertNull(streamerBotEndpoint("wss://chat.example.com/?token=secret"))
    }

    @Test
    fun thePanelIsExcludedDuringScreenCaptureAndConsent() {
        assertTrue(showLiveChat(enabled = true, foreground = true, settings = false, screenCapture = false))
        assertFalse(showLiveChat(enabled = true, foreground = false, settings = false, screenCapture = false))
        assertFalse(showLiveChat(enabled = true, foreground = true, settings = true, screenCapture = false))
        assertFalse(showLiveChat(enabled = true, foreground = true, settings = false, screenCapture = true))
    }
}
