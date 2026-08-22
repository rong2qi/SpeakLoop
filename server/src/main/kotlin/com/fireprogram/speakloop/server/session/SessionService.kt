package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.ApiPaths
import com.fireprogram.speakloop.contract.v1.CloseSessionResponse
import com.fireprogram.speakloop.contract.v1.CreateSessionRequest
import com.fireprogram.speakloop.contract.v1.ProxyMediaSpec
import com.fireprogram.speakloop.contract.v1.RecoveryCapabilityV1
import com.fireprogram.speakloop.contract.v1.SessionResponse
import com.fireprogram.speakloop.contract.v1.SessionPurpose
import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.PracticeTopicV1
import com.fireprogram.speakloop.contract.v1.PracticeTopicPolicyV1
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentContext
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentEvaluation
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentSegment
import com.fireprogram.speakloop.contract.v1.WeeklyChunkAccepted
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceV1
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceStatus
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentStatus
import com.fireprogram.speakloop.contract.v1.ScoringFingerprintV1
import com.fireprogram.speakloop.contract.v1.WordEvidenceV1
import com.fireprogram.speakloop.server.budget.BudgetService
import com.fireprogram.speakloop.server.provider.DialogueProvider
import com.fireprogram.speakloop.server.provider.ProviderRegistry
import com.fireprogram.speakloop.server.provider.AssessmentProvider
import com.fireprogram.speakloop.server.provider.AssessmentProviderRegistry
import com.fireprogram.speakloop.server.util.EpochClock
import com.fireprogram.speakloop.server.util.IdGenerator
import java.util.concurrent.ConcurrentHashMap

class SessionNotFoundException : RuntimeException("The session does not exist")
class SessionOwnershipException : RuntimeException("The session belongs to another device")
class SessionReservationExhaustedException : RuntimeException("The session reservation is exhausted")

data class ActiveSession(
    val sessionId: String,
    val deviceId: String,
    val provider: DialogueProvider,
    val assessmentProvider: AssessmentProvider,
    val reservationId: String,
    val reservedFen: Long,
    val expiresAtEpochMs: Long,
    val purpose: SessionPurpose,
    /** Mutable solely so close/expiry can promptly discard custom topic text. */
    var practiceTopic: PracticeTopicV1? = null,
    val weeklyProtocol: WeeklyProtocolState? = if (purpose == SessionPurpose.WEEKLY) WeeklyProtocolState() else null,
    var accruedFen: Long = 0,
    var closed: Boolean = false,
) {
    override fun toString(): String = "ActiveSession(sessionId=$sessionId, deviceId=$deviceId, provider=${provider.providerId}, purpose=$purpose, practiceTopic=<redacted>, closed=$closed)"
}

/** In-memory only: it prevents an arbitrary dialogue turn from masquerading as a weekly run. */
class WeeklyProtocolState {
    sealed interface Start {
        data object Accept : Start
        data class Replay(val accepted: WeeklyChunkAccepted) : Start
        data object Reject : Start
    }
    sealed interface Completion {
        data class First(val evaluation: WeeklyAssessmentEvaluation) : Completion
        data class Replay(val evaluation: WeeklyAssessmentEvaluation) : Completion
        data object Reject : Completion
    }
    private data class Pending(val turnId: String, val context: WeeklyAssessmentContext)
    private data class Committed(val turnId: String, val context: WeeklyAssessmentContext, val accepted: WeeklyChunkAccepted)
    private var pending: Pending? = null
    private var reading = 0
    private var free = 0
    private var invalid = false
    private var attached = false
    private var selectedFreePromptId: String? = null
    private var finalized: Pair<String, WeeklyAssessmentEvaluation>? = null
    /** Metadata only: no reference, transcript, PCM, raw provider payload, or URL. */
    private var assessmentProviderId: String? = null
    private var assessmentModelVersion: String? = null
    private var sawAbstainedEvidence = false
    private var readingExpectedWords = 0
    private var readingScoredWords = 0
    private var readingScoreTotal = 0.0
    private var freeValidMs = 0L
    private var freeFluencyWeighted = 0.0
    private var invalidEvidence = false
    private val byContext = mutableMapOf<WeeklyAssessmentContext, Committed>()
    private val byTurn = mutableMapOf<String, Committed>()

    @Synchronized fun attach(): Boolean { if (attached || invalid) return false; attached = true; return true }
    @Synchronized fun detach() {
        attached = false
        // A started but non-finalized assessment is deliberately non-resumable.
        if (finalized == null && (pending != null || reading + free > 0)) invalidate()
    }

    /** Validates kind/reference/context before claiming a pending chunk. */
    @Synchronized fun start(turnId: String, kind: AudioTurnKind, reference: String?, context: WeeklyAssessmentContext): Start {
        if (invalid || finalized != null || !validProtocolShape(kind, reference, context)) return reject()
        if (pending != null) return reject()
        val oldContext = byContext[context]
        val oldTurn = byTurn[turnId]
        if (oldContext != null || oldTurn != null) {
            return if (oldContext != null && oldTurn === oldContext && oldContext.turnId == turnId) Start.Replay(oldContext.accepted) else reject()
        }
        if (!validNext(context)) return reject()
        if (context.segment == WeeklyAssessmentSegment.FREE_SPEECH && selectedFreePromptId == null) selectedFreePromptId = context.promptId
        pending = Pending(turnId, context)
        return Start.Accept
    }

    @Synchronized fun commit(turnId: String, context: WeeklyAssessmentContext, duration: Long, sha: String): WeeklyChunkAccepted? {
        return accept(turnId, context, duration, sha, null, null, null)
    }

    /** Called only after a pinned assessment operation has succeeded and server charging succeeded. */
    @Synchronized fun commitAssessed(turnId: String, context: WeeklyAssessmentContext, duration: Long, sha: String, evidence: PronunciationEvidenceV1, providerId: String, modelVersion: String, freeSpeechFluency: Double? = null, validSpeechMs: Long? = null): WeeklyChunkAccepted? {
        return accept(turnId, context, duration, sha, evidence, providerId, modelVersion, freeSpeechFluency, validSpeechMs)
    }

    private fun accept(turnId: String, context: WeeklyAssessmentContext, duration: Long, sha: String, evidence: PronunciationEvidenceV1?, providerId: String?, modelVersion: String?, freeSpeechFluency: Double? = null, validSpeechMs: Long? = null): WeeklyChunkAccepted? {
        val p = pending
        if (invalid || p == null || p.turnId != turnId || p.context != context || duration != CHUNK_MS || !sha.matches(HEX_SHA)) return rejectNull()
        if (evidence != null) {
            if (!validIdentity(providerId, modelVersion) || evidence.providerId != providerId || evidence.modelVersion != modelVersion || (assessmentProviderId != null && (assessmentProviderId != providerId || assessmentModelVersion != modelVersion))) return rejectNull()
            assessmentProviderId = providerId; assessmentModelVersion = modelVersion
            sawAbstainedEvidence = sawAbstainedEvidence || evidence.status == PronunciationEvidenceStatus.ABSTAINED
            if (evidence.status == PronunciationEvidenceStatus.CONFIRMED) {
                when (context.segment) {
                    WeeklyAssessmentSegment.READING -> {
                        val expected = WeeklyPromptPolicy.readingSlice(context.chunkIndex)?.trim()?.split(Regex("\\s+"))?.size ?: 0
                        val expectedTokens = WeeklyPromptPolicy.readingSlice(context.chunkIndex)?.trim()?.split(Regex("\\s+")) ?: emptyList()
                        val matched = orderedMatchedScores(evidence.words, expectedTokens)
                        if (expected == 0 || matched == null) invalidEvidence = true else {
                            readingExpectedWords += expected; readingScoredWords += matched.size
                            readingScoreTotal += matched.sum()
                        }
                    }
                    WeeklyAssessmentSegment.FREE_SPEECH -> {
                        if (freeSpeechFluency == null || freeSpeechFluency !in 0.0..100.0 || validSpeechMs == null || validSpeechMs !in 0L..duration) invalidEvidence = true else {
                            freeValidMs += validSpeechMs; freeFluencyWeighted += freeSpeechFluency * validSpeechMs
                        }
                    }
                }
            } else if (evidence.status != PronunciationEvidenceStatus.ABSTAINED) invalidEvidence = true
        }
        pending = null
        if (context.segment == WeeklyAssessmentSegment.READING) reading++ else free++
        val accepted = WeeklyChunkAccepted(turnId = turnId, context = context, durationMs = duration, cumulativeMs = (reading + free) * CHUNK_MS)
        val committed = Committed(turnId, context, accepted)
        byContext[context] = committed; byTurn[turnId] = committed
        return accepted
    }

    @Synchronized fun evaluation(): WeeklyAssessmentEvaluation = when {
        invalid || reading != READING_CHUNKS || free != FREE_CHUNKS -> WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.INVALID, invalidReason = "SL_E019")
        sawAbstainedEvidence -> WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.ABSTAINED)
        invalidEvidence || readingExpectedWords == 0 || readingScoredWords.toDouble() / readingExpectedWords < .9 || freeValidMs !in 60_000..120_000 || assessmentProviderId == null || assessmentModelVersion == null -> WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.INVALID, invalidReason = "SL_E019")
        else -> {
            // Coverage answers whether enough frozen words were recognized; the
            // pronunciation mean answers how the words that did receive a score were
            // pronounced.  Dividing by expected words silently penalized coverage twice.
            val pronunciation = readingScoreTotal / readingScoredWords
            val fluency = freeFluencyWeighted / freeValidMs
            val pronunciationPercent = pronunciation
            val fluencyPercent = fluency
            WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.VALID, readingCoverage = readingScoredWords.toDouble() / readingExpectedWords, freeSpeechValidMs = freeValidMs, pronunciationScore = pronunciationPercent, fluencyScore = fluencyPercent, totalScore = (pronunciationPercent + fluencyPercent) / 2.0, fingerprint = ScoringFingerprintV1(assessmentProviderId!!, assessmentModelVersion!!.substringBefore('.'), "weekly", "weekly-v1"))
        }
    }

    @Synchronized fun complete(runId: String, evaluation: WeeklyAssessmentEvaluation): Completion {
        val old = finalized
        if (old != null) return if (old.first == runId) Completion.Replay(old.second) else Completion.Reject
        if (invalid || pending != null || reading != READING_CHUNKS || free != FREE_CHUNKS) return Completion.Reject
        finalized = runId to evaluation
        return Completion.First(evaluation)
    }
    @Synchronized fun invalidate() { invalid = true; pending = null }
    @Synchronized fun isFinalized(): Boolean = finalized != null

    private fun validProtocolShape(kind: AudioTurnKind, reference: String?, c: WeeklyAssessmentContext): Boolean = when (c.segment) {
        WeeklyAssessmentSegment.READING -> kind == AudioTurnKind.WEEKLY_READING && c.promptId == WeeklyPromptPolicy.READING_ID && c.promptVersion == WeeklyPromptPolicy.VERSION && c.segmentIndex == 0 && reference == WeeklyPromptPolicy.readingSlice(c.chunkIndex)
        WeeklyAssessmentSegment.FREE_SPEECH -> kind == AudioTurnKind.WEEKLY_FREE_SPEECH && reference == null && c.promptVersion == WeeklyPromptPolicy.VERSION && c.segmentIndex == 1 && c.promptId in WeeklyPromptPolicy.freeIds
    }
    private fun validNext(c: WeeklyAssessmentContext): Boolean = when (c.segment) {
        WeeklyAssessmentSegment.READING -> c.chunkIndex == reading && reading < READING_CHUNKS && free == 0
        WeeklyAssessmentSegment.FREE_SPEECH -> c.chunkIndex == free && free < FREE_CHUNKS && reading == READING_CHUNKS && (selectedFreePromptId == null || selectedFreePromptId == c.promptId)
    }
    private fun reject(): Start { invalidate(); return Start.Reject }
    private fun rejectNull(): WeeklyChunkAccepted? { invalidate(); return null }
    /**
     * The fingerprint is persisted in the user-visible weekly result, so keep it a
     * canonical identifier rather than accepting strings that only happen to fit a
     * broad character class (for example `model..v1`).
     */
    private fun validIdentity(providerId: String?, modelVersion: String?): Boolean =
        providerId?.matches(CANONICAL_IDENTITY) == true &&
            modelVersion?.matches(CANONICAL_IDENTITY) == true &&
            modelVersion.substringBefore('.').isNotBlank()
    private fun normalizeToken(value: String): String = value.lowercase().trim().replace(Regex("^[^a-z0-9]+|[^a-z0-9]+$"), "")
    private fun orderedMatchedScores(words: List<WordEvidenceV1>, expected: List<String>): List<Double>? {
        var cursor = 0; val scores = mutableListOf<Double>()
        for (word in words) {
            val normalized = normalizeToken(word.word); while (cursor < expected.size && normalizeToken(expected[cursor]) != normalized) cursor++
            if (cursor == expected.size) return null
            word.score?.let { if (it !in 0.0..100.0 || it.isNaN()) return null; scores += it }; cursor++
        }
        return scores
    }
    companion object {
        const val CHUNK_MS = 12_000L
        const val READING_CHUNKS = 5
        const val FREE_CHUNKS = 10
        private val HEX_SHA = Regex("[a-fA-F0-9]{64}")
        private val CANONICAL_IDENTITY = Regex("[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+){0,39}")
    }
}

/** IDs only: no reference text is retained by the backend. Keep in sync with the frozen Android catalog. */
object WeeklyPromptPolicy {
    const val READING_ID = "weekly-reading-anchor"
    const val VERSION = 1
    private val reading = listOf("I usually plan my week", "Clear speech helps people understand ideas", "I take small steps every day", "Practice builds calm speaking confidence", "I listen and respond naturally")
    val freeIds = setOf("weekly-free-routine-a", "weekly-free-habit-b")
    private val known = setOf(READING_ID to VERSION, "weekly-free-routine-a" to VERSION, "weekly-free-habit-b" to VERSION)
    fun isKnown(id: String, version: Int): Boolean = (id to version) in known
    fun readingSlice(index: Int): String? = reading.getOrNull(index)
}

class SessionService(
    private val providers: ProviderRegistry,
    private val assessmentProviders: AssessmentProviderRegistry,
    private val budget: BudgetService,
    private val clock: EpochClock,
    private val ids: IdGenerator,
    private val defaultReservationFen: Long,
    private val sessionTtlMs: Long,
    private val turnResults: TurnResultStore,
) {
    private val sessions = ConcurrentHashMap<String, ActiveSession>()

    fun create(deviceId: String, request: CreateSessionRequest): SessionResponse {
        require(request.providerId == null || request.dialogueProviderId == null || request.providerId == request.dialogueProviderId) { "providerId conflicts with dialogueProviderId" }
        val provider = providers.requireAvailable(request.dialogueProviderId ?: request.providerId)
        val assessmentProvider = assessmentProviders.requireAvailable(request.assessmentProviderId)
        if (request.purpose == SessionPurpose.WEEKLY) {
            require(assessmentProvider.supports(AudioTurnKind.WEEKLY_READING) && assessmentProvider.supports(AudioTurnKind.WEEKLY_FREE_SPEECH)) {
                "Selected assessment provider does not support weekly realtime pacing"
            }
        } else {
            require(assessmentProvider.supports(AudioTurnKind.SCRIPTED)) { "Selected assessment provider does not support scripted assessment" }
        }
        val reservationFen = request.requestedReservationFen ?: defaultReservationFen
        require(reservationFen in 1..defaultReservationFen) {
            "requestedReservationFen must be between 1 and the configured per-session reservation"
        }
        require(request.purpose != SessionPurpose.WEEKLY || request.practiceTopic == null) {
            "Weekly sessions cannot carry a practice topic"
        }
        val topic = if (request.purpose == SessionPurpose.PRACTICE) {
            PracticeTopicPolicyV1.normalize(request.practiceTopic)
        } else null
        val sessionId = ids.id("session")
        val reservation = budget.reserve(sessionId, reservationFen, sessionTtlMs)
        val session = ActiveSession(
            sessionId = sessionId,
            deviceId = deviceId,
            provider = provider,
            assessmentProvider = assessmentProvider,
            reservationId = reservation.reservationId,
            reservedFen = reservation.reservedFen,
            expiresAtEpochMs = reservation.expiresAtEpochMs,
            purpose = request.purpose,
            practiceTopic = topic,
        )
        sessions[sessionId] = session
        val controlPath = "${ApiPaths.DIALOGUE_WS}/$sessionId"
        return SessionResponse(
            sessionId = sessionId,
            providerId = provider.providerId,
            dialogueProviderId = provider.providerId,
            assessmentProviderId = assessmentProvider.providerId,
            controlWsPath = controlPath,
            media = ProxyMediaSpec(wsPath = controlPath),
            recovery = RecoveryCapabilityV1(
                supported = true,
                windowSeconds = 45,
            ),
            purpose = request.purpose,
            reservationId = reservation.reservationId,
            reservedFen = reservation.reservedFen,
            expiresAtEpochMs = reservation.expiresAtEpochMs,
        )
    }

    fun requireOwned(sessionId: String, deviceId: String): ActiveSession {
        val session = sessions[sessionId] ?: throw SessionNotFoundException()
        if (session.deviceId != deviceId) throw SessionOwnershipException()
        synchronized(session) {
            if (session.closed || session.expiresAtEpochMs <= clock.nowEpochMs()) {
                session.closed = true
                session.practiceTopic = null
                sessions.remove(sessionId, session)
                turnResults.removeSession(sessionId)
                throw SessionNotFoundException()
            }
        }
        return session
    }

    fun chargeTurn(session: ActiveSession, turnId: String, amountFen: Long) {
        require(amountFen >= 0)
        synchronized(session) {
            if (session.closed) throw SessionNotFoundException()
            if (session.accruedFen + amountFen > session.reservedFen) {
                throw SessionReservationExhaustedException()
            }
            val charge = budget.chargeTurn(session.reservationId, session.sessionId, turnId, amountFen)
            if (!charge.duplicate) session.accruedFen += charge.chargedFen
        }
    }

    fun close(sessionId: String, deviceId: String): CloseSessionResponse {
        val session = requireOwned(sessionId, deviceId)
        val charged: Long
        synchronized(session) {
            if (session.closed) throw SessionNotFoundException()
            session.closed = true
            session.practiceTopic = null
            charged = session.accruedFen
        }
        val settlement = try {
            budget.settle(session.reservationId)
        } catch (throwable: Throwable) {
            synchronized(session) { session.closed = false }
            throw throwable
        }
        sessions.remove(sessionId)
        turnResults.removeSession(sessionId)
        return CloseSessionResponse(
            sessionId = sessionId,
            chargedFen = settlement.chargedFen,
            releasedFen = settlement.releasedFen,
        )
    }
}
