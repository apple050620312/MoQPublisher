package com.sangege.moqpublisher

import android.view.WindowManager
import android.view.inspector.WindowInspector
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.sangege.moqpublisher.ui.theme.MoQPublisherTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class LiveChatDeviceTest {
    @get:Rule val compose = createComposeRule()

    @SdkSuppress(minSdkVersion = 29)
    @Test
    fun messagesAppearInACollapsibleSecureWindow() {
        val chat = ChatOverlayState().apply {
            streamerBotStatus = ChatStatus.CONNECTED
            receive(ChatMessage(ChatPlatform.YOUTUBE, "Viewer", "模擬器聊天訊息 👋", "id"))
        }
        compose.setContent {
            AppLocale(AppLanguage.TRADITIONAL_CHINESE) {
                MoQPublisherTheme {
                    Box(Modifier.fillMaxSize()) {
                        LiveChatOverlay(LiveChatSettings(streamerBotEnabled = true), chat, 140.dp,
                            Modifier.align(Alignment.BottomStart))
                    }
                }
            }
        }
        compose.onNodeWithTag("live-chat-overlay").assertIsDisplayed()
        compose.onNodeWithText("直播聊天室").assertIsDisplayed()
        compose.onNodeWithText("模擬器聊天訊息 👋", substring = true).assertIsDisplayed()
        compose.runOnIdle {
            val windows = WindowInspector.getGlobalWindowViews()
            assertTrue(windows.any { view ->
                (view.layoutParams as? WindowManager.LayoutParams)?.let {
                    it.flags and WindowManager.LayoutParams.FLAG_SECURE != 0
                } == true
            })
        }
        compose.onNodeWithContentDescription("收合直播聊天室").performClick()
        compose.onNodeWithText("模擬器聊天訊息 👋", substring = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("展開直播聊天室").performClick()
        compose.onNodeWithText("模擬器聊天訊息 👋", substring = true).assertIsDisplayed()
    }

    @Test
    fun streamerBotSocketResubscribesAfterPeerDisconnects() = runBlocking {
        val started = CompletableDeferred<Int>()
        val attempts = AtomicInteger()
        val server = object : WebSocketServer(InetSocketAddress("127.0.0.1", 0), 1) {
            override fun onStart() { started.complete(port) }
            override fun onOpen(peer: WebSocket, handshake: ClientHandshake) {
                peer.send("""{"request":"Hello","info":{"version":"1.0.0"},"authentication":{"salt":"salt","challenge":"challenge"}}""")
            }
            override fun onMessage(peer: WebSocket, frame: String) {
                val request = JSONObject(frame)
                when (request.getString("request")) {
                    "Authenticate" -> {
                        val valid = request.getString("authentication") == "3Z430HfPPGk0ZjvYPAB1t4EM70Y2vwxE4vJz3SBbx2I="
                        if (valid) peer.send("""{"id":"auth","status":"ok"}""")
                        else peer.send("""{"id":"auth","status":"error","error":"Authentication failed"}""")
                    }
                    "Subscribe" -> {
                        peer.send("""{"id":"chat","status":"ok"}""")
                        if (attempts.incrementAndGet() == 1) peer.close()
                        else peer.send("""{"event":{"source":"Twitch","type":"ChatMessage"},"data":{"user":{"name":"Test"},"text":"重新連線成功","messageId":"second"}}""")
                    }
                }
            }
            override fun onClose(peer: WebSocket, code: Int, reason: String, remote: Boolean) = Unit
            override fun onError(peer: WebSocket?, error: Exception) { started.completeExceptionally(error) }
        }
        server.start()
        try {
            withTimeout(20_000L) {
                val endpoint = checkNotNull(streamerBotEndpoint("ws://127.0.0.1:" + started.await()))
                val statuses = mutableListOf<ChatStatus>()
                val received = LiveChatClient.streamerBot(endpoint) { "test-password" }.first {
                    if (it is ChatUpdate.State) statuses += it.status
                    it is ChatUpdate.Received
                } as ChatUpdate.Received
                assertEquals("重新連線成功", received.message.text)
                assertTrue(ChatStatus.RETRYING in statuses)
                assertEquals(2, attempts.get())
            }
        } finally {
            server.stop(1_000)
        }
    }

    @Test
    fun joinsAPublicTwitchChannelOverTls() = runBlocking {
        val channel = InstrumentationRegistry.getArguments().getString("moqTestTwitch")
        assumeTrue("Pass a public Twitch channel with moqTestTwitch", channel != null)
        val connected = withTimeout(20_000L) {
            LiveChatClient.twitch(checkNotNull(twitchChannel(checkNotNull(channel)))).first {
                it is ChatUpdate.State && it.status in setOf(
                    ChatStatus.CONNECTED, ChatStatus.AUTHENTICATION_FAILED, ChatStatus.SUBSCRIPTION_FAILED, ChatStatus.TLS_FAILED
                )
            }
        }
        assertEquals(ChatUpdate.State(ChatStatus.CONNECTED), connected)
    }
}
