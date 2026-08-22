package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.contract.v1.ProviderCapability
import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.PracticeTopicV1
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceV1

/**
 * Ephemeral provider input.  Its string representation is intentionally safe for
 * diagnostics: it never includes user text, topic text, reference text, or PCM.
 */
class ProviderTurnRequest(
    val sessionId: String,
    val turnId: String,
    val text: String,
    val audioPcm16: ByteArray? = null,
    val audioKind: AudioTurnKind? = null,
    val referenceText: String? = null,
    val practiceTopic: PracticeTopicV1? = null,
    val phase: ProviderTurnPhase = ProviderTurnPhase.PRACTICE_DIALOGUE,
) {
    override fun toString(): String = "ProviderTurnRequest(sessionId=$sessionId, turnId=$turnId, audioKind=$audioKind, phase=$phase, text=<redacted>, audio=<redacted>, reference=<redacted>, practiceTopic=<redacted>)"
}

enum class ProviderTurnPhase { PRACTICE_DIALOGUE }

data class ProviderTurnResponse(
    val transcript: String,
    val assistantText: String,
    val pcmBytes: ByteArray,
    val sampleRateHz: Int,
)

interface DialogueProvider {
    val providerId: String
    fun capability(): ProviderCapability
    suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse
}

data class AssessmentTurnRequest(
    val sessionId: String, val turnId: String, val referenceText: String?, val pcm16: ByteArray,
    val kind: AudioTurnKind,
) { override fun toString() = "AssessmentRequest(sessionId=$sessionId,turnId=$turnId,kind=$kind,reference=<redacted>,pcm=<redacted>)" }
data class AssessmentResponse(val transcript: String? = null, val evidence: PronunciationEvidenceV1, val modelVersion: String, val freeSpeechFluency: Double? = null, val validSpeechMs: Long? = null)
interface AssessmentProvider {
 val providerId:String
 fun capability():ProviderCapability
 fun supports(kind: AudioTurnKind): Boolean = kind in setOf(AudioTurnKind.SCRIPTED, AudioTurnKind.WEEKLY_READING, AudioTurnKind.WEEKLY_FREE_SPEECH)
 suspend fun assess(request:AssessmentTurnRequest):AssessmentResponse
}
/** Optional transport for providers that can accept PCM while it is captured. */
interface StreamingAssessmentProvider : AssessmentProvider {
 suspend fun open(request: StreamingAssessmentOpen): AssessmentUpload
}
data class StreamingAssessmentOpen(val sessionId:String,val turnId:String,val referenceText:String?,val kind:AudioTurnKind)
interface AssessmentUpload : AutoCloseable {
 suspend fun writePcm(bytes:ByteArray)
 suspend fun finish():AssessmentResponse
 suspend fun abort()
 override fun close() {}
}
class AssessmentProviderRegistry(providers:List<AssessmentProvider>, val selectedProviderId:String) {
 private val byId=providers.associateBy{it.providerId}
 fun capabilities():List<ProviderCapability> = byId.values.map { it.capability() }.sortedBy { it.providerId }
 fun selectedCapability(): ProviderCapability? = byId[selectedProviderId]?.capability()
 fun requireAvailable(requested:String?):AssessmentProvider { val id=requested?:selectedProviderId; if(id!=selectedProviderId)throw ProviderUnavailableException(id); val p=byId[id]?:throw ProviderUnavailableException(id);if(p.capability().availability!=ProviderAvailability.AVAILABLE)throw ProviderUnavailableException(id);return p }
}

class ProviderUnavailableException(providerId: String) :
    RuntimeException("Provider '$providerId' is not available")

/** A provider may throw this only before it has attempted any outbound request. */
class ProviderPreDispatchException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)

class ProviderRegistry(
    providers: List<DialogueProvider>,
    val selectedProviderId: String,
) {
    private val providersById = providers.associateBy(DialogueProvider::providerId)

    fun capabilities(): List<ProviderCapability> = providersById.values
        .map(DialogueProvider::capability)
        .sortedBy(ProviderCapability::providerId)

    fun selectedCapability(): ProviderCapability? = providersById[selectedProviderId]?.capability()

    fun requireAvailable(requestedProviderId: String?): DialogueProvider {
        val providerId = requestedProviderId ?: selectedProviderId
        if (providerId != selectedProviderId) throw ProviderUnavailableException(providerId)
        val provider = providersById[providerId] ?: throw ProviderUnavailableException(providerId)
        if (provider.capability().availability != ProviderAvailability.AVAILABLE) {
            throw ProviderUnavailableException(providerId)
        }
        return provider
    }
}
