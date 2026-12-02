package com.sangege.moqpublisher

import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

internal sealed interface ChatUpdate {
    data class State(val status: ChatStatus) : ChatUpdate
    data class Received(val message: ChatMessage) : ChatUpdate
}

/** Each source has its own socket and can restart independently of the stream and of the other source. */
internal object LiveChatClient {
    private val twitchEndpoint = URI("wss://irc-ws.chat.twitch.tv:443")

    fun twitch(channel: String): Flow<ChatUpdate> = updates(twitchEndpoint) {
        TwitchChat(channel, "justinfan" + Random.nextInt(10_000, 999_999_999))
    }

    fun streamerBot(endpoint: URI, password: () -> String): Flow<ChatUpdate> = flow {
        val savedPassword = try {
            password()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            emit(ChatUpdate.State(ChatStatus.AUTHENTICATION_FAILED))
            return@flow
        }
        emitAll(updates(endpoint) { StreamerBotChat(savedPassword) })
    }.flowOn(Dispatchers.IO)

    private fun updates(endpoint: URI, protocol: () -> ChatProtocol): Flow<ChatUpdate> = flow {
        var retryMs = 1_000L
        emit(ChatUpdate.State(ChatStatus.CONNECTING))
        while (true) {
            var connectedAt: Long? = null
            try {
                receive(endpoint, protocol()).collect { update ->
                    if (update == ChatUpdate.State(ChatStatus.CONNECTED)) connectedAt = SystemClock.elapsedRealtime()
                    emit(update)
                }
            } catch (error: ChatConnectionRejected) {
                emit(ChatUpdate.State(error.status))
                return@flow
            } catch (_: SSLHandshakeException) {
                emit(ChatUpdate.State(ChatStatus.TLS_FAILED))
                return@flow
            } catch (_: IOException) {
                // The next attempt uses a new socket and a fresh protocol handshake.
            } catch (_: SecurityException) {
                emit(ChatUpdate.State(ChatStatus.LOCAL_PERMISSION_REQUIRED))
                return@flow
            }
            if (connectedAt?.let { SystemClock.elapsedRealtime() - it >= 10_000L } == true) retryMs = 1_000L
            emit(ChatUpdate.State(ChatStatus.RETRYING))
            delay(retryMs)
            retryMs = (retryMs * 2).coerceAtMost(30_000L)
        }
    }.flowOn(Dispatchers.IO)

    @Suppress("DEPRECATION") // Own the connected socket so cancellation closes it during the upgrade too.
    private fun receive(endpoint: URI, protocol: ChatProtocol): Flow<ChatUpdate> = callbackFlow {
        val raw = Socket(Proxy.NO_PROXY)
        try {
            val secure = endpoint.scheme == "wss"
            val port = endpoint.port.takeIf { it != -1 } ?: if (secure) 443 else 80
            val host = endpoint.host.removePrefix("[").removeSuffix("]")
            raw.connect(InetSocketAddress(host, port), 6_000)
            raw.soTimeout = 10_000
            val socket = if (secure) {
                (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true)
            } else raw
            socket.use {
                val handshake = launch {
                    delay(12_000)
                    channel.close()
                }
                val client = object : WebSocketClient(endpoint, Draft_6455(emptyList(), 256 * 1024), null, 6_000) {
                    private var ready = false

                    override fun onOpen(handshakedata: ServerHandshake) {
                        socket.soTimeout = 0
                        protocol.openingFrames().forEach(::send)
                    }

                    override fun onMessage(frame: String) {
                        for (packet in protocol.receive(frame)) {
                            packet.error?.let {
                                channel.close(ChatConnectionRejected(it))
                                return
                            }
                            if (packet.reconnect) {
                                channel.close()
                                return
                            }
                            packet.reply?.let(::send)
                            if (packet.ready && !ready) {
                                ready = true
                                handshake.cancel()
                                trySend(ChatUpdate.State(ChatStatus.CONNECTED))
                            }
                            if (ready) packet.message?.let { trySend(ChatUpdate.Received(it)) }
                        }
                    }

                    override fun onClose(code: Int, reason: String, remote: Boolean) { channel.close() }

                    override fun onError(error: Exception) {
                        // Expose a typed status only. The exception may contain private connection details.
                        channel.close(if (error is SSLHandshakeException || error is SecurityException) error else null)
                    }
                }
                client.isDaemon = true
                client.setSocket(socket)
                client.connect()
                try {
                    awaitClose()
                } finally {
                    handshake.cancel()
                }
            }
        } finally {
            raw.close()
        }
    }.buffer(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private class ChatConnectionRejected(val status: ChatStatus) : IOException()
}
