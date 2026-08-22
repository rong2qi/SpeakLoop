package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.contract.v1.ProviderCapability

/**
 * Server-owned allowlist. Providers and provider responses cannot express a price.
 * An operation is charged only when its pinned capability is currently available and
 * its exact provider id appears in this table.
 */
enum class ProviderOperation { DIALOGUE, SCRIPTED_ASSESSMENT, WEEKLY_READING, WEEKLY_FREE_SPEECH }

class ProviderPricing(private val fixedFen: Map<Pair<String, ProviderOperation>, Long>) {
    init { fixedFen.values.forEach { require(it in 1..20_000) } }

    fun fixedCostFen(providerId: String, operation: ProviderOperation, capability: ProviderCapability): Long {
        check(capability.providerId == providerId) { "Provider capability does not match the pinned provider" }
        check(capability.availability == ProviderAvailability.AVAILABLE) { "Provider is unavailable" }
        return fixedFen[providerId to operation]
            ?: throw IllegalStateException("No server pricing policy exists for this provider operation")
    }

    companion object {
        fun fromConfig(config: com.fireprogram.speakloop.server.config.AppConfig): ProviderPricing {
            val prices = defaults().fixedFen.toMutableMap()
            if (OfficialProviderGate.evaluate("alibaba", config.alibaba, true).availability == ProviderAvailability.AVAILABLE) {
                prices["alibaba" to ProviderOperation.DIALOGUE] = requireNotNull(config.alibaba.fixedTurnCostFen)
            }
            if (OfficialProviderGate.evaluate("tencent_soe_n", config.tencent, true).availability == ProviderAvailability.AVAILABLE) {
                val fixed = requireNotNull(config.tencent.fixedTurnCostFen)
                prices["tencent_soe_n" to ProviderOperation.SCRIPTED_ASSESSMENT] = fixed
                prices["tencent_soe_n" to ProviderOperation.WEEKLY_READING] = fixed
                prices["tencent_soe_n" to ProviderOperation.WEEKLY_FREE_SPEECH] = fixed
            }
            return ProviderPricing(prices)
        }
        fun defaults(): ProviderPricing = ProviderPricing(
            mapOf(
                ("fake" to ProviderOperation.DIALOGUE) to 1L,
                ("fake-assessment" to ProviderOperation.SCRIPTED_ASSESSMENT) to 1L,
                ("fake-assessment" to ProviderOperation.WEEKLY_READING) to 1L,
                ("fake-assessment" to ProviderOperation.WEEKLY_FREE_SPEECH) to 1L,
            ),
        )
    }
}
