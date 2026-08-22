package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.server.config.OfficialProviderConfig
import java.net.URI

/** Kept for offline codec tests; it cannot create a network connection. */
interface OfficialProviderTransport { suspend fun exchange(events: List<String>): List<String> }
object UnavailableTransport : OfficialProviderTransport { override suspend fun exchange(events: List<String>): List<String> = throw ProviderUnavailableException("official-transport") }
class FixtureTransport(private val replies: List<String>) : OfficialProviderTransport { var outboundCount=0; private set; override suspend fun exchange(events: List<String>): List<String> { outboundCount+=events.size; return replies } }
data class ProviderGate(val availability: ProviderAvailability, val reasons: List<String>)

/** A configuration is not an activation. The default overload remains zero-outbound. */
object OfficialProviderGate {
    fun evaluate(id: String, c: OfficialProviderConfig): ProviderGate = evaluate(id, c, transportInstalled = false)
    fun evaluate(id: String, c: OfficialProviderConfig, transportInstalled: Boolean): ProviderGate {
        if (!c.enabled) return ProviderGate(ProviderAvailability.DISABLED, listOf("PROVIDER_DISABLED"))
        val missing = buildList {
            if (id !in setOf("alibaba", "tencent_soe_n")) add("PROVIDER_ROLE_FORBIDDEN")
            if (id == "alibaba" && !safeWorkspace(c.workspaceId)) add("WORKSPACE_MISSING")
            if (id == "tencent_soe_n" && !safeId(c.appId)) add("APPLICATION_MISSING")
            if (!c.hasCredential() || (id == "tencent_soe_n" && !safeId(c.credentialId))) add("CREDENTIAL_MISSING")
            if (!safeModel(id, c.model)) add("MODEL_MISSING")
            if (!c.activationApproved || !valid(c.privacyApprovalId) || !valid(c.pricingVersion) || !valid(c.spikeApprovalId) || !valid(c.evalApprovalId) || !sha(c.termsHash) || !date(c.termsApprovedOn)) add("PRIVACY_OR_APPROVAL_MISSING")
            if (!sha(c.spikeEvidenceSha256) || (id == "alibaba" && (c.approvedDialogueSamples ?: 0) < 200) || (id == "tencent_soe_n" && (c.approvedAssessmentSamples ?: 0) < 50)) add("SPIKE_EVIDENCE_MISSING")
            if ((c.fixedTurnCostFen ?: 0) !in 1..20_000) add("FIXED_COST_MISSING")
            if (listOf(c.optionalRecording,c.contentLogging,c.audioUrl,c.training,c.ownObjectStorage).any { it != false }) add("OPTIONAL_DATA_RETENTION_FORBIDDEN")
            if (!exactEndpoint(id, c)) add("ENDPOINT_NOT_ALLOWLISTED")
        }
        if (missing.isNotEmpty()) return ProviderGate(ProviderAvailability.INVALID_CONFIGURATION, missing)
        return if (transportInstalled) ProviderGate(ProviderAvailability.AVAILABLE, emptyList())
        else ProviderGate(ProviderAvailability.NOT_IMPLEMENTED, listOf("OUTBOUND_TRANSPORT_NOT_INSTALLED"))
    }
    internal fun safeId(v: String?) = v != null && Regex("[A-Za-z0-9_-]{1,128}").matches(v)
    internal fun safeWorkspace(v: String?) = v != null && Regex("[a-z0-9-]{1,63}").matches(v)
    internal fun safeModel(id: String, v: String?) = when (id) {
        "alibaba" -> v in setOf("qwen-audio-3.0-realtime-plus", "qwen-audio-3.0-realtime-flash")
        "tencent_soe_n" -> v == "16k_en"
        else -> false
    }
    private fun valid(v: String?) = v != null && v.length in 1..128 && v.none { it.code < 32 }
    private fun sha(v: String?) = v != null && Regex("[0-9a-fA-F]{64}").matches(v)
    private fun date(v: String?) = runCatching { java.time.LocalDate.parse(v) }.isSuccess
    internal fun exactEndpoint(id: String, c: OfficialProviderConfig): Boolean {
        val value = c.endpoint ?: return false
        if (value.any { it == '\\' || it.code < 32 }) return false
        val u = runCatching { URI(value) }.getOrNull() ?: return false
        if (u.scheme != "wss" || u.port != -1 || u.rawUserInfo != null || u.rawFragment != null) return false
        return when (id) {
            "alibaba" -> u.host == "${c.workspaceId}.cn-beijing.maas.aliyuncs.com" && u.rawPath == "/api-ws/v1/realtime" && u.rawQuery == "model=${c.model}"
            "tencent_soe_n" -> u.host == "soe.cloud.tencent.com" && u.rawPath == "/soe/api/${c.appId}" && u.rawQuery == null
            else -> false
        }
    }
}

object OfficialProviderCatalog { const val ALIBABA_LEGACY_ASSESSMENT="DISQUALIFIED_PRIVACY"; const val TRTC="FALLBACK_SPIKE_ONLY" }
class ProviderCostPolicy(private val allowed:Map<String,Long>) { init { require(allowed.keys.all{it in setOf("alibaba","tencent_soe_n")});require(allowed.values.all{it in 1..20_000}) }; fun fixedCostFen(id:String):Long=allowed[id]?:throw ProviderUnavailableException(id) }
