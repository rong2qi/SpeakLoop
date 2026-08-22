package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.server.config.OfficialProviderConfig
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OfficialProviderPortTest {
    @Test
    fun `official port reports disabled and invalid configuration honestly`() {
        val disabled = port(OfficialProviderConfig(false, null, null, null))
        val invalid = port(OfficialProviderConfig(true, "workspace", null, null))

        assertEquals(ProviderAvailability.DISABLED, disabled.capability().availability)
        assertEquals(ProviderAvailability.INVALID_CONFIGURATION, invalid.capability().availability)
    }

    @Test
    fun `complete credentials still report not implemented and cannot answer`() = runTest {
        val provider = port(OfficialProviderConfig(true, "workspace", "app", "server-secret"))

        assertEquals(ProviderAvailability.NOT_IMPLEMENTED, provider.capability().availability)
        assertFailsWith<ProviderUnavailableException> {
            provider.respond(ProviderTurnRequest("session", "turn", "hello"))
        }
    }

    @Test fun `offline mapper has no provider activation path`() {
        val event = OfficialProviderCodecMapper.mapPcm16Mono16k(ByteArray(3200))
        assertEquals("PCM_S16LE", event.codec)
        assertEquals(16_000, event.sampleRateHz)
    }

    private fun port(config: OfficialProviderConfig) = OfficialDialogueProviderPort(
        providerId = "alibaba",
        displayName = "Alibaba test port",
        config = config,
    )
}
