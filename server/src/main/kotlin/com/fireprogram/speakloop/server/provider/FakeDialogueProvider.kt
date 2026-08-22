package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.contract.v1.ProviderCapability

class FakeDialogueProvider(
    private val enabled: Boolean,
) : DialogueProvider {
    override val providerId: String = "fake"

    override fun capability(): ProviderCapability = ProviderCapability(
        providerId = providerId,
        displayName = "Deterministic fake provider",
        availability = if (enabled) ProviderAvailability.AVAILABLE else ProviderAvailability.DISABLED,
        protocols = listOf("websocket-json-v1"),
        features = listOf("deterministic-text", "silent-pcm", "turn-result-replay"),
        reasons = if (enabled) emptyList() else listOf("APP_FAKE_PROVIDER_ENABLED is false"),
    )

    override suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse {
        if (!enabled) throw ProviderUnavailableException(providerId)
        if (request.audioPcm16 != null) return ProviderTurnResponse(
            transcript = "[local fake audio received]",
            assistantText = "Thanks for practicing. Let's continue.",
            pcmBytes = ByteArray(960), sampleRateHz = 24_000,
        )
        val normalized = request.text.trim().replace(Regex("\\s+"), " ")
        require(normalized.isNotEmpty()) { "Turn text must not be blank" }
        require(normalized.length <= 500) { "Turn text exceeds 500 characters" }
        return ProviderTurnResponse(
            transcript = normalized,
            assistantText = "Practice echo: $normalized",
            pcmBytes = ByteArray(960), // 20 ms of deterministic 24 kHz mono PCM16 silence.
            sampleRateHz = 24_000,
        )
    }
}
