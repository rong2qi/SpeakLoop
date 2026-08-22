package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.contract.v1.ProviderCapability
import com.fireprogram.speakloop.server.config.OfficialProviderConfig

/** Offline-only codec/event mapping. This class deliberately owns no network client or credential. */
data class ProviderAudioEvent(val codec: String, val sampleRateHz: Int, val channels: Int, val payload: ByteArray)
object OfficialProviderCodecMapper {
    fun mapPcm16Mono16k(payload: ByteArray): ProviderAudioEvent {
        require(payload.size == 3_200) { "Only one 100ms PCM16 frame may be mapped" }
        return ProviderAudioEvent("PCM_S16LE", 16_000, 1, payload.copyOf())
    }
}

interface PronunciationAssessmentProvider {
    val providerId: String
    fun capability(): ProviderCapability
    suspend fun assess(request: AssessmentRequest): Nothing
}

data class AssessmentRequest(
    val referenceText: String,
    val accent: String,
    val pcm16Mono: ByteArray,
    val sampleRateHz: Int = 16_000,
)

class OfficialDialogueProviderPort(
    override val providerId: String,
    private val displayName: String,
    private val config: OfficialProviderConfig,
) : DialogueProvider {
    override fun capability(): ProviderCapability {
        val missing = buildList {
            if (!config.enabled) add("Provider is disabled")
            if (config.enabled && config.workspaceId.isNullOrBlank()) add("workspace/app identifier is missing")
            if (config.enabled && config.appId.isNullOrBlank()) add("application identifier is missing")
            if (config.enabled && !config.hasCredential()) add("server-side credential is missing")
        }
        val availability = when {
            !config.enabled -> ProviderAvailability.DISABLED
            missing.isNotEmpty() -> ProviderAvailability.INVALID_CONFIGURATION
            else -> ProviderAvailability.NOT_IMPLEMENTED
        }
        val reasons = if (availability == ProviderAvailability.NOT_IMPLEMENTED) {
            listOf("The production adapter is intentionally not implemented in Milestone 1")
        } else {
            missing
        }
        return ProviderCapability(
            providerId = providerId,
            displayName = displayName,
            availability = availability,
            protocols = emptyList(),
            features = emptyList(),
            reasons = reasons,
        )
    }

    override suspend fun respond(request: ProviderTurnRequest): Nothing =
        throw ProviderUnavailableException(providerId)
}

class OfficialAssessmentProviderPort(
    override val providerId: String,
    private val displayName: String,
    private val config: OfficialProviderConfig,
) : PronunciationAssessmentProvider {
    override fun capability(): ProviderCapability {
        val dialoguePort = OfficialDialogueProviderPort(providerId, displayName, config).capability()
        return dialoguePort.copy(features = emptyList(), protocols = emptyList())
    }

    override suspend fun assess(request: AssessmentRequest): Nothing =
        throw ProviderUnavailableException(providerId)
}
