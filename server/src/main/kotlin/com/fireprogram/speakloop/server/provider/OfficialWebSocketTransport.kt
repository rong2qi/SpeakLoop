package com.fireprogram.speakloop.server.provider

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.headers
import io.ktor.client.request.url
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel

/**
 * The only boundary permitted to create a provider socket.  Request diagnostics
 * deliberately omit URL, headers and body because all can contain private data.
 */
class OfficialWebSocketRequest internal constructor(
    internal val url: String,
    internal val headers: Map<String, String> = emptyMap(),
) { override fun toString() = "OfficialWebSocketRequest(<redacted>)" }

interface OfficialWebSocketConnection : AutoCloseable {
    suspend fun sendText(value: String)
    suspend fun sendBinary(value: ByteArray)
    suspend fun flush() = Unit
    suspend fun receive(): OfficialWebSocketEvent
    override fun close()
}

sealed interface OfficialWebSocketEvent {
    class Text(val value: String) : OfficialWebSocketEvent {
        override fun toString() = "OfficialWebSocketEvent.Text(<redacted>)"
    }
    data object UnexpectedBinary : OfficialWebSocketEvent
    data object Closed : OfficialWebSocketEvent
}

/** Injectable seam. Tests must use this interface rather than networking. */
fun interface OfficialWebSocketDialer { suspend fun dial(request: OfficialWebSocketRequest): OfficialWebSocketConnection }

/** Created lazily only after a fully successful activation gate. */
object KtorOfficialWebSocketDialer : OfficialWebSocketDialer {
    override suspend fun dial(request: OfficialWebSocketRequest): OfficialWebSocketConnection {
        try {
            val client = HttpClient(CIO) { install(WebSockets) }
            try {
                val session = client.webSocketSession {
                    url(request.url)
                    headers { request.headers.forEach { (name, value) -> append(name, value) } }
                }
                return KtorOfficialWebSocketConnection(client, session)
            } catch (t: Throwable) { client.close(); throw t }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            throw ProviderTransportException()
        }
    }
}

private class KtorOfficialWebSocketConnection(
    private val client: HttpClient,
    private val session: WebSocketSession,
) : OfficialWebSocketConnection {
    override suspend fun sendText(value: String) = guarded { session.send(Frame.Text(value)) }
    override suspend fun sendBinary(value: ByteArray) {
        val owned = value.copyOf()
        try { guarded { session.send(Frame.Binary(true, owned)); session.flush() } }
        finally { owned.fill(0) }
    }
    override suspend fun flush() = guarded { session.flush() }
    override suspend fun receive(): OfficialWebSocketEvent = guarded {
        when (val frame = session.incoming.receive()) {
            is Frame.Text -> OfficialWebSocketEvent.Text(frame.data.decodeToString())
            is Frame.Binary -> try { OfficialWebSocketEvent.UnexpectedBinary } finally { frame.data.fill(0) }
            is Frame.Close -> OfficialWebSocketEvent.Closed
            else -> OfficialWebSocketEvent.Closed
        }
    }
    private suspend fun <T> guarded(block: suspend () -> T): T = try { block() }
    catch (cancelled: CancellationException) { throw cancelled }
    catch (_: Throwable) { throw ProviderTransportException() }
    override fun close() {
        runCatching { session.outgoing.close() }
        runCatching { session.cancel(CancellationException("provider connection closed")) }
        runCatching { client.close() }
    }
}

/** Stable, content-free post-dispatch error. */
class ProviderTransportException : RuntimeException("Official provider transport failed")
