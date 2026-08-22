package com.fireprogram.speakloop.server

import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.server.config.AppConfig
import com.fireprogram.speakloop.server.provider.DialogueProvider
import com.fireprogram.speakloop.server.provider.ProviderTurnRequest
import com.fireprogram.speakloop.server.provider.ProviderTurnResponse
import com.fireprogram.speakloop.server.provider.AssessmentProvider
import com.fireprogram.speakloop.server.provider.AssessmentResponse
import com.fireprogram.speakloop.server.provider.AssessmentTurnRequest
import com.fireprogram.speakloop.server.provider.ProviderOperation
import com.fireprogram.speakloop.server.provider.ProviderPricing
import com.fireprogram.speakloop.server.provider.ProviderPreDispatchException
import com.fireprogram.speakloop.server.provider.StreamingAssessmentProvider
import com.fireprogram.speakloop.server.provider.StreamingAssessmentOpen
import com.fireprogram.speakloop.server.provider.AssessmentUpload
import com.fireprogram.speakloop.server.session.WeeklyPromptPolicy
import io.ktor.client.call.body
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.*
import java.util.concurrent.atomic.AtomicInteger
import java.security.MessageDigest
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import java.nio.file.Files

class ApiIntegrationTest {
    @TempDir lateinit var tempDir: Path

    @Test fun `degraded budget rejects a second session until Shanghai midnight`() = testApplication {
        val clock = MutableEpochClock()
        val dependencies = createDependencies(
            AppConfig(databasePath = tempDir.resolve("degraded-day.db"), fixedMonthlyCostFen = 17_500),
            clock,
            DeterministicIdGenerator(),
        )
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) } }
        val auth = paired(client, dependencies, "budget-day")
        suspend fun create() = client.post(ApiPaths.SESSION) {
            bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest())
        }
        assertEquals(HttpStatusCode.Created, create().status)
        assertEquals(HttpStatusCode.Conflict, create().status)
        clock.epochMs += 24 * 60 * 60 * 1_000L
        assertEquals(HttpStatusCode.Created, create().status)
    }

    @Test fun `CLI pairing and duplicate turn are safe and charged once`() = testApplication {
        val provider = CountingProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("test.db")), MutableEpochClock(), DeterministicIdGenerator(), listOf(provider))
        val window = dependencies.auth.openPairingWindow(replaceExisting = false)
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val paired = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pixel-1", displayName = "Pixel", pairingCode = window.pairingCode)) }
        assertEquals(HttpStatusCode.Created, paired.status)
        val auth = paired.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            sendClient(UserTextTurn(turnId = "same-turn", text = "hello"))
            receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>()
            val first = receiveServer<TurnResult>()
            sendClient(UserTextTurn(turnId = "same-turn", text = "hello"))
            val repeat = receiveServer<TurnResult>()
            assertEquals(first, repeat)
            sendClient(AckTurnResults(upToSequence = first.sequence)); receiveServer<TurnResultsAcknowledged>()
            sendClient(ReplayTurnResults(afterSequence = 0)); val unavailable = receiveServer<ResumeUnavailable>()
            assertEquals("ACKNOWLEDGED_RESULTS_CLEARED", unavailable.reason)
            sendClient(UserTextTurn(turnId = "same-turn", text = "hello"))
            assertEquals("DUPLICATE_RESULT_UNAVAILABLE", receiveServer<DialogueError>().code)
        }
        val budget = client.get(ApiPaths.BUDGET) { bearer(auth.accessToken) }.body<BudgetSnapshotV1>()
        assertEquals(1, budget.committedFen)
            assertEquals(1, provider.calls.get())
    }

    @Test fun `expired in-memory result never redispatches charged turn`() = testApplication {
        val clock = MutableEpochClock()
        val provider = CountingProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("ttl.db")), clock, DeterministicIdGenerator(), listOf(provider))
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pixel-ttl", displayName = "Pixel", pairingCode = code)) }.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(UserTextTurn(turnId = "ttl-turn", text = "hello"))
            receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>(); receiveServer<TurnResult>()
            clock.epochMs += 45_000
            sendClient(UserTextTurn(turnId = "ttl-turn", text = "hello"))
            assertEquals("DUPLICATE_RESULT_UNAVAILABLE", receiveServer<DialogueError>().code)
        }
        assertEquals(1, provider.calls.get())
    }

    @Test fun `binary audio requires exact frames and yields abstained fake feedback`() = testApplication {
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("audio.db")), MutableEpochClock(), DeterministicIdGenerator())
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pixel-audio", displayName = "Pixel", pairingCode = code)) }.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            sendClient(AudioTurnStart(turnId = "bad", kind = AudioTurnKind.CONVERSATION)); send(Frame.Binary(true, ByteArray(1)))
            assertEquals("AUDIO_FRAME_SIZE", receiveServer<DialogueError>().code)
            sendClient(AudioTurnStart(turnId = "audio", kind = AudioTurnKind.CONVERSATION)); val pcm = ByteArray(3200)
            send(Frame.Binary(true, pcm)); val sha = MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it) }
            sendClient(AudioTurnCommit(turnId = "audio", sha256 = sha, durationMs = 100))
            receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>(); val result = receiveServer<TurnResult>()
            assertEquals(PronunciationEvidenceStatus.ABSTAINED, result.feedback.pronunciationEvidence?.status)
            sendClient(AudioTurnStart(turnId = "script", kind = AudioTurnKind.SCRIPTED, referenceText = "I enjoy visiting the park", scriptedRetry = ScriptedRetryContext("audio")))
            send(Frame.Binary(true, pcm)); sendClient(AudioTurnCommit(turnId = "script", sha256 = sha, durationMs = 100))
            val scripted = receiveServer<TurnResult>()
            assertEquals(PronunciationEvidenceStatus.ABSTAINED, scripted.feedback.pronunciationEvidence?.status)
            assertEquals(1, scripted.scriptedRetryPolicy?.attemptNumber)
        }
    }

    @Test fun `session pins dialogue and assessment providers and rejects legacy conflicts`() = testApplication {
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("provider-pins.db")), MutableEpochClock(), DeterministicIdGenerator())
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pins-device", displayName = "Pixel", pairingCode = code)) }.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(providerId = "fake", dialogueProviderId = "fake", assessmentProviderId = "fake-assessment")) }.body<SessionDescriptorV1>()
        assertEquals("fake", session.providerId); assertEquals("fake", session.dialogueProviderId); assertEquals("fake-assessment", session.assessmentProviderId)
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            val ready = receiveServer<DialogueSessionReady>()
            assertEquals(session.providerId, ready.providerId); assertEquals(session.dialogueProviderId, ready.dialogueProviderId); assertEquals(session.assessmentProviderId, ready.assessmentProviderId)
        }
        val conflict = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(providerId = "fake", dialogueProviderId = "other")) }
        assertEquals(HttpStatusCode.BadRequest, conflict.status)
    }

    @Test fun `server pricing is authoritative and unknown provider is fail closed before dispatch`() = testApplication {
        val pricedDialogue = CountingProvider()
        val pricing = ProviderPricing(mapOf(("fake" to ProviderOperation.DIALOGUE) to 7L, ("fake-assessment" to ProviderOperation.SCRIPTED_ASSESSMENT) to 1L))
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("pricing.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(pricedDialogue), providerPricingOverride = pricing)
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "pricing-device")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(UserTextTurn(turnId = "priced", text = "hello")); receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>()
            assertEquals(7, receiveServer<TurnResult>().feedback.costFen)
        }
        assertEquals(7, dependencies.budget.snapshot().committedFen)
        assertEquals(1, pricedDialogue.calls.get())

    }

    @Test fun `unknown provider pricing is fail closed before dispatch or budget mutation`() = testApplication {
        val unknownDialogue = AlibabaCountingProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("unknown-pricing.db"), selectedProviderId = "alibaba"), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(unknownDialogue))
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "unknown-pricing-device")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        val before = dependencies.budget.snapshot()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(UserTextTurn(turnId = "unpriced", text = "hello")); assertEquals("PROVIDER_COST_POLICY_UNAVAILABLE", receiveServer<DialogueError>().code)
        }
        assertEquals(0, unknownDialogue.calls.get())
        val after = dependencies.budget.snapshot()
        assertEquals(before.committedFen, after.committedFen)
        assertEquals(before.reservedFen, after.reservedFen)
    }

    @Test fun `conversation and scripted audio leave no content or PCM sentinels in sqlite artifacts`() = testApplication {
        val path=tempDir.resolve("privacy-scan.db"); val dependencies=createDependencies(AppConfig(databasePath=path),MutableEpochClock(),DeterministicIdGenerator()); val code=dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }; val client=createClient { install(ContentNegotiation){json(ContractJson)}; install(WebSockets) }; val auth=client.post(ApiPaths.PAIR){contentType(ContentType.Application.Json);setBody(PairRequest(deviceId="privacy-device",displayName="Pixel",pairingCode=code))}.body<PairResponse>(); val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>()
        val pcm=ByteArray(3200){((it*73+19) and 0xff).toByte()}; val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}) { receiveServer<DialogueSessionReady>(); sendClient(AudioTurnStart(turnId="privacy-conversation",kind=AudioTurnKind.CONVERSATION)); send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="privacy-conversation",sha256=sha,durationMs=100)); receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>(); sendClient(AudioTurnStart(turnId="privacy-script",kind=AudioTurnKind.SCRIPTED,referenceText="I enjoy visiting the park",scriptedRetry=ScriptedRetryContext("privacy-conversation")));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="privacy-script",sha256=sha,durationMs=100));receiveServer<TurnResult>() }
        dependencies.database.read { c -> c.createStatement().use { s -> s.executeQuery("PRAGMA table_info(provider_dispatches)").use { cols -> while(cols.next()) assertFalse(Regex("content|reference|transcript|audio|feedback|hash|pcm|sha",RegexOption.IGNORE_CASE).containsMatchIn(cols.getString("name"))) } } }
        listOf(path,path.resolveSibling("privacy-scan.db-wal"),path.resolveSibling("privacy-scan.db-shm")).filter{java.nio.file.Files.exists(it)}.forEach { file -> val bytes=java.nio.file.Files.readAllBytes(file); listOf("I enjoy visiting the park","[local fake audio received]","Thanks for practicing. Let's continue.",sha).forEach { assertFalse(bytes.containsBytes(it.toByteArray())) }; assertFalse(bytes.containsBytes(pcm)) }
    }

    @Test fun `scripted reference mismatch is pre-provider and leaves budget unchanged`() = testApplication {
        val provider=CountingProvider(); val dependencies=createDependencies(AppConfig(databasePath=tempDir.resolve("scripted-reject.db")),MutableEpochClock(),DeterministicIdGenerator(),listOf(provider)); val code=dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }; val client=createClient { install(ContentNegotiation){json(ContractJson)};install(WebSockets) }; val auth=client.post(ApiPaths.PAIR){contentType(ContentType.Application.Json);setBody(PairRequest(deviceId="reject-device",displayName="Pixel",pairingCode=code))}.body<PairResponse>(); val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>(); val pcm=ByteArray(3200); val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}) { receiveServer<DialogueSessionReady>(); sendClient(AudioTurnStart(turnId="source-card",kind=AudioTurnKind.CONVERSATION));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="source-card",sha256=sha,durationMs=100));receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>(); val calls=provider.calls.get(); val before=dependencies.budget.snapshot(); sendClient(AudioTurnStart(turnId="bad-attempt",kind=AudioTurnKind.SCRIPTED,referenceText="I enjoy visiting the beach",scriptedRetry=ScriptedRetryContext("source-card")));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="bad-attempt",sha256=sha,durationMs=100)); val error=receiveServer<DialogueError>(); assertEquals("SCRIPTED_CARD_INVALID",error.code);assertEquals("bad-attempt",error.turnId);assertNotNull(error.scriptedRetryPolicy);assertEquals(calls,provider.calls.get());assertEquals(before.committedFen,dependencies.budget.snapshot().committedFen);assertEquals(before.reservedFen,dependencies.budget.snapshot().reservedFen) }
    }

    @Test fun `degraded second scripted attempt is pre-provider with stable budget`() = testApplication {
        val provider=CountingProvider(); val dependencies=createDependencies(AppConfig(databasePath=tempDir.resolve("degraded-script.db"),fixedMonthlyCostFen=17_500),MutableEpochClock(),DeterministicIdGenerator(),listOf(provider)); val code=dependencies.auth.openPairingWindow(false).pairingCode
        application{speakLoopModule(dependencies)}; val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)}; val auth=client.post(ApiPaths.PAIR){contentType(ContentType.Application.Json);setBody(PairRequest(deviceId="degraded-device",displayName="Pixel",pairingCode=code))}.body<PairResponse>(); val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>(); val pcm=ByteArray(3200);val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}) { receiveServer<DialogueSessionReady>(); suspend fun sendAudio(id:String,kind:AudioTurnKind,card:String?=null){sendClient(AudioTurnStart(turnId=id,kind=kind,referenceText=if(kind==AudioTurnKind.SCRIPTED)"I enjoy visiting the park" else null,scriptedRetry=card?.let(::ScriptedRetryContext)));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId=id,sha256=sha,durationMs=100))}; sendAudio("source",AudioTurnKind.CONVERSATION);receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>();sendAudio("first",AudioTurnKind.SCRIPTED,"source");val first=receiveServer<TurnResult>();assertEquals("",first.feedback.assistantReplyEn);val calls=provider.calls.get();val before=dependencies.budget.snapshot();sendAudio("second",AudioTurnKind.SCRIPTED,"source");val error=receiveServer<DialogueError>();assertEquals("SCRIPTED_ATTEMPT_LIMIT",error.code);assertEquals("second",error.turnId);assertEquals(1,error.scriptedRetryPolicy?.limit);assertEquals(calls,provider.calls.get());assertEquals(before.committedFen,dependencies.budget.snapshot().committedFen);assertEquals(before.reservedFen,dependencies.budget.snapshot().reservedFen) }
    }

    @Test fun `reconnect loses scripted offer and rejects before provider`() = testApplication {
        val provider=CountingProvider(); val dependencies=createDependencies(AppConfig(databasePath=tempDir.resolve("reconnect-offer.db")),MutableEpochClock(),DeterministicIdGenerator(),listOf(provider)); val code=dependencies.auth.openPairingWindow(false).pairingCode; application{speakLoopModule(dependencies)}; val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)}; val auth=client.post(ApiPaths.PAIR){contentType(ContentType.Application.Json);setBody(PairRequest(deviceId="reconnect-device",displayName="Pixel",pairingCode=code))}.body<PairResponse>(); val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>(); val pcm=ByteArray(3200);val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>();sendClient(AudioTurnStart(turnId="source",kind=AudioTurnKind.CONVERSATION));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="source",sha256=sha,durationMs=100));receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>()}; val calls=provider.calls.get();val before=dependencies.budget.snapshot()
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>();sendClient(AudioTurnStart(turnId="reconnect-attempt",kind=AudioTurnKind.SCRIPTED,referenceText="I enjoy visiting the park",scriptedRetry=ScriptedRetryContext("source")));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="reconnect-attempt",sha256=sha,durationMs=100));val error=receiveServer<DialogueError>();assertEquals("SCRIPTED_CARD_INVALID",error.code);assertEquals("reconnect-attempt",error.turnId);assertNotNull(error.scriptedRetryPolicy)};assertEquals(calls,provider.calls.get());assertEquals(before.committedFen,dependencies.budget.snapshot().committedFen)
    }

    @Test fun `scripted pre-dispatch assessment retry reuses ordinal and no extra slot`() = testApplication {
        val dialogue = CountingProvider(); val assessment = PreDispatchFlakyAssessmentProvider()
        val deps=createDependencies(AppConfig(databasePath=tempDir.resolve("scripted-flaky.db")),MutableEpochClock(),DeterministicIdGenerator(),providerOverrides=listOf(dialogue),assessmentProviderOverrides=listOf(assessment)); val code=deps.auth.openPairingWindow(false).pairingCode; application{speakLoopModule(deps)}; val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)}; val auth=client.post(ApiPaths.PAIR){contentType(ContentType.Application.Json);setBody(PairRequest(deviceId="flaky-device",displayName="Pixel",pairingCode=code))}.body<PairResponse>(); val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>(); val pcm=ByteArray(3200);val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>(); suspend fun sendA(id:String,kind:AudioTurnKind,card:String?=null){sendClient(AudioTurnStart(turnId=id,kind=kind,referenceText=if(kind==AudioTurnKind.SCRIPTED)"I enjoy visiting the park" else null,scriptedRetry=card?.let(::ScriptedRetryContext)));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId=id,sha256=sha,durationMs=100))};sendA("source",AudioTurnKind.CONVERSATION);receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>();sendA("retry",AudioTurnKind.SCRIPTED,"source");val failed=receiveServer<DialogueError>();assertEquals("ASSESSMENT_FAILED",failed.code);assertEquals("retry",failed.turnId);assertEquals(1,failed.scriptedRetryPolicy?.attemptNumber);assertTrue(failed.message.contains("before dispatch"));assertEquals("RELEASED",deps.database.read{c->c.createStatement().use{s->s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='retry'").use{r->r.next();r.getString(1)}}});sendA("retry",AudioTurnKind.SCRIPTED,"source");val result=receiveServer<TurnResult>();assertEquals(1,result.scriptedRetryPolicy?.attemptNumber);assertEquals(1,result.scriptedRetryPolicy?.used);assertEquals("fake-assessment",result.feedback.providerId);assertEquals("",result.feedback.assistantReplyEn);assertEquals(1, result.feedback.costFen, "remote assessment payload cannot set the charge")};assertEquals(1,dialogue.calls.get());assertEquals(2,assessment.calls.get());assertEquals(2,deps.budget.snapshot().committedFen);assertEquals("SETTLED",deps.database.read{c->c.createStatement().use{s->s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='retry'").use{r->r.next();r.getString(1)}}})
    }

    @Test fun `generic scripted assessment failure is uncertain and cannot redispatch same id`() = testApplication {
        val dialogue = CountingProvider(); val assessment = FlakyAssessmentProvider()
        val deps=createDependencies(AppConfig(databasePath=tempDir.resolve("scripted-uncertain.db")),MutableEpochClock(),DeterministicIdGenerator(),providerOverrides=listOf(dialogue),assessmentProviderOverrides=listOf(assessment)); application{speakLoopModule(deps)}; val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)}; val auth=paired(client,deps,"scripted-uncertain"); val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>(); val pcm=ByteArray(3200);val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>(); suspend fun sendA(id:String,kind:AudioTurnKind,card:String?=null){sendClient(AudioTurnStart(turnId=id,kind=kind,referenceText=if(kind==AudioTurnKind.SCRIPTED)"I enjoy visiting the park" else null,scriptedRetry=card?.let(::ScriptedRetryContext)));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId=id,sha256=sha,durationMs=100))};sendA("source",AudioTurnKind.CONVERSATION);receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>();val before=deps.budget.snapshot();sendA("uncertain",AudioTurnKind.SCRIPTED,"source");val first=withTimeout(2_000){receiveServer<DialogueError>()};assertEquals("ASSESSMENT_FAILED",first.code);assertFalse(first.message.contains("retry the same turn"));assertEquals("UNCERTAIN",deps.database.read{c->c.createStatement().use{s->s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='uncertain'").use{r->r.next();r.getString(1)}}});sendA("uncertain",AudioTurnKind.SCRIPTED,"source");assertEquals("DUPLICATE_RESULT_UNAVAILABLE",withTimeout(2_000){receiveServer<DialogueError>()}.code);assertEquals(1,deps.providerDispatches.policyForCard(session.sessionId,"source","uncertain").used);assertEquals(before.committedFen,deps.budget.snapshot().committedFen)}
        assertEquals(1,dialogue.calls.get());assertEquals(1,assessment.calls.get())
    }

    @Test fun `scripted charge failure does not redispatch same assessment attempt`() = testApplication {
        val dialogue=CountingProvider(); val assessment=CountingAssessmentProvider(); lateinit var deps:AppDependencies; deps=createDependencies(AppConfig(databasePath=tempDir.resolve("scripted-charge.db")),MutableEpochClock(),DeterministicIdGenerator(),providerOverrides=listOf(dialogue),chargeTurnOverride={s,t,a->if(t=="script-charge") error("charge") else deps.sessions.chargeTurn(s,t,a)},assessmentProviderOverrides=listOf(assessment)); val code=deps.auth.openPairingWindow(false).pairingCode; application{speakLoopModule(deps)}; val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)}; val auth=client.post(ApiPaths.PAIR){contentType(ContentType.Application.Json);setBody(PairRequest(deviceId="charge-script-device",displayName="Pixel",pairingCode=code))}.body<PairResponse>(); val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>(); val pcm=ByteArray(3200);val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>(); suspend fun sendA(id:String,kind:AudioTurnKind,card:String?=null){sendClient(AudioTurnStart(turnId=id,kind=kind,referenceText=if(kind==AudioTurnKind.SCRIPTED)"I enjoy visiting the park" else null,scriptedRetry=card?.let(::ScriptedRetryContext)));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId=id,sha256=sha,durationMs=100))};sendA("source",AudioTurnKind.CONVERSATION);receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>();sendA("script-charge",AudioTurnKind.SCRIPTED,"source");val error=receiveServer<DialogueError>();assertEquals("TURN_CHARGE_FAILED",error.code);assertEquals("script-charge",error.turnId);assertEquals(1,error.scriptedRetryPolicy?.used);sendA("script-charge",AudioTurnKind.SCRIPTED,"source");assertEquals("DUPLICATE_RESULT_UNAVAILABLE",receiveServer<DialogueError>().code)}
        assertEquals(1,dialogue.calls.get()); assertEquals(1,assessment.calls.get())
    }

    @Test fun `normal fourth scripted attempt is pre-assessment with exhausted policy`() = testApplication {
        val dialogue=CountingProvider(); val assessment=CountingAssessmentProvider();val deps=createDependencies(AppConfig(databasePath=tempDir.resolve("normal-fourth.db")),MutableEpochClock(),DeterministicIdGenerator(),providerOverrides=listOf(dialogue),assessmentProviderOverrides=listOf(assessment));application{speakLoopModule(deps)};val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)};val auth=paired(client,deps,"normal-fourth");val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>();val pcm=ByteArray(3200);val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>();suspend fun sendA(id:String,kind:AudioTurnKind,card:String?=null){sendClient(AudioTurnStart(turnId=id,kind=kind,referenceText=if(kind==AudioTurnKind.SCRIPTED)"I enjoy visiting the park" else null,scriptedRetry=card?.let(::ScriptedRetryContext)));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId=id,sha256=sha,durationMs=100))};sendA("source",AudioTurnKind.CONVERSATION);repeat(4){receiveServer<ServerDialogueMessage>()};repeat(3){n->sendA("try-$n",AudioTurnKind.SCRIPTED,"source");val result=receiveServer<TurnResult>();assertEquals("",result.feedback.assistantReplyEn)};val dialogueCalls=dialogue.calls.get();val assessmentCalls=assessment.calls.get();val budget=deps.budget.snapshot();sendA("fourth",AudioTurnKind.SCRIPTED,"source");val e=receiveServer<DialogueError>();assertEquals("SCRIPTED_ATTEMPT_LIMIT",e.code);assertEquals("fourth",e.turnId);assertEquals(3,e.scriptedRetryPolicy?.used);assertEquals(0,e.scriptedRetryPolicy?.remaining);assertEquals(dialogueCalls,dialogue.calls.get());assertEquals(assessmentCalls,assessment.calls.get());assertEquals(budget.committedFen,deps.budget.snapshot().committedFen)}
    }

    @Test fun `cross session card is rejected before provider and budget mutation`() = testApplication {
        val provider=CountingProvider();val deps=createDependencies(AppConfig(databasePath=tempDir.resolve("cross-session-ws.db")),MutableEpochClock(),DeterministicIdGenerator(),listOf(provider));application{speakLoopModule(deps)};val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)};val auth=paired(client,deps,"cross-session");val a=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>();val pcm=ByteArray(3200);val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        client.webSocket(request={url(a.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>();sendClient(AudioTurnStart(turnId="a-card",kind=AudioTurnKind.CONVERSATION));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="a-card",sha256=sha,durationMs=100));receiveServer<AsrFinal>();receiveServer<AssistantTextDelta>();receiveServer<AssistantAudioChunk>();receiveServer<TurnResult>()};assertEquals(HttpStatusCode.OK,client.delete("${ApiPaths.SESSION}/${a.sessionId}"){bearer(auth.accessToken)}.status)
        val b=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest())}.body<SessionDescriptorV1>();val calls=provider.calls.get();val before=deps.budget.snapshot();client.webSocket(request={url(b.controlWsPath);bearer(auth.accessToken)}){receiveServer<DialogueSessionReady>();sendClient(AudioTurnStart(turnId="b-attempt",kind=AudioTurnKind.SCRIPTED,referenceText="I enjoy visiting the park",scriptedRetry=ScriptedRetryContext("a-card")));send(Frame.Binary(true,pcm));sendClient(AudioTurnCommit(turnId="b-attempt",sha256=sha,durationMs=100));val error=receiveServer<DialogueError>();assertEquals("SCRIPTED_CARD_INVALID",error.code);assertEquals("b-attempt",error.turnId);assertNotNull(error.scriptedRetryPolicy)};assertEquals(calls,provider.calls.get());assertEquals(before.committedFen,deps.budget.snapshot().committedFen);assertEquals(before.reservedFen,deps.budget.snapshot().reservedFen)
    }

    @Test fun `oversized practice frame clears active turn so a new turn can complete`() = testApplication {
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("oversized-practice.db")), MutableEpochClock(), DeterministicIdGenerator())
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pixel-oversized", displayName = "Pixel", pairingCode = code)) }.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            sendClient(AudioTurnStart(turnId = "old", kind = AudioTurnKind.CONVERSATION)); send(Frame.Binary(true, ByteArray(32 * 1024 + 1)))
            assertEquals("AUDIO_FRAME_TOO_LARGE", receiveServer<DialogueError>().code)
            val pcm = ByteArray(3200); val sha = MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it) }
            sendClient(AudioTurnStart(turnId = "new", kind = AudioTurnKind.CONVERSATION)); send(Frame.Binary(true, pcm)); sendClient(AudioTurnCommit(turnId = "new", sha256 = sha, durationMs = 100))
            receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>(); receiveServer<TurnResult>()
        }
    }

    @Test fun `weekly chunks dispatch assessment only and never emit assistant output`() = testApplication {
        val dialogue = CountingProvider(); val assessment = CountingAssessmentProvider()
        val databasePath = tempDir.resolve("weekly.db")
        val dependencies = createDependencies(AppConfig(databasePath = databasePath), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pixel-weekly", displayName = "Pixel", pairingCode = code)) }.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        assertEquals(SessionPurpose.WEEKLY, session.purpose)
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            val pcm = ByteArray(3200); val sha = MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it) }
            sendClient(AudioTurnStart(turnId = "reading", kind = AudioTurnKind.WEEKLY_READING, referenceText = "I usually plan my week", weekly = WeeklyAssessmentContext("weekly-reading-anchor", 1, WeeklyAssessmentSegment.READING, 0, 0)))
            repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId = "reading", sha256 = MessageDigest.getInstance("SHA-256").digest(ByteArray(3200*120)).joinToString("") { "%02x".format(it) }, durationMs = 12_000))
            val accepted=receiveServer<WeeklyChunkAccepted>(); assertEquals(12_000,accepted.cumulativeMs)
        }
        assertEquals(0, dialogue.calls.get())
        assertEquals(1, assessment.calls.get())
        assertEquals(1, dependencies.budget.snapshot().committedFen)
        // A weekly run may pass PCM/reference/hash to the pinned provider, but the
        // durable DB and its SQLite sidecars must remain content-free.
        val weeklySha = MessageDigest.getInstance("SHA-256").digest(ByteArray(3200 * 120)).joinToString("") { "%02x".format(it) }
        val sentinels = listOf("I usually plan my week", weeklySha, "weekly-transcript-sentinel").map(String::toByteArray)
        listOf(databasePath, databasePath.resolveSibling("weekly.db-wal"), databasePath.resolveSibling("weekly.db-shm"))
            .filter(Files::exists).forEach { artifact ->
                val bytes = Files.readAllBytes(artifact)
                sentinels.forEach { sentinel -> assertFalse(bytes.containsBytes(sentinel), "weekly content leaked to $artifact") }
            }
    }

    @Test fun `weekly full run dispatches fifteen assessment chunks charges fifteen and replays final`() = testApplication {
        val dialogue = CountingProvider(); val assessment = CountingAssessmentProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-full.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-full")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200); val all = ByteArray(3200 * 120); val sha = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            suspend fun chunk(index: Int, segment: WeeklyAssessmentSegment) {
                val reading = segment == WeeklyAssessmentSegment.READING
                val context = WeeklyAssessmentContext(if (reading) WeeklyPromptPolicy.READING_ID else "weekly-free-routine-a", 1, segment, if (reading) 0 else 1, if (reading) index else index - 5)
                sendClient(AudioTurnStart(turnId = "weekly-$index", kind = if (reading) AudioTurnKind.WEEKLY_READING else AudioTurnKind.WEEKLY_FREE_SPEECH, referenceText = if (reading) WeeklyPromptPolicy.readingSlice(index) else null, weekly = context))
                repeat(120) { send(Frame.Binary(true, pcm)) }
                sendClient(AudioTurnCommit(turnId = "weekly-$index", sha256 = sha, durationMs = 12_000))
                assertEquals("weekly-$index", receiveServer<WeeklyChunkAccepted>().turnId)
            }
            repeat(5) { chunk(it, WeeklyAssessmentSegment.READING) }; repeat(10) { chunk(it + 5, WeeklyAssessmentSegment.FREE_SPEECH) }
            sendClient(CompleteWeeklyAssessment(runId = "weekly-run")); val first = receiveServer<WeeklyAssessmentResult>(); assertEquals(WeeklyAssessmentStatus.ABSTAINED, first.evaluation.status)
            sendClient(CompleteWeeklyAssessment(runId = "weekly-run")); assertEquals(first, receiveServer<WeeklyAssessmentResult>())
        }
        assertEquals(0, dialogue.calls.get()); assertEquals(15, assessment.calls.get()); assertEquals(15, dependencies.budget.snapshot().committedFen)
    }

    @Test fun `weekly streaming opens before ready writes owned frames and settles once`() = testApplication {
        val streaming = StreamingFixture()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-stream.db")), MutableEpochClock(), DeterministicIdGenerator(), assessmentProviderOverrides = listOf(streaming))
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-stream")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200) { 7 }; val all = ByteArray(3200 * 120) { 7 }; val sha = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
            sendClient(AudioTurnStart(turnId = "stream", kind = AudioTurnKind.WEEKLY_READING, referenceText = WeeklyPromptPolicy.readingSlice(0), weekly = context, captureGeneration = 9))
            assertEquals(9, receiveServer<AudioTurnReady>().captureGeneration)
            assertEquals(1, streaming.opens.get(), "provider open is before ready")
            repeat(120) { send(Frame.Binary(true, pcm)) }
            sendClient(AudioTurnCommit(turnId = "stream", sha256 = sha, durationMs = 12_000))
            assertEquals("stream", receiveServer<WeeklyChunkAccepted>().turnId)
        }
        assertEquals(1, streaming.opens.get()); assertEquals(1, streaming.finishes.get()); assertEquals(0, streaming.aborts.get())
        assertEquals(120, streaming.snapshots.size); assertTrue(streaming.snapshots.all { it.contentEquals(pcm) })
        assertTrue(streaming.references.all { it.all { byte -> byte == 0.toByte() } }, "route-owned copies are wiped after synchronous write")
        assertEquals(1, dependencies.budget.snapshot().committedFen)
    }

    @Test fun `weekly streaming predispatch releases while write failure stays uncertain`() = testApplication {
        val streaming = StreamingFixture(failOpenPreDispatch = true)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-stream-fail.db")), MutableEpochClock(), DeterministicIdGenerator(), assessmentProviderOverrides = listOf(streaming))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-stream-fail"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
            sendClient(AudioTurnStart(turnId="pre", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context))
            assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        val preState = dependencies.database.read { c -> c.prepareStatement("SELECT state FROM provider_cost_liabilities WHERE request_id='pre'").use { s -> s.executeQuery().use { r -> r.next(); r.getString(1) } } }
        assertEquals("RELEASED", preState)
    }

    @Test fun `weekly streaming write failure aborts once and stays uncertain`() = testApplication {
        val streaming = StreamingFixture(failWrite = true)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-stream-write.db")), MutableEpochClock(), DeterministicIdGenerator(), assessmentProviderOverrides = listOf(streaming))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-stream-write"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
            sendClient(AudioTurnStart(turnId="write", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context)); receiveServer<AudioTurnReady>()
            send(Frame.Binary(true, ByteArray(3200) { 1 })); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
            sendClient(AudioTurnStart(turnId="write", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context))
            assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        assertEquals(1, streaming.opens.get()); assertEquals(1, streaming.aborts.get()); assertEquals(0, streaming.finishes.get())
        val state = dependencies.database.read { c -> c.prepareStatement("SELECT state FROM provider_cost_liabilities WHERE request_id='write'").use { s -> s.executeQuery().use { r -> r.next(); r.getString(1) } } }
        assertEquals("UNCERTAIN", state)
    }

    @Test fun `weekly streaming finish timeout is uncertain and cannot reopen`() = testApplication {
        val streaming = StreamingFixture(hangFinish = true)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-stream-finish-timeout.db")), MutableEpochClock(), DeterministicIdGenerator(), assessmentProviderOverrides = listOf(streaming))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-stream-finish-timeout"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm=ByteArray(3200){4};val all=ByteArray(3200*120){4};val sha=MessageDigest.getInstance("SHA-256").digest(all).joinToString(""){"%02x".format(it)}
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>();val context=WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID,1,WeeklyAssessmentSegment.READING,0,0)
            sendClient(AudioTurnStart(turnId="finish-timeout",kind=AudioTurnKind.WEEKLY_READING,referenceText=WeeklyPromptPolicy.readingSlice(0),weekly=context));receiveServer<AudioTurnReady>()
            repeat(120){send(Frame.Binary(true,pcm))};sendClient(AudioTurnCommit(turnId="finish-timeout",sha256=sha,durationMs=12_000))
            assertEquals("WEEKLY_INVALID",withTimeout(5_000){receiveServer<DialogueError>()}.code)
            sendClient(AudioTurnStart(turnId="finish-timeout",kind=AudioTurnKind.WEEKLY_READING,referenceText=WeeklyPromptPolicy.readingSlice(0),weekly=context))
            assertEquals("WEEKLY_INVALID",receiveServer<DialogueError>().code)
        }
        assertEquals(1,streaming.opens.get());assertEquals(1,streaming.finishes.get());assertEquals(1,streaming.aborts.get())
        val state=dependencies.database.read{c->c.prepareStatement("SELECT state FROM provider_cost_liabilities WHERE request_id='finish-timeout'").use{s->s.executeQuery().use{r->r.next();r.getString(1)}}}
        assertEquals("UNCERTAIN",state)
    }

    @Test fun `weekly invalid frozen context never opens streaming provider`() = testApplication {
        val streaming=StreamingFixture();val dependencies=createDependencies(AppConfig(databasePath=tempDir.resolve("weekly-stream-order.db")),MutableEpochClock(),DeterministicIdGenerator(),assessmentProviderOverrides=listOf(streaming))
        application{speakLoopModule(dependencies)};val client=createClient{install(ContentNegotiation){json(ContractJson)};install(WebSockets)};val auth=paired(client,dependencies,"weekly-stream-order");val session=client.post(ApiPaths.SESSION){bearer(auth.accessToken);contentType(ContentType.Application.Json);setBody(CreateSessionRequest(purpose=SessionPurpose.WEEKLY))}.body<SessionDescriptorV1>()
        client.webSocket(request={url(session.controlWsPath);bearer(auth.accessToken)}){
            receiveServer<DialogueSessionReady>();val context=WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID,1,WeeklyAssessmentSegment.READING,0,0)
            sendClient(AudioTurnStart(turnId="bad-context",kind=AudioTurnKind.WEEKLY_READING,referenceText="This is not frozen",weekly=context))
            assertEquals("WEEKLY_INVALID",receiveServer<DialogueError>().code)
        }
        assertEquals(0,streaming.opens.get())
        val count=dependencies.database.read{c->c.prepareStatement("SELECT COUNT(*) FROM provider_cost_liabilities WHERE request_id='bad-context'").use{s->s.executeQuery().use{r->r.next();r.getInt(1)}}}
        assertEquals(0,count)
    }

    @Test fun `weekly streaming disconnect aborts exact upload and preserves liability`() = testApplication {
        val streaming = StreamingFixture()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-stream-disconnect.db")), MutableEpochClock(), DeterministicIdGenerator(), assessmentProviderOverrides = listOf(streaming))
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-stream-disconnect")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
            sendClient(AudioTurnStart(turnId="disconnect", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context))
            receiveServer<AudioTurnReady>()
            send(Frame.Binary(true, ByteArray(3200) { 3 }))
        }
        withTimeout(2_000) { streaming.abortObserved.await() }
        assertEquals(1, streaming.opens.get())
        assertEquals(1, streaming.aborts.get())
        assertEquals(0, streaming.finishes.get())
        val state = dependencies.database.read { c -> c.prepareStatement("SELECT state FROM provider_cost_liabilities WHERE request_id='disconnect'").use { s -> s.executeQuery().use { r -> r.next(); r.getString(1) } } }
        assertEquals("UNCERTAIN", state)
    }

    @Test fun `weekly charge failure invalidates without redispatch`() = testApplication {
        val dialogue = CountingProvider(); val assessment = CountingAssessmentProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-charge.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment), chargeTurnOverride = { _, _, _ -> error("charge unavailable") })
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }; val auth = paired(client, dependencies, "weekly-charge")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200) { 0x5a }; val all = ByteArray(3200 * 120) { 0x5a }; val sha = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
            sendClient(AudioTurnStart(turnId = "weekly-charge", kind = AudioTurnKind.WEEKLY_READING, referenceText = WeeklyPromptPolicy.readingSlice(0), weekly = context)); repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId = "weekly-charge", sha256 = sha, durationMs = 12_000))
            assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
            sendClient(CompleteWeeklyAssessment(runId = "run")); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        assertEquals(1, assessment.calls.get()); assertEquals(0, dialogue.calls.get()); assertEquals(0, dependencies.budget.snapshot().committedFen)
    }

    @Test fun `weekly assessment retries once with the same request and charges only after success`() = testApplication {
        val dialogue = CountingProvider(); val assessment = WeeklyFlakyAssessmentProvider(failAll = false, firstFailurePreDispatch = true)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-retry.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-retry"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200); val all = ByteArray(3200 * 120); val sha = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
            sendClient(AudioTurnStart(turnId="retry", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context)); repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId="retry", sha256=sha, durationMs=12_000))
            assertEquals("retry", receiveServer<WeeklyChunkAccepted>().turnId)
        }
        assertEquals(2, assessment.calls.get()); assertEquals(0, dialogue.calls.get()); assertEquals(1, dependencies.budget.snapshot().committedFen)
        assertEquals(listOf("retry", "retry"), assessment.turnIds); assertEquals(1, assessment.pcmSnapshots.distinct().size); assertEquals(listOf(WeeklyPromptPolicy.readingSlice(0)), assessment.references.distinct())
    }

    @Test fun `weekly two assessment failures invalidate and block all later dispatch`() = testApplication {
        val dialogue = CountingProvider(); val assessment = WeeklyFlakyAssessmentProvider(failAll = true, firstFailurePreDispatch = false)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-fail-twice.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-fail-twice"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200); val all = ByteArray(3200 * 120); val sha = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }; val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(AudioTurnStart(turnId="fail", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context)); repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId="fail", sha256=sha, durationMs=12_000)); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
            sendClient(AudioTurnStart(turnId="later", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context)); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
            sendClient(CompleteWeeklyAssessment(runId="failed-run")); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        assertEquals(1, assessment.calls.get()); assertEquals(0, dialogue.calls.get()); assertEquals(0, dependencies.budget.snapshot().committedFen)
        assertEquals("UNCERTAIN", dependencies.database.read { c -> c.createStatement().use { s -> s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='fail'").use { r -> r.next(); r.getString(1) } } })
    }

    @Test fun `weekly accepted replay cannot dispatch or mutate charge after malicious binary and commit`() = testApplication {
        val dialogue = CountingProvider(); val assessment = CountingAssessmentProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-replay-attack.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-replay-attack"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200); val all = ByteArray(3200 * 120); val sha = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }; val start = AudioTurnStart(turnId="accepted", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0))
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(start); repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId="accepted", sha256=sha, durationMs=12_000)); val accepted = receiveServer<WeeklyChunkAccepted>()
            sendClient(start); assertEquals(accepted, receiveServer<WeeklyChunkAccepted>())
            send(Frame.Binary(true, pcm)); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
            sendClient(AudioTurnCommit(turnId="accepted", sha256=sha, durationMs=12_000)); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        assertEquals(1, assessment.calls.get()); assertEquals(0, dialogue.calls.get()); assertEquals(1, dependencies.budget.snapshot().committedFen)
    }

    @Test fun `an old weekly replay injected while a newer chunk is pending is invalidated before provider dispatch`() = testApplication {
        val dialogue = CountingProvider(); val assessment = CountingAssessmentProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-pending-replay.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-pending-replay"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200); val sha = MessageDigest.getInstance("SHA-256").digest(ByteArray(3200 * 120)).joinToString("") { "%02x".format(it) }
        val first = AudioTurnStart(turnId = "old", kind = AudioTurnKind.WEEKLY_READING, referenceText = WeeklyPromptPolicy.readingSlice(0), weekly = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0))
        val newer = AudioTurnStart(turnId = "new", kind = AudioTurnKind.WEEKLY_READING, referenceText = WeeklyPromptPolicy.readingSlice(1), weekly = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 1))
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(first); repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId = "old", sha256 = sha, durationMs = 12_000)); receiveServer<WeeklyChunkAccepted>()
            sendClient(newer)
            sendClient(first); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        assertEquals(1, assessment.calls.get()); assertEquals(0, dialogue.calls.get()); assertEquals(1, dependencies.budget.snapshot().committedFen)
    }

    @Test fun `weekly absolute collection deadline blocks retry and wipes handed off PCM`() = testApplication {
        val clock = MutableEpochClock(1_000); val dialogue = CountingProvider(); val assessment = DeadlineAdvancingAssessmentProvider(clock)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-deadline.db")), clock, DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-deadline"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200) { 0x5a }; val all = ByteArray(3200 * 120) { 0x5a }; val sha = MessageDigest.getInstance("SHA-256").digest(all).joinToString("") { "%02x".format(it) }; val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(AudioTurnStart(turnId="deadline", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context)); repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId="deadline", sha256=sha, durationMs=12_000)); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        assertEquals(1, assessment.calls.get(), "deadline is absolute, so no second retry starts")
        assertEquals(0, dialogue.calls.get()); assertEquals(0, dependencies.budget.snapshot().committedFen); assertTrue(requireNotNull(assessment.handedOff).all { it == 0.toByte() })
    }

    @Test fun `weekly known pre-dispatch failures release liability while generic failure stays conservative`() = testApplication {
        val dialogue = CountingProvider(); val assessment = PreDispatchWeeklyAssessmentProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-pre-dispatch.db")), MutableEpochClock(), DeterministicIdGenerator(), providerOverrides = listOf(dialogue), assessmentProviderOverrides = listOf(assessment))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "weekly-pre-dispatch"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        val pcm = ByteArray(3200); val sha = MessageDigest.getInstance("SHA-256").digest(ByteArray(3200 * 120)).joinToString("") { "%02x".format(it) }; val context = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, 0)
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(AudioTurnStart(turnId="pre", kind=AudioTurnKind.WEEKLY_READING, referenceText=WeeklyPromptPolicy.readingSlice(0), weekly=context)); repeat(120) { send(Frame.Binary(true, pcm)) }; sendClient(AudioTurnCommit(turnId="pre", sha256=sha, durationMs=12_000)); assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
        assertEquals(2, assessment.calls.get())
        assertEquals("RELEASED", dependencies.database.read { c -> c.createStatement().use { s -> s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='pre'").use { r -> r.next(); r.getString(1) } } })
        assertEquals(0, dependencies.budget.snapshot().committedFen)
    }

    @Test fun `weekly malformed frame invalidates and clears the active run`() = testApplication {
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-frame.db")), MutableEpochClock(), DeterministicIdGenerator())
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pixel-frame", displayName = "Pixel", pairingCode = code)) }.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            val start = AudioTurnStart(turnId = "reading", kind = AudioTurnKind.WEEKLY_READING, referenceText = "I usually plan my week", weekly = WeeklyAssessmentContext("weekly-reading-anchor", 1, WeeklyAssessmentSegment.READING, 0, 0))
            sendClient(start); send(Frame.Binary(true, ByteArray(1)))
            assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
            sendClient(start)
            assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
    }

    @Test fun `weekly malformed json invalidates the run`() = testApplication {
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("weekly-json.db")), MutableEpochClock(), DeterministicIdGenerator())
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = "pixel-json", displayName = "Pixel", pairingCode = code)) }.body<PairResponse>()
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest(purpose = SessionPurpose.WEEKLY)) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); send(Frame.Text("{"))
            assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
            sendClient(AudioTurnStart(turnId = "reading", kind = AudioTurnKind.WEEKLY_READING, referenceText = "I usually plan my week", weekly = WeeklyAssessmentContext("weekly-reading-anchor", 1, WeeklyAssessmentSegment.READING, 0, 0)))
            assertEquals("WEEKLY_INVALID", receiveServer<DialogueError>().code)
        }
    }

    @Test fun `audio pre-dispatch provider failure retries same turn id and settles once`() = testApplication {
        val provider = PreDispatchFlakyProvider(failFirst = true)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("audio-retry.db")), MutableEpochClock(), DeterministicIdGenerator(), listOf(provider))
        application { speakLoopModule(dependencies) }
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "retry")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>()
            sendAudio("retry-audio"); val failure=withTimeout(2_000) { receiveServer<DialogueError>() };assertEquals("PROVIDER_TURN_FAILED",failure.code);assertTrue(failure.message.contains("before dispatch"));assertEquals("RELEASED",dependencies.database.read{c->c.createStatement().use{s->s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='retry-audio'").use{r->r.next();r.getString(1)}}})
            sendAudio("retry-audio"); receiveServer<AsrFinal>(); receiveServer<AssistantTextDelta>(); receiveServer<AssistantAudioChunk>(); withTimeout(2_000) { receiveServer<TurnResult>() }
        }
        assertEquals(2, provider.calls.get())
        val budget = client.get(ApiPaths.BUDGET) { bearer(auth.accessToken) }.body<BudgetSnapshotV1>()
        assertEquals(1, budget.committedFen)
        assertEquals("SETTLED",dependencies.database.read{c->c.createStatement().use{s->s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='retry-audio'").use{r->r.next();r.getString(1)}}})
    }

    @Test fun `generic dialogue provider failure is uncertain and cannot redispatch same id`() = testApplication {
        val provider = FlakyProvider(failFirst = true)
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("dialogue-uncertain.db")), MutableEpochClock(), DeterministicIdGenerator(), listOf(provider))
        application { speakLoopModule(dependencies) }; val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        val auth = paired(client, dependencies, "dialogue-uncertain"); val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); val before=dependencies.budget.snapshot(); sendAudio("uncertain"); val first=withTimeout(2_000){receiveServer<DialogueError>()};assertEquals("PROVIDER_TURN_FAILED",first.code);assertFalse(first.message.contains("retry the same turn"));assertEquals("UNCERTAIN",dependencies.database.read{c->c.createStatement().use{s->s.executeQuery("SELECT state FROM provider_cost_liabilities WHERE request_id='uncertain'").use{r->r.next();r.getString(1)}}});sendAudio("uncertain");assertEquals("DUPLICATE_RESULT_UNAVAILABLE",withTimeout(2_000){receiveServer<DialogueError>()}.code);assertEquals(before.committedFen,dependencies.budget.snapshot().committedFen)
        }
        assertEquals(1, provider.calls.get())
    }

    @Test fun `charge failure after provider response never redispatches same turn`() = testApplication {
        val provider = CountingProvider()
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("charge-fail.db")), MutableEpochClock(), DeterministicIdGenerator(), listOf(provider),
            chargeTurnOverride = { _, _, _ -> error("ledger unavailable") })
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        application { speakLoopModule(dependencies) }
        val auth = paired(client, dependencies, "charge")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(UserTextTurn(turnId = "charge-turn", text = "hello"))
            assertEquals("TURN_CHARGE_FAILED", withTimeout(2_000) { receiveServer<DialogueError>() }.code)
            sendClient(UserTextTurn(turnId = "charge-turn", text = "hello"))
            assertEquals("DUPLICATE_RESULT_UNAVAILABLE", withTimeout(2_000) { receiveServer<DialogueError>() }.code)
        }
        assertEquals(1, provider.calls.get())
    }

    @Test fun `disconnect clears active audio before next connection`() = testApplication {
        val dependencies = createDependencies(AppConfig(databasePath = tempDir.resolve("disconnect-audio.db")), MutableEpochClock(), DeterministicIdGenerator())
        val client = createClient { install(ContentNegotiation) { json(ContractJson) }; install(WebSockets) }
        application { speakLoopModule(dependencies) }
        val auth = paired(client, dependencies, "disconnect")
        val session = client.post(ApiPaths.SESSION) { bearer(auth.accessToken); contentType(ContentType.Application.Json); setBody(CreateSessionRequest()) }.body<SessionDescriptorV1>()
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); sendClient(AudioTurnStart(turnId = "leaked", kind = AudioTurnKind.CONVERSATION)); send(Frame.Binary(true, ByteArray(3200)))
        }
        client.webSocket(request = { url(session.controlWsPath); bearer(auth.accessToken) }) {
            receiveServer<DialogueSessionReady>(); send(Frame.Binary(true, ByteArray(3200)))
            assertEquals("AUDIO_TURN_MISSING", withTimeout(2_000) { receiveServer<DialogueError>() }.code)
        }
    }

    private suspend fun DefaultClientWebSocketSession.sendAudio(turnId: String) {
        val pcm = ByteArray(3200); val sha = MessageDigest.getInstance("SHA-256").digest(pcm).joinToString("") { "%02x".format(it) }
        sendClient(AudioTurnStart(turnId = turnId, kind = AudioTurnKind.CONVERSATION)); send(Frame.Binary(true, pcm)); sendClient(AudioTurnCommit(turnId = turnId, sha256 = sha, durationMs = 100))
    }
    private suspend fun paired(client: io.ktor.client.HttpClient, dependencies: AppDependencies, deviceId: String): PairResponse {
        val code = dependencies.auth.openPairingWindow(false).pairingCode
        return client.post(ApiPaths.PAIR) { contentType(ContentType.Application.Json); setBody(PairRequest(deviceId = deviceId, displayName = "Pixel", pairingCode = code)) }.body()
    }

    private fun HttpRequestBuilder.bearer(token: String) { header(HttpHeaders.Authorization, "Bearer $token") }
    private suspend fun DefaultClientWebSocketSession.sendClient(message: ClientDialogueMessage) = send(Frame.Text(ContractJson.encodeToString<ClientDialogueMessage>(message)))
    private suspend inline fun <reified T : ServerDialogueMessage> DefaultClientWebSocketSession.receiveServer(): T {
        while (true) {
            val frame = assertIs<Frame.Text>(incoming.receive())
            val message = ContractJson.decodeFromString<ServerDialogueMessage>(frame.readText())
            if (message is AudioTurnReady && T::class != AudioTurnReady::class) continue
            return assertIs(message)
        }
    }

    private open class CountingProvider : DialogueProvider {
        val calls = AtomicInteger()
        open override val providerId = "fake"
        override fun capability() = ProviderCapability("fake", "counting", ProviderAvailability.AVAILABLE)
        override suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse {
            calls.incrementAndGet()
            return ProviderTurnResponse(request.text, "Practice echo: ${request.text}", ByteArray(4), 24_000)
        }
    }
    private class FlakyProvider(private var failFirst: Boolean) : CountingProvider() {
        override suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse {
            calls.incrementAndGet(); if (failFirst) { failFirst = false; error("provider down") }
            return ProviderTurnResponse("audio", "Practice echo", ByteArray(4), 24_000)
        }
    }
    private class PreDispatchFlakyProvider(private var failFirst: Boolean) : CountingProvider() {
        override suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse {
            calls.incrementAndGet(); if (failFirst) { failFirst = false; throw ProviderPreDispatchException("provider unavailable before dispatch") }
            return ProviderTurnResponse("audio", "Practice echo", ByteArray(4), 24_000)
        }
    }
    private class ScriptedFlakyProvider : CountingProvider() {
        private var fail=true
        override suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse { calls.incrementAndGet(); if(request.audioKind==AudioTurnKind.SCRIPTED && fail){fail=false;error("scripted provider")}; return ProviderTurnResponse("audio","Practice echo",ByteArray(4),24_000) }
    }
    private class AlibabaCountingProvider : CountingProvider() { override val providerId = "alibaba" }
    private open class CountingAssessmentProvider : AssessmentProvider {
        val calls = AtomicInteger()
        override val providerId = "fake-assessment"
        override fun capability() = ProviderCapability(providerId, "counting assessment", ProviderAvailability.AVAILABLE)
        override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse {
            calls.incrementAndGet()
            assertTrue(request.kind == AudioTurnKind.SCRIPTED || request.kind == AudioTurnKind.WEEKLY_READING || request.kind == AudioTurnKind.WEEKLY_FREE_SPEECH)
            return AssessmentResponse(
                evidence = PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED, providerId = providerId, modelVersion = "counting-assessment", abstainReason = "TEST_ABSTAINED"),
                modelVersion = "counting-assessment",
            )
        }
    }
    private class PreDispatchFlakyAssessmentProvider : CountingAssessmentProvider() {
        private var failFirst = true
        override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse {
            calls.incrementAndGet()
            assertEquals(AudioTurnKind.SCRIPTED, request.kind)
            if (failFirst) { failFirst = false; throw ProviderPreDispatchException("assessment unavailable before dispatch") }
            return AssessmentResponse(
                evidence = PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED, providerId = providerId, modelVersion = "counting-assessment", abstainReason = "TEST_ABSTAINED"),
                modelVersion = "counting-assessment",
            )
        }
    }
    private class FlakyAssessmentProvider : CountingAssessmentProvider() {
        override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse {
            calls.incrementAndGet(); assertEquals(AudioTurnKind.SCRIPTED, request.kind); error("assessment down after dispatch")
        }
    }
    private class WeeklyFlakyAssessmentProvider(private val failAll: Boolean, private val firstFailurePreDispatch: Boolean) : CountingAssessmentProvider() {
        val turnIds = mutableListOf<String>()
        val references = mutableListOf<String?>()
        val pcmSnapshots = mutableListOf<String>()
        override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse {
            calls.incrementAndGet(); assertTrue(request.kind == AudioTurnKind.WEEKLY_READING || request.kind == AudioTurnKind.WEEKLY_FREE_SPEECH)
            turnIds += request.turnId; references += request.referenceText; pcmSnapshots += request.pcm16.joinToString(",")
            if (failAll || calls.get() == 1) {
                if (firstFailurePreDispatch) throw ProviderPreDispatchException("fixture pre-dispatch")
                error("weekly assessment unavailable")
            }
            return AssessmentResponse(evidence = PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED, providerId = providerId, modelVersion = "weekly-flaky", abstainReason = "TEST_ABSTAINED"), modelVersion = "weekly-flaky")
        }
    }
    private class DeadlineAdvancingAssessmentProvider(private val clock: MutableEpochClock) : CountingAssessmentProvider() {
        var handedOff: ByteArray? = null
        override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse {
            calls.incrementAndGet(); handedOff = request.pcm16
            clock.epochMs += 20_000L
            error("provider reached collection deadline")
        }
    }
    private class PreDispatchWeeklyAssessmentProvider : CountingAssessmentProvider() {
        override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse {
            calls.incrementAndGet()
            throw ProviderPreDispatchException("no transport")
        }
    }
    private class StreamingFixture(private val failOpenPreDispatch: Boolean = false, private val failWrite: Boolean = false, private val hangFinish:Boolean=false) : StreamingAssessmentProvider {
        val opens = AtomicInteger(); val finishes = AtomicInteger(); val aborts = AtomicInteger(); val abortObserved = CompletableDeferred<Unit>(); val snapshots = mutableListOf<ByteArray>(); val references = mutableListOf<ByteArray>()
        override val providerId = "fake-assessment"
        override fun capability() = ProviderCapability(providerId, "streaming fixture", ProviderAvailability.AVAILABLE)
        override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse = error("whole-buffer path must not be used")
        override suspend fun open(request: StreamingAssessmentOpen): AssessmentUpload {
            if (failOpenPreDispatch) throw ProviderPreDispatchException("fixture")
            opens.incrementAndGet()
            return object : AssessmentUpload {
                override suspend fun writePcm(bytes: ByteArray) { references += bytes; snapshots += bytes.copyOf(); if (failWrite) error("write") }
                override suspend fun finish(): AssessmentResponse { finishes.incrementAndGet(); if(hangFinish)return CompletableDeferred<AssessmentResponse>().await(); return AssessmentResponse(evidence = PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED, providerId=providerId, modelVersion="streaming-fixture", abstainReason="TEST"), modelVersion="streaming-fixture") }
                override suspend fun abort() { aborts.incrementAndGet(); abortObserved.complete(Unit) }
            }
        }
    }
    private fun ByteArray.containsBytes(needle:ByteArray):Boolean = needle.isNotEmpty() && size>=needle.size && (0..size-needle.size).any { start -> needle.indices.all { this[start+it]==needle[it] } }
}
