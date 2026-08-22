package com.fireprogram.speakloop.server

import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.server.config.AppConfig
import com.fireprogram.speakloop.server.provider.DialogueProvider
import com.fireprogram.speakloop.server.provider.ProviderTurnPhase
import com.fireprogram.speakloop.server.provider.ProviderTurnRequest
import com.fireprogram.speakloop.server.provider.ProviderTurnResponse
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class PracticeTopicIntegrationTest {
    @TempDir lateinit var tempDir: Path

    @Test fun `old request defaults to daily topic and provider receives the frozen topic and phase`() = testApplication {
        val provider = CapturingProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("topic-default.db")), MutableEpochClock(), DeterministicIdGenerator(), listOf(provider))
        application { speakLoopModule(dependencies) }
        val client = client()
        val auth = pair(client, dependencies, "topic-default")
        val response = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }
        assertEquals(HttpStatusCode.Created, response.status)
        val session = response.body<SessionDescriptorV1>()
        assertFalse(response.body<String>().contains("daily-routines"))
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(UserTextTurn(turnId = "topic-text", text = "hello"))
            receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>(); receiveServer<TurnResult>()
        }
        assertEquals(DailyPracticeTopicV1("daily-routines", 1), provider.last?.practiceTopic)
        assertEquals(ProviderTurnPhase.PRACTICE_DIALOGUE, provider.last?.phase)
    }

    @Test fun `custom topic is normalized only in memory and is redacted from diagnostics and sqlite artifacts`() = testApplication {
        val sentinel = "CUSTOM_TOPIC_SENTINEL_🙂"
        val provider = CapturingProvider()
        val path = tempDir.resolve("topic-private.db")
        val dependencies = createDependencies(AppConfig(databasePath = path), MutableEpochClock(), DeterministicIdGenerator(), listOf(provider))
        application { speakLoopModule(dependencies) }
        val client = client(); val auth = pair(client, dependencies, "topic-private")
        val response = client.post(ApiPaths.SESSION) {
            bearer(auth.accessToken); contentType(ContentType.Application.Json)
            setBody(CreateSessionRequest(practiceTopic = CustomPracticeTopicV1("\u2003$sentinel\u2002")))
        }
        assertEquals(HttpStatusCode.Created, response.status)
        assertFalse(response.body<String>().contains(sentinel))
        val session = response.body<SessionDescriptorV1>()
        val active = dependencies.sessions.requireOwned(session.sessionId, "topic-private")
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(UserTextTurn(turnId = "custom-topic", text = "hello"))
            receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>(); receiveServer<TurnResult>()
        }
        assertEquals(CustomPracticeTopicV1(sentinel), provider.last?.practiceTopic)
        assertFalse(provider.last.toString().contains(sentinel))
        assertFalse(active.toString().contains(sentinel))
        assertEquals(HttpStatusCode.OK, client.delete("${ApiPaths.SESSION}/${session.sessionId}") { bearer(auth.accessToken) }.status)
        assertEquals(null, active.practiceTopic)
        listOf(path, path.resolveSibling("topic-private.db-wal"), path.resolveSibling("topic-private.db-shm"))
            .filter(Files::exists).forEach { assertFalse(Files.readAllBytes(it).containsBytes(sentinel.toByteArray())) }
    }

    @Test fun `unknown daily version and weekly practice topic are rejected without content echo`() = testApplication {
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("topic-reject.db")), MutableEpochClock(), DeterministicIdGenerator())
        application { speakLoopModule(dependencies) }
        val client = client(); val auth = pair(client, dependencies, "topic-reject")
        val unknown = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(practiceTopic = DailyPracticeTopicV1("unknown-topic", 9))) }
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
        val weekly = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY, practiceTopic = CustomPracticeTopicV1("NEVER_ECHO"))) }
        assertEquals(HttpStatusCode.BadRequest, weekly.status)
        assertFalse(weekly.body<String>().contains("NEVER_ECHO"))
    }

    @Test fun `expiry clears the in memory custom topic`() {
        val clock = MutableEpochClock()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("topic-expiry.db"), sessionTtlSeconds = 60), clock, DeterministicIdGenerator())
        val session = dependencies.sessions.create("topic-expiry", CreateSessionRequest(practiceTopic = CustomPracticeTopicV1("expiry sentinel")))
        val active = dependencies.sessions.requireOwned(session.sessionId, "topic-expiry")
        clock.epochMs += 60_000
        assertFailsWith<com.fireprogram.speakloop.server.session.SessionNotFoundException> {
            dependencies.sessions.requireOwned(session.sessionId, "topic-expiry")
        }
        assertEquals(null, active.practiceTopic)
    }

    private fun ApplicationTestBuilder.client() = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
    private suspend fun pair(client: io.ktor.client.HttpClient, dependencies: AppDependencies, deviceId: String): PairResponse {
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        return client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = deviceId, displayName = "Pixel", pairingCode = code)) }.body()
    }
    private fun HttpRequestBuilder.bearer(token: String) { header(HttpHeaders.Authorization, "Bearer $token") }
    private suspend fun DefaultClientWebSocketSession.sendClient(message: ClientDialogueMessage) = send(Frame.Text(ContractJson.encodeToString<ClientDialogueMessage>(message)))
    private suspend inline fun <reified T : ServerDialogueMessage> DefaultClientWebSocketSession.receiveServer(): T =
        assertIs(ContractJson.decodeFromString<ServerDialogueMessage>(assertIs<Frame.Text>(incoming.receive()).readText()))
    private class CapturingProvider : DialogueProvider {
        override val providerId = "fake"
        var last: ProviderTurnRequest? = null
        override fun capability() = ProviderCapability("fake", "capturing", ProviderAvailability.AVAILABLE)
        override suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse {
            last = request
            return ProviderTurnResponse(request.text, "ok", ByteArray(4), 24_000)
        }
    }
    private fun ByteArray.containsBytes(needle: ByteArray): Boolean = needle.isNotEmpty() && size >= needle.size &&
        (0..size - needle.size).any { start -> needle.indices.all { this[start + it] == needle[it] } }
}
