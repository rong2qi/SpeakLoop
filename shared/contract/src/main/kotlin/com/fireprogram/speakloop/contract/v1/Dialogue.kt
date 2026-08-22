package com.fireprogram.speakloop.contract.v1

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject

@Serializable
sealed interface ClientDialogueMessage {
    val apiVersion: String
}

@Serializable
@SerialName("client.hello")
data class ClientHello(
    override val apiVersion: String = API_VERSION,
    val sessionId: String,
    val lastAckedSequence: Long = 0,
) : ClientDialogueMessage { init { require(validOpaqueTurnId(sessionId)) } }

@Serializable
@SerialName("turn.user_text")
data class UserTextTurn(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val text: String,
    val pcmSha256: String? = null,
    val durationMs: Long? = null,
) : ClientDialogueMessage { init { require(validOpaqueTurnId(turnId)) } }

@Serializable
enum class AudioTurnKind { CONVERSATION, SCRIPTED, WEEKLY_READING, WEEKLY_FREE_SPEECH }

@Serializable
enum class WeeklyAssessmentSegment { READING, FREE_SPEECH }

/** Opaque link to the charged natural-audio turn from which a retry card was offered. */
@Serializable
data class ScriptedRetryContext(val cardId: String) { init { require(validOpaqueTurnId(cardId)) } }

/**
 * Stable, content-free locator for a weekly capture chunk. Prompt text remains
 * in the frozen client catalog and is never a server persistence field.
 */
@Serializable
data class WeeklyAssessmentContext(
    val promptId: String,
    val promptVersion: Int,
    val segment: WeeklyAssessmentSegment,
    val segmentIndex: Int,
    val chunkIndex: Int,
) {
    init {
        require(promptId.matches(Regex("[A-Za-z0-9_-]{1,64}")))
        require(promptVersion > 0)
        require(segmentIndex >= 0)
        require(chunkIndex >= 0)
    }
}

@Serializable
@SerialName("audio.turn.start")
data class AudioTurnStart(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val kind: AudioTurnKind,
    val referenceText: String? = null,
    val scriptedRetry: ScriptedRetryContext? = null,
    val weekly: WeeklyAssessmentContext? = null,
    val codec: String = "PCM_S16LE",
    val sampleRateHz: Int = 16_000,
    val channels: Int = 1,
    /** Monotonic client capture fence; absent JSON remains generation one for compatibility. */
    val captureGeneration: Long = 1,
) : ClientDialogueMessage {
    init {
        require(validOpaqueTurnId(turnId))
        require(captureGeneration >= 1)
        require(codec == "PCM_S16LE" && sampleRateHz == 16_000 && channels == 1)
        require(when (kind) {
            AudioTurnKind.CONVERSATION -> referenceText == null && weekly == null && scriptedRetry == null
            AudioTurnKind.SCRIPTED -> validReference(referenceText) && weekly == null && scriptedRetry != null
            AudioTurnKind.WEEKLY_READING -> weeklyReference(referenceText) && weekly?.segment == WeeklyAssessmentSegment.READING && scriptedRetry == null
            AudioTurnKind.WEEKLY_FREE_SPEECH -> referenceText == null && weekly?.segment == WeeklyAssessmentSegment.FREE_SPEECH && scriptedRetry == null
        })
    }
}

@Serializable
@SerialName("audio.turn.commit")
data class AudioTurnCommit(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val sha256: String,
    val durationMs: Long,
) : ClientDialogueMessage { init { require(validOpaqueTurnId(turnId)); require(sha256.matches(Regex("[a-fA-F0-9]{64}"))); require(durationMs > 0) } }

@Serializable
@SerialName("audio.turn.cancel")
data class CancelAudioTurn(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
) : ClientDialogueMessage { init { require(validOpaqueTurnId(turnId)) } }

private fun validReference(value: String?): Boolean {
    if (value == null || value.length > 120) return false
    val words = value.trim().split(Regex("\\s+")).filter(String::isNotBlank)
    return words.size in 3..12 && words.all { it.matches(Regex("[A-Za-z]+(?:['-][A-Za-z]+)*")) }
}
/** Weekly reading material is a frozen English slice, never an arbitrary sentence. */
private fun weeklyReference(value: String?): Boolean {
    if (value == null || value.length > 120) return false
    val words = value.trim().split(Regex("\\s+")).filter(String::isNotBlank)
    return words.size in 3..12 && words.all { it.matches(Regex("[A-Za-z]+(?:['-][A-Za-z]+)*")) }
}
private fun validOpaqueTurnId(value: String) = value.matches(Regex("[A-Za-z0-9_-]{1,96}"))

@Serializable
@SerialName("turn.ack")
data class AckTurnResults(
    override val apiVersion: String = API_VERSION,
    val upToSequence: Long,
) : ClientDialogueMessage

@Serializable @SerialName("weekly.complete")
data class CompleteWeeklyAssessment(override val apiVersion: String = API_VERSION, val runId: String) : ClientDialogueMessage { init { require(validOpaqueTurnId(runId)) } }

@Serializable
@SerialName("turn.result.replay")
data class ReplayTurnResults(
    override val apiVersion: String = API_VERSION,
    val afterSequence: Long,
) : ClientDialogueMessage

@Serializable
@SerialName("turn.interrupt")
data class InterruptTurn(
    override val apiVersion: String = API_VERSION,
    val turnId: String? = null,
) : ClientDialogueMessage

@Serializable
sealed interface ServerDialogueMessage {
    val apiVersion: String
}

/** Server permission to begin microphone capture; it never implies provider billing. */
@Serializable @SerialName("audio.turn.ready")
data class AudioTurnReady(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val captureGeneration: Long,
    /** Server-wall-clock deadline for diagnostics only; clients must not compare clock domains. */
    val captureDeadlineEpochMs: Long,
    /** Remaining raw-audio lease at send time. Client capture clocks may safely use this relative value. */
    val captureLeaseMs: Long = 20_000,
) : ServerDialogueMessage {
    init {
        require(validOpaqueTurnId(turnId))
        require(captureGeneration >= 1)
        require(captureDeadlineEpochMs > 0)
        require(captureLeaseMs in 1..20_000)
    }
}

@Serializable @SerialName("weekly.chunk.accepted")
data class WeeklyChunkAccepted(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val context: WeeklyAssessmentContext,
    val durationMs: Long,
    val cumulativeMs: Long,
) : ServerDialogueMessage

@Serializable
@SerialName("session.ready")
data class DialogueSessionReady(
    override val apiVersion: String = API_VERSION,
    val sessionId: String,
    val providerId: String,
    val dialogueProviderId: String = providerId,
    val assessmentProviderId: String = "fake-assessment",
) : ServerDialogueMessage

@Serializable
@SerialName("asr.final")
data class AsrFinal(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val transcript: String,
) : ServerDialogueMessage

@Serializable
@SerialName("assistant.text.delta")
data class AssistantTextDelta(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val delta: String,
    val final: Boolean,
) : ServerDialogueMessage

@Serializable
@SerialName("assistant.audio.chunk")
data class AssistantAudioChunk(
    override val apiVersion: String = API_VERSION,
    val turnId: String,
    val pcmBase64: String,
    val encoding: String = "PCM_S16LE",
    val sampleRateHz: Int = 24_000,
    val channels: Int = 1,
    val final: Boolean,
) : ServerDialogueMessage {
    init {
        require(encoding == "PCM_S16LE")
        require(sampleRateHz == 16_000 || sampleRateHz == 24_000)
        require(channels == 1)
        require(pcmBase64.length in 4..MAX_BASE64_CHARS)
        val pcm = try { java.util.Base64.getDecoder().decode(pcmBase64) } catch (_: IllegalArgumentException) { throw IllegalArgumentException("Invalid PCM base64") }
        require(pcm.isNotEmpty() && pcm.size <= MAX_PCM_BYTES_PER_CHUNK && pcm.size % 2 == 0)
    }
    companion object { const val MAX_PCM_BYTES_PER_CHUNK = 48_000; const val MAX_BASE64_CHARS = 64_000 }
}

@Serializable
enum class PronunciationEvidenceStatus {
    CONFIRMED,
    ABSTAINED,
    NOT_REQUESTED,
}

@Serializable
enum class WeeklyAssessmentStatus { VALID, INVALID, ABSTAINED }

@Serializable
data class ScoringFingerprintV1(
    val providerId: String,
    val modelMajor: String,
    val scoringMode: String,
    val parameterVersion: String,
) {
    init { require(listOf(providerId, modelMajor, scoringMode, parameterVersion).all { it.matches(Regex("[A-Za-z0-9._-]{1,80}")) }) }
}

/** Scores are legal only for a completed, validated weekly run. */
@Serializable
data class WeeklyAssessmentEvaluation(
    val status: WeeklyAssessmentStatus = WeeklyAssessmentStatus.ABSTAINED,
    val invalidReason: String? = null,
    val readingCoverage: Double? = null,
    val freeSpeechValidMs: Long? = null,
    val pronunciationScore: Double? = null,
    val fluencyScore: Double? = null,
    val totalScore: Double? = null,
    val fingerprint: ScoringFingerprintV1? = null,
) { init {
    require(listOf(readingCoverage, pronunciationScore, fluencyScore, totalScore).all { it == null || it.isFinite() })
    when(status) {
        WeeklyAssessmentStatus.VALID -> { require(invalidReason == null && readingCoverage != null && readingCoverage in .9..1.0 && freeSpeechValidMs != null && freeSpeechValidMs in 60_000..120_000); val scores=listOfNotNull(pronunciationScore,fluencyScore,totalScore); require(scores.size == 3 && scores.all { it in 0.0..100.0 }); require(scores[2] == (scores[0] + scores[1]) / 2.0); require(fingerprint != null && fingerprint.providerId != "fake") }
        WeeklyAssessmentStatus.INVALID, WeeklyAssessmentStatus.ABSTAINED -> { require(readingCoverage == null && freeSpeechValidMs == null && pronunciationScore == null && fluencyScore == null && totalScore == null && fingerprint == null); if(status == WeeklyAssessmentStatus.INVALID) require(invalidReason?.matches(Regex("[A-Z0-9_]{3,80}")) == true) }
    }
} }

@Serializable
data class PronunciationEvidenceV1(
    val status: PronunciationEvidenceStatus,
    val referenceText: String? = null,
    val providerId: String? = null,
    val modelVersion: String? = null,
    val tipId: Int? = null,
    val snrDb: Double? = null,
    val clipRatio: Double? = null,
    val integrity: Double? = null,
    val alignmentRatio: Double? = null,
    val words: List<WordEvidenceV1> = emptyList(),
    val abstainReason: String? = null,
)

typealias PronunciationEvidenceSummary = PronunciationEvidenceV1

@Serializable
data class PhoneEvidenceV1(
    val phone: String,
    val score: Double? = null,
    val error: Boolean? = null,
)

@Serializable
data class WordEvidenceV1(
    val word: String,
    val score: Double? = null,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val phones: List<PhoneEvidenceV1> = emptyList(),
)

@Serializable
data class CoachingIssueV1(
    val code: String,
    val titleZh: String,
    val evidence: String,
)

@Serializable
data class ScriptedPracticeV1(
    val referenceText: String,
    val accent: String = "am",
    val instructionZh: String? = null,
)

@Serializable
data class TurnFeedbackV1(
    val assistantReplyEn: String,
    val explanationZh: String? = null,
    val primaryIssue: CoachingIssueV1? = null,
    val suggestedPractice: ScriptedPracticeV1? = null,
    val pronunciationEvidence: PronunciationEvidenceV1? = null,
    val abstainReason: String? = null,
    val providerId: String,
    val modelVersion: String? = null,
    val costFen: Long,
)

@Serializable
enum class ScriptedRetryBudgetMode { NORMAL, DEGRADED, BLOCKED }

/** Server-authoritative retry allowance.  It contains only opaque IDs and counters. */
@Serializable
data class ScriptedRetryPolicy(
    val cardId: String,
    val budgetMode: ScriptedRetryBudgetMode,
    val limit: Int,
    val used: Int,
    val remaining: Int,
    val attemptNumber: Int? = null,
    val canRetry: Boolean,
) {
    init { require(validOpaqueTurnId(cardId)); require(limit >= 0 && used >= 0 && remaining >= 0); require(remaining == (limit - used).coerceAtLeast(0)); require(attemptNumber == null || attemptNumber in 1..used) }
}

@Serializable
data class PracticeEnvelopeV1(
    val apiVersion: String = API_VERSION,
    val type: String,
    val sessionId: String,
    val turnId: String? = null,
    val seq: Long,
    val occurredAtEpochMs: Long,
    val payload: JsonObject = buildJsonObject {},
)

@Serializable
@SerialName("turn.result")
data class TurnResult(
    override val apiVersion: String = API_VERSION,
    val envelope: PracticeEnvelopeV1,
    val feedback: TurnFeedbackV1,
    /** Null (or ABSTAINED) must never be treated as a weekly score. */
    val weeklyAssessment: WeeklyAssessmentEvaluation? = null,
    val scriptedRetryPolicy: ScriptedRetryPolicy? = null,
) : ServerDialogueMessage {
    val sequence: Long get() = envelope.seq
}

@Serializable @SerialName("weekly.result")
data class WeeklyAssessmentResult(
    override val apiVersion: String = API_VERSION,
    val runId: String,
    val evaluation: WeeklyAssessmentEvaluation,
) : ServerDialogueMessage

@Serializable
@SerialName("turn.result.acknowledged")
data class TurnResultsAcknowledged(
    override val apiVersion: String = API_VERSION,
    val upToSequence: Long,
) : ServerDialogueMessage

@Serializable
@SerialName("turn.result.replay.completed")
data class TurnResultReplayCompleted(
    override val apiVersion: String = API_VERSION,
    val afterSequence: Long,
    val count: Int,
) : ServerDialogueMessage

/** The server deliberately never pretends an unavailable replay is an empty replay. */
@Serializable
@SerialName("resume.unavailable")
data class ResumeUnavailable(
    override val apiVersion: String = API_VERSION,
    val reason: String,
    val lastAckedSequence: Long? = null,
) : ServerDialogueMessage

@Serializable
@SerialName("turn.interrupted")
data class TurnInterrupted(
    override val apiVersion: String = API_VERSION,
    val turnId: String?,
) : ServerDialogueMessage

@Serializable
@SerialName("server.error")
data class DialogueError(
    override val apiVersion: String = API_VERSION,
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val scriptedRetryPolicy: ScriptedRetryPolicy? = null,
    /** Opaque correlation only; no transcript, reference, hash, or audio may enter an error. */
    val turnId: String? = null,
) : ServerDialogueMessage { init { require(turnId == null || validOpaqueTurnId(turnId)) } }
