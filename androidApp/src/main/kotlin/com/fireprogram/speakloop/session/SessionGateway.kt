package com.fireprogram.speakloop.session

import com.fireprogram.speakloop.contract.v1.BudgetResponse
import com.fireprogram.speakloop.contract.v1.CloseSessionResponse
import com.fireprogram.speakloop.contract.v1.DialogueSessionReady
import com.fireprogram.speakloop.contract.v1.PairRequest
import com.fireprogram.speakloop.contract.v1.PairResponse
import com.fireprogram.speakloop.contract.v1.ServerDialogueMessage
import com.fireprogram.speakloop.contract.v1.SessionResponse
import com.fireprogram.speakloop.contract.v1.SessionPurpose
import com.fireprogram.speakloop.contract.v1.PracticeTopicPolicyV1
import com.fireprogram.speakloop.contract.v1.PracticeTopicV1
import com.fireprogram.speakloop.network.PracticeChannel
import com.fireprogram.speakloop.network.WebSocketEndpoint
import com.fireprogram.speakloop.network.ApiFailure
import com.fireprogram.speakloop.security.Credential
import com.fireprogram.speakloop.security.EncryptedCredentialStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

interface SessionApiPort {
    val serverOrigin: String
    suspend fun pair(request: PairRequest): PairResponse
    suspend fun budget(token: String): BudgetResponse
    /** The topic is always a normalized concrete value for PRACTICE and null for WEEKLY. */
    suspend fun createSession(token: String, purpose: SessionPurpose, practiceTopic: PracticeTopicV1?): SessionResponse
    suspend fun closeSession(token: String, sessionId: String): CloseSessionResponse
    fun endpoint(path: String): WebSocketEndpoint
}

sealed interface SessionStartResult {
    data object PermissionRequired : SessionStartResult
    data object ProviderPrivacyNoGo : SessionStartResult
    data object UnpairedOrExpired : SessionStartResult
    data object BudgetUnavailable : SessionStartResult
    data object BudgetBlocked : SessionStartResult
    data class ProtocolRejected(val detail: String) : SessionStartResult
    data class Ready(val session: SessionResponse, val channel: PracticeChannel, val budget: BudgetResponse) : SessionStartResult
}
sealed interface SessionCloseResult { data class Closed(val response: CloseSessionResponse) : SessionCloseResult; data class Failed(val detail: String) : SessionCloseResult }
/** Read-only snapshot used by the home screen. It never creates a cloud session. */
sealed interface BudgetRefreshState {
    data class Available(val snapshot: BudgetResponse) : BudgetRefreshState
    data object Unpaired : BudgetRefreshState
    data object Unavailable : BudgetRefreshState
}

/** One foreground session at a time: no automatic HTTP retry or second create after ambiguous responses. */
class SessionGateway(
    private val api: SessionApiPort,
    private val credentials: EncryptedCredentialStore,
    private val channelFactory: (SessionPurpose) -> PracticeChannel,
    private val localQa: Boolean,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
    private val readyTimeoutMs: Long = 15_000,
) {
    private val mutex = Mutex()
    private var active: SessionStartResult.Ready? = null

    /** Credential-only gate for app launch; it does not make a network or budget request. */
    suspend fun hasValidCredential(): Boolean = credentials.load(api.serverOrigin, nowEpochMs()) != null

    suspend fun refreshBudget(): BudgetRefreshState {
        if (!localQa) return BudgetRefreshState.Unavailable
        val credential = credentials.load(api.serverOrigin, nowEpochMs()) ?: return BudgetRefreshState.Unpaired
        val budgetCall = runCatching { api.budget(credential.accessToken) }
        val snapshot = budgetCall.getOrElse { failure ->
            if (failure is ApiFailure && failure.status in setOf(401, 403)) { credentials.clear(); return BudgetRefreshState.Unpaired }
            return BudgetRefreshState.Unavailable
        }
        return if (snapshot.failClosed) BudgetRefreshState.Available(snapshot) else BudgetRefreshState.Unavailable
    }

    suspend fun pairFromUser(deviceName: String, pairingCode: String): Boolean = mutex.withLock {
        if (!localQa || pairingCode.isBlank()) return false
        val deviceId = credentials.newDeviceId()
        val response = runCatching { api.pair(PairRequest(deviceId = deviceId, displayName = deviceName.trim().take(80), pairingCode = pairingCode)) }.getOrNull() ?: return false
        if (response.deviceId != deviceId || response.accessToken.isBlank() || response.expiresAtEpochMs <= nowEpochMs()) return false
        runCatching { credentials.save(Credential(deviceId, response.accessToken, response.expiresAtEpochMs, api.serverOrigin)) }
            .fold(onSuccess={ true },onFailure={ runCatching { credentials.clear() }; false })
    }

    suspend fun start(permissionGrantedByCaller: Boolean, purpose: SessionPurpose = SessionPurpose.PRACTICE, practiceTopic: PracticeTopicV1? = null): SessionStartResult = mutex.withLock {
        if (!localQa) return SessionStartResult.ProviderPrivacyNoGo
        if (!permissionGrantedByCaller) return SessionStartResult.PermissionRequired
        active?.let { return SessionStartResult.ProtocolRejected("Another foreground session is active") }
        // Validate locally before credential/budget/network activity.  A weekly assessment
        // has its own fixed prompts and must never receive an arbitrary conversation topic.
        val normalizedTopic = try {
            when (purpose) {
                SessionPurpose.PRACTICE -> PracticeTopicPolicyV1.normalize(practiceTopic)
                SessionPurpose.WEEKLY -> {
                    if (practiceTopic != null) return SessionStartResult.ProtocolRejected("Weekly sessions do not accept a practice topic")
                    null
                }
            }
        } catch (_: IllegalArgumentException) {
            return SessionStartResult.ProtocolRejected("Practice topic was not recognized")
        }
        val credential = credentials.load(api.serverOrigin, nowEpochMs()) ?: return SessionStartResult.UnpairedOrExpired
        val budgetCall = runCatching { api.budget(credential.accessToken) }
        val budget = budgetCall.getOrElse { failure ->
            if (failure is ApiFailure && failure.status in setOf(401, 403)) { credentials.clear(); return SessionStartResult.UnpairedOrExpired }
            return SessionStartResult.BudgetUnavailable
        }
        if (!budget.failClosed || !budget.newCloudSessionsAllowed || budget.projectedFen >= 19_000) return SessionStartResult.BudgetBlocked
        val session = runCatching { api.createSession(credential.accessToken, purpose, normalizedTopic) }.getOrElse { return SessionStartResult.ProtocolRejected("Session could not be created") }
        if (session.purpose != purpose) { bestEffortClose(credential.accessToken, session.sessionId); return SessionStartResult.ProtocolRejected("Session purpose was not recognized") }
        val channel = runCatching { channelFactory(purpose) }.getOrElse {
            bestEffortClose(credential.accessToken, session.sessionId)
            return SessionStartResult.ProtocolRejected("Session channel unavailable")
        }
        val ready = runCatching {
            channel.connect(api.endpoint(session.controlWsPath), credential.accessToken, session.sessionId, session.recovery.lastAckedSeq ?: 0)
            withTimeout(readyTimeoutMs) { channel.receive() }
        }.getOrElse {
            runCatching { channel.close() }
            // A create reservation is remote state even when connecting fails.  Always
            // release it before returning a local rejection.
            bestEffortClose(credential.accessToken, session.sessionId)
            return SessionStartResult.ProtocolRejected("Session connection unavailable")
        }
        if (ready !is DialogueSessionReady || ready.sessionId != session.sessionId || ready.providerId != session.providerId) {
            runCatching { channel.close() }
            bestEffortClose(credential.accessToken, session.sessionId)
            return SessionStartResult.ProtocolRejected("Session handshake was not recognized")
        }
        SessionStartResult.Ready(session, channel, budget).also { active = it }
    }

    suspend fun close(session: SessionResponse): SessionCloseResult = mutex.withLock {
        if (!localQa) return SessionCloseResult.Failed("Provider privacy gate")
        val credential = credentials.load(api.serverOrigin, nowEpochMs()) ?: run { if(active?.session?.sessionId==session.sessionId) active=null; return SessionCloseResult.Failed("Credential unavailable") }
        return try { SessionCloseResult.Closed(api.closeSession(credential.accessToken, session.sessionId)) }
        catch (_: Exception) { SessionCloseResult.Failed("Session close needs retry") }
        finally { if(active?.session?.sessionId==session.sessionId) active=null }
    }

    private suspend fun bestEffortClose(token:String, sessionId:String) { runCatching { api.closeSession(token, sessionId) } }
}
