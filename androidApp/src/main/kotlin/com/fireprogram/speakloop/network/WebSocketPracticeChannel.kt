package com.fireprogram.speakloop.network

import com.fireprogram.speakloop.contract.v1.AckTurnResults
import com.fireprogram.speakloop.contract.v1.AudioTurnCommit
import com.fireprogram.speakloop.contract.v1.AudioTurnStart
import com.fireprogram.speakloop.contract.v1.CancelAudioTurn
import com.fireprogram.speakloop.contract.v1.ClientDialogueMessage
import com.fireprogram.speakloop.contract.v1.ClientHello
import com.fireprogram.speakloop.contract.v1.ServerDialogueMessage
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import kotlinx.serialization.json.Json

interface PracticeChannel {
    suspend fun connect(endpoint: WebSocketEndpoint, accessToken: String, sessionId: String, lastAckedSequence: Long)
    suspend fun send(message: ClientDialogueMessage)
    /**
     * Sends one PCM frame. On normal return the implementation has consumed it or made an
     * independent copy and does not retain the caller's array; callers must always zeroize their
     * own array once this method returns. Implementations may throw or be cancelled, so callers
     * must also zeroize in their own finally path.
     */
    suspend fun sendAudioFrame(frame: ByteArray)
    suspend fun receive(): ServerDialogueMessage?
    suspend fun close()
}

/** Ktor control/media channel. A connection can be retried once, but a committed turn is never replayed. */
class WebSocketPracticeChannel(private val client: HttpClient, private val allowReconnect: Boolean = true, private val json: Json = networkJson) : PracticeChannel {
    private var socket: DefaultClientWebSocketSession? = null
    private var endpoint: WebSocketEndpoint? = null
    private var accessToken: String? = null
    private var sessionId: String? = null
    private val ackState = LastAckedSequence()
    private val audioTransmitter = OwnedBinaryFrameTransmitter()
    private var reconnectUsed = false

    override suspend fun connect(endpoint: WebSocketEndpoint, accessToken: String, sessionId: String, lastAckedSequence: Long) {
        this.endpoint = endpoint; this.accessToken = accessToken; this.sessionId = sessionId; this.ackState.reset(lastAckedSequence)
        reconnectUsed = false
        openAndHello()
    }

    override suspend fun send(message: ClientDialogueMessage) {
        socketOrThrow().send(Frame.Text(json.encodeToString(ClientDialogueMessage.serializer(), message)))
        if (message is AckTurnResults) ackState.afterSuccessfulSend(message.upToSequence)
    }

    override suspend fun sendAudioFrame(frame: ByteArray) {
        audioTransmitter.send(frame, KtorBinaryFrameSender(socketOrThrow()))
    }

    override suspend fun receive(): ServerDialogueMessage? = try {
        val frame = socketOrThrow().incoming.receiveCatching().getOrNull() ?: return reconnectOnceOrNull()
        when (frame) {
            is Frame.Text -> json.decodeFromString(ServerDialogueMessage.serializer(), frame.data.decodeToString())
            else -> throw IllegalStateException("Unexpected binary/control frame")
        }
    } catch (error: Exception) {
        reconnectOnceOrNull(error)
    }

    override suspend fun close() { socket?.close(); socket = null }

    private suspend fun reconnectOnceOrNull(cause: Exception? = null): ServerDialogueMessage? {
        if (!allowReconnect || reconnectUsed) throw PracticeChannelDisconnected(cause)
        reconnectUsed = true
        openAndHello()
        return null
    }

    private suspend fun openAndHello() {
        val url = requireNotNull(endpoint).url; val token = requireNotNull(accessToken); val id = requireNotNull(sessionId)
        socket?.close()
        socket = client.webSocketSession(urlString = url) { header(HttpHeaders.Authorization, "Bearer $token") }
        send(ClientHello(sessionId = id, lastAckedSequence = ackState.current))
    }

    private fun socketOrThrow() = requireNotNull(socket) { "Practice channel is not connected" }

    internal fun encodedForTest(message: ClientDialogueMessage): String = json.encodeToString(ClientDialogueMessage.serializer(), message)
    internal fun lastAckedForTest(): Long = ackState.current

    companion object { const val PCM_FRAME_BYTES = 3_200 }
}

/** Minimal transport seam: the transmitter owns any byte array passed to this port. */
internal interface BinaryFrameSender {
    suspend fun sendBinary(data: ByteArray)
    suspend fun flush()
}

/**
 * Copies a caller-owned PCM frame before constructing Ktor's reference-holding [Frame.Binary].
 * Ktor 3.5.1's [DefaultClientWebSocketSession.flush] waits for already-queued outgoing frames to
 * be flushed, so the owned array can be zeroized after this boundary on every exit path.
 */
internal class OwnedBinaryFrameTransmitter {
    suspend fun send(frame: ByteArray, sender: BinaryFrameSender) {
        require(frame.size == WebSocketPracticeChannel.PCM_FRAME_BYTES) {
            "PCM frame must be exactly ${WebSocketPracticeChannel.PCM_FRAME_BYTES} bytes"
        }
        val owned = frame.copyOf()
        try {
            sender.sendBinary(owned)
            sender.flush()
        } finally {
            owned.fill(0)
        }
    }
}

private class KtorBinaryFrameSender(
    private val session: DefaultClientWebSocketSession,
) : BinaryFrameSender {
    override suspend fun sendBinary(data: ByteArray) {
        session.send(Frame.Binary(fin = true, data = data))
    }

    override suspend fun flush() {
        session.flush()
    }
}

class PracticeChannelDisconnected(cause: Throwable? = null) : IllegalStateException("Practice connection unavailable", cause)

internal class LastAckedSequence(initial: Long = 0) {
    var current: Long = initial; private set
    fun reset(value: Long) { current = value }
    fun afterSuccessfulSend(sequence: Long) { current = maxOf(current, sequence) }
}

internal val networkJson = Json { ignoreUnknownKeys = false; encodeDefaults = true; classDiscriminator = "type" }
