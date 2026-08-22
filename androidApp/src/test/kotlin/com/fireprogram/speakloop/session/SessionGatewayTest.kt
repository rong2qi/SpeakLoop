package com.fireprogram.speakloop.session

import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.network.NetworkUrlPolicy
import com.fireprogram.speakloop.network.PracticeChannel
import com.fireprogram.speakloop.network.WebSocketEndpoint
import com.fireprogram.speakloop.security.*
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SessionGatewayTest {
    @Test fun `permission false and prod gate make no API calls`() = runTest {
        val api = FakeApi(); val gateway = gateway(api, local = true)
        assertEquals(SessionStartResult.PermissionRequired, gateway.start(false)); assertEquals(0, api.calls)
        assertEquals(SessionStartResult.ProviderPrivacyNoGo, gateway(FakeApi(), local = false).start(true))
    }
    @Test fun `budget rejects before create and ready handshake must match`() = runTest {
        val api = FakeApi(budget = budget(projected = 19_000)); val gateway = gateway(api); seed(gateway)
        assertEquals(SessionStartResult.BudgetBlocked, gateway.start(true)); assertEquals(0, api.createCalls)
        val mismatch = gateway(FakeApi(), channel = FakeChannel(DialogueSessionReady(sessionId = "wrong", providerId = "fake"))); seed(mismatch)
        assertTrue(mismatch.start(true) is SessionStartResult.ProtocolRejected)
    }
    @Test fun `single flight only creates one session and pairing code is never credential content`() = runTest {
        val api = FakeApi(); val credentialStorage = MemoryStorage(); val gateway = gateway(api, storage = credentialStorage); assertTrue(gateway.pairFromUser("Pixel", "654321"))
        assertFalse(credentialStorage.value.orEmpty().contains("654321"))
        val one = async { gateway.start(true) }; val two = async { gateway.start(true) }; one.await(); two.await()
        assertEquals(1, api.createCalls)
    }
    @Test fun `pair returns false when credential commit fails`() = runTest {
        val storage=MemoryStorage(writeResult=false,mutateBeforeWriteFailure=true)
        val gateway=gateway(FakeApi(),storage=storage)
        assertFalse(gateway.pairFromUser("Pixel","654321"))
        assertFalse(gateway.hasValidCredential())
    }
    @Test fun `practice sends exact normalized topic, defaults daily, and weekly sends null`() = runTest {
        val api = FakeApi(); val gateway = gateway(api); seed(gateway)
        val custom = CustomPracticeTopicV1("  travel with friends  ")
        assertTrue(gateway.start(true, SessionPurpose.PRACTICE, custom) is SessionStartResult.Ready)
        assertEquals(CustomPracticeTopicV1("travel with friends"), api.lastTopic)

        val dailyApi = FakeApi(); val dailyGateway = gateway(dailyApi); seed(dailyGateway)
        assertTrue(dailyGateway.start(true) is SessionStartResult.Ready)
        assertEquals(PracticeTopicPolicyV1.defaultDaily, dailyApi.lastTopic)

        val weeklyApi = FakeApi(); val weeklyGateway = gateway(weeklyApi); seed(weeklyGateway)
        assertTrue(weeklyGateway.start(true, SessionPurpose.WEEKLY) is SessionStartResult.Ready)
        assertEquals(null, weeklyApi.lastTopic)
    }
    @Test fun `invalid topic and weekly topic reject before any network call`() = runTest {
        val invalidApi = FakeApi(); val invalid = gateway(invalidApi)
        assertTrue(invalid.start(true, SessionPurpose.PRACTICE, DailyPracticeTopicV1("unknown", 1)) is SessionStartResult.ProtocolRejected)
        assertEquals(0, invalidApi.calls)
        val weeklyApi = FakeApi(); val weekly = gateway(weeklyApi)
        assertTrue(weekly.start(true, SessionPurpose.WEEKLY, PracticeTopicPolicyV1.defaultDaily) is SessionStartResult.ProtocolRejected)
        assertEquals(0, weeklyApi.calls)
    }
    @Test fun `budget boundaries and refresh fail closed`() = runTest {
        for (projected in listOf(17_499L, 17_500L, 18_999L)) {
            val api = FakeApi(budget(projected)); val g = gateway(api); seed(g)
            val ready = g.start(true) as SessionStartResult.Ready
            assertEquals(projected, ready.budget.projectedFen)
            assertTrue(gateway(FakeApi(budget(projected)), storage = MemoryStorage()).refreshBudget() is BudgetRefreshState.Unpaired)
        }
        for (projected in listOf(19_000L, 20_000L)) {
            val api = FakeApi(budget(projected)); val g = gateway(api); seed(g)
            assertEquals(SessionStartResult.BudgetBlocked, g.start(true)); assertEquals(0, api.createCalls)
        }
        val unavailable = gateway(FakeApi(throwBudget = true)); seed(unavailable)
        assertEquals(SessionStartResult.BudgetUnavailable, unavailable.start(true))
        val invalidCredential = gateway(FakeApi(throwUnauthorized = true)); seed(invalidCredential)
        assertEquals(BudgetRefreshState.Unpaired, invalidCredential.refreshBudget())
        val availableGateway=gateway(FakeApi(budget(17_500))); seed(availableGateway)
        assertEquals(17_500L,(availableGateway.refreshBudget() as BudgetRefreshState.Available).snapshot.projectedFen)
        val unsafeGateway=gateway(FakeApi(budget(0,failClosed=false))); seed(unsafeGateway)
        assertEquals(BudgetRefreshState.Unavailable,unsafeGateway.refreshBudget())
        val forbiddenGateway=gateway(FakeApi(throwForbidden=true)); seed(forbiddenGateway)
        assertEquals(BudgetRefreshState.Unpaired,forbiddenGateway.refreshBudget())
    }
    private fun gateway(api: FakeApi, local: Boolean = true, channel: FakeChannel = FakeChannel(DialogueSessionReady(sessionId = "s", providerId = "fake")), storage: MemoryStorage = MemoryStorage()): SessionGateway =
        SessionGateway(api, EncryptedCredentialStore(storage, Crypto), { _ -> channel }, local)
    private suspend fun seed(gateway: SessionGateway) { gateway.pairFromUser("Pixel", "111111") }
    private fun budget(projected: Long = 0,failClosed:Boolean=true) = BudgetSnapshotV1(month="2026-08", limitFen=20_000, fixedFen=0, committedFen=0, reservedFen=0, projectedFen=projected, availableFen=20_000-projected, warningLevel=BudgetWarningLevel.NORMAL, newCloudSessionsAllowed=true,failClosed=failClosed)
    private class FakeApi(private val budget: BudgetResponse = BudgetSnapshotV1(month="2026-08", limitFen=20_000, fixedFen=0, committedFen=0, reservedFen=0, projectedFen=0, availableFen=20_000, warningLevel=BudgetWarningLevel.NORMAL, newCloudSessionsAllowed=true), private val throwBudget:Boolean=false, private val throwUnauthorized:Boolean=false,private val throwForbidden:Boolean=false) : SessionApiPort {
        override val serverOrigin = "http://127.0.0.1:8080"; var calls=0; var createCalls=0; var lastTopic:PracticeTopicV1?=null
        override suspend fun pair(request: PairRequest): PairResponse { calls++; return PairResponse(accessToken="token", expiresAtEpochMs=Long.MAX_VALUE, deviceId=request.deviceId) }
        override suspend fun budget(token: String): BudgetResponse { calls++; if(throwUnauthorized) throw com.fireprogram.speakloop.network.ApiFailure(401,"EXPIRED",false); if(throwForbidden) throw com.fireprogram.speakloop.network.ApiFailure(403,"REVOKED",false); if(throwBudget) error("offline"); return budget }
        override suspend fun createSession(token: String, purpose: SessionPurpose, practiceTopic: PracticeTopicV1?): SessionResponse { calls++; createCalls++; lastTopic=practiceTopic; return SessionDescriptorV1(sessionId="s", providerId="fake", controlWsPath="/api/v1/ws/dialogue", media=ProxyMediaSpec("/api/v1/ws/dialogue"), reservationId="r", reservedFen=1, expiresAtEpochMs=Long.MAX_VALUE, recovery=RecoveryCapabilityV1(true,45), purpose=purpose) }
        override suspend fun closeSession(token: String, sessionId: String) = CloseSessionResponse(sessionId = sessionId, chargedFen = 0, releasedFen = 0)
        override fun endpoint(path: String): WebSocketEndpoint = NetworkUrlPolicy.webSocketEndpoint(serverOrigin,path)
    }
    private class FakeChannel(private val first: ServerDialogueMessage) : PracticeChannel {
        override suspend fun connect(endpoint: WebSocketEndpoint, accessToken: String, sessionId: String, lastAckedSequence: Long) = Unit
        override suspend fun send(message: ClientDialogueMessage) = Unit
        override suspend fun sendAudioFrame(frame: ByteArray) = Unit
        override suspend fun receive(): ServerDialogueMessage = first
        override suspend fun close() = Unit
    }
    private class MemoryStorage(private val writeResult:Boolean=true,private val mutateBeforeWriteFailure:Boolean=false) : CredentialStorage { var value:String?=null; override fun read()=value; override fun write(value:String):Boolean { if(writeResult||mutateBeforeWriteFailure)this.value=value; return writeResult }; override fun remove()=true.also{value=null} }
    private object Crypto : CryptoEngine { override fun encrypt(domain:CryptoDomain,recordId:String,fieldType:String,plaintext:ByteArray)=plaintext.reversedArray(); override fun decrypt(domain:CryptoDomain,recordId:String,fieldType:String,envelope:ByteArray)=envelope.reversedArray() }
}
