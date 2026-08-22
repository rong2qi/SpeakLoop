package com.fireprogram.speakloop.server.config

import java.nio.file.Path
import kotlin.io.path.Path

private const val ABSOLUTE_MONTHLY_BUDGET_CEILING_FEN = 20_000L

/** Value object that is safe to include in diagnostics. */
class SecretValue private constructor(private val value: String) {
    internal fun reveal(): String = value
    fun isBlank(): Boolean = value.isBlank()
    override fun toString(): String = "<redacted>"
    companion object { fun of(value: String?): SecretValue? = value?.let(::SecretValue) }
}

class OfficialProviderConfig(
    val enabled: Boolean,
    val workspaceId: String?,
    val appId: String?,
    apiKey: String?,
    /** Explicitly supplied endpoint; it is allowlisted before any transport can be enabled. */
    val endpoint: String? = null,
    val model: String? = null,
    val activationApproved: Boolean = false,
    val fixedTurnCostFen: Long? = null,
    val privacyApprovalId: String? = null, val termsHash: String? = null, val termsApprovedOn: String? = null,
    val pricingVersion: String? = null, val spikeApprovalId: String? = null, val evalApprovalId: String? = null,
    val approvedDialogueSamples: Int? = null, val approvedAssessmentSamples: Int? = null,
    val spikeEvidenceSha256: String? = null,
    val optionalRecording: Boolean? = null, val contentLogging: Boolean? = null, val audioUrl: Boolean? = null,
    val training: Boolean? = null, val ownObjectStorage: Boolean? = null, val credentialId: String? = null,
) {
    private val credential: SecretValue? = SecretValue.of(apiKey)
    fun hasCredential(): Boolean = credential?.isBlank() == false
    internal fun withCredential(block: (SecretValue) -> Unit) { credential?.let(block) ?: throw IllegalStateException("credential missing") }
    fun safelyCopy(enabled: Boolean = this.enabled, endpoint: String? = this.endpoint, model: String? = this.model): OfficialProviderConfig = OfficialProviderConfig(enabled, workspaceId, appId, null, endpoint, model, activationApproved, fixedTurnCostFen, privacyApprovalId, termsHash, termsApprovedOn, pricingVersion, spikeApprovalId, evalApprovalId, approvedDialogueSamples, approvedAssessmentSamples, spikeEvidenceSha256, optionalRecording, contentLogging, audioUrl, training, ownObjectStorage, credentialId)
    override fun toString(): String = "OfficialProviderConfig(enabled=$enabled, workspaceId=${workspaceId?.let { "<configured>" }}, appId=${appId?.let { "<configured>" }}, apiKey=<redacted>, endpoint=${endpoint?.let { "<configured>" }}, model=${model?.let { "<configured>" }})"
}

data class AppConfig(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val databasePath: Path = Path("data", "oral-practice.db"),
    val monthlyBudgetLimitFen: Long = ABSOLUTE_MONTHLY_BUDGET_CEILING_FEN,
    val fixedMonthlyCostFen: Long = 0L,
    val defaultSessionReservationFen: Long = 100L,
    val sessionTtlSeconds: Long = 7_200L,
    val pairingTtlSeconds: Long = 300L,
    val authTokenTtlSeconds: Long = 2_592_000L,
    val selectedProviderId: String = "fake",
    /** Independently pinned at session creation; unsupported choices fail closed. */
    val selectedAssessmentProviderId: String = "fake-assessment",
    val fakeProviderEnabled: Boolean = true,
    val alibaba: OfficialProviderConfig = OfficialProviderConfig(false, null, null, null),
    val tencent: OfficialProviderConfig = OfficialProviderConfig(false, null, null, null),
) {
    init {
        require(port in 1..65_535) { "SERVER_PORT must be between 1 and 65535" }
        require(monthlyBudgetLimitFen in 1..ABSOLUTE_MONTHLY_BUDGET_CEILING_FEN) {
            "APP_MONTHLY_BUDGET_FEN must be between 1 and $ABSOLUTE_MONTHLY_BUDGET_CEILING_FEN"
        }
        require(defaultSessionReservationFen in 1..monthlyBudgetLimitFen) {
            "APP_SESSION_RESERVE_FEN must be positive and no greater than the monthly budget"
        }
        require(fixedMonthlyCostFen in 0..monthlyBudgetLimitFen) {
            "APP_FIXED_MONTHLY_FEN must be non-negative and no greater than the monthly budget"
        }
        require(sessionTtlSeconds in 60..86_400) { "APP_SESSION_TTL_SECONDS is outside the safe range" }
        require(pairingTtlSeconds in 60..1_800) { "APP_PAIRING_TTL_SECONDS is outside the safe range" }
        require(authTokenTtlSeconds in 300..31_536_000) { "APP_AUTH_TOKEN_TTL_SECONDS is outside the safe range" }
        require(selectedProviderId in setOf("fake", "alibaba")) {
            "APP_PROVIDER must be fake or alibaba"
        }
        require(selectedAssessmentProviderId in setOf("fake-assessment", "tencent_soe_n")) {
            "APP_ASSESSMENT_PROVIDER must be fake-assessment or tencent_soe_n"
        }
    }

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): AppConfig = AppConfig(
            host = environment["SERVER_HOST"] ?: "0.0.0.0",
            port = environment.longValue("SERVER_PORT", 8080).toInt(),
            databasePath = Path(environment["APP_DATABASE_PATH"] ?: "data/oral-practice.db"),
            monthlyBudgetLimitFen = environment.longValue("APP_MONTHLY_BUDGET_FEN", 20_000),
            fixedMonthlyCostFen = environment.longValue("APP_FIXED_MONTHLY_FEN", 0),
            defaultSessionReservationFen = environment.longValue("APP_SESSION_RESERVE_FEN", 100),
            sessionTtlSeconds = environment.longValue("APP_SESSION_TTL_SECONDS", 7_200),
            pairingTtlSeconds = environment.longValue("APP_PAIRING_TTL_SECONDS", 300),
            authTokenTtlSeconds = environment.longValue("APP_AUTH_TOKEN_TTL_SECONDS", 2_592_000),
            selectedProviderId = (environment["APP_PROVIDER"] ?: "fake").lowercase(),
            selectedAssessmentProviderId = (environment["APP_ASSESSMENT_PROVIDER"] ?: "fake-assessment").lowercase(),
            fakeProviderEnabled = environment.booleanValue("APP_FAKE_PROVIDER_ENABLED", true),
            alibaba = OfficialProviderConfig(
                enabled = environment.booleanValue("ALIBABA_PROVIDER_ENABLED", false),
                workspaceId = environment["ALIBABA_WORKSPACE_ID"],
                appId = environment["ALIBABA_APP_ID"],
                apiKey = environment["ALIBABA_API_KEY"],
                endpoint = environment["ALIBABA_REALTIME_ENDPOINT"],
                model = environment["ALIBABA_REALTIME_MODEL"],
                activationApproved = environment.booleanValue("ALIBABA_ACTIVATION_APPROVED", false),
                fixedTurnCostFen = environment.optionalPositiveLong("ALIBABA_FIXED_TURN_COST_FEN"),
                privacyApprovalId = environment["ALIBABA_PRIVACY_APPROVAL_ID"], termsHash = environment["ALIBABA_TERMS_HASH"], termsApprovedOn = environment["ALIBABA_TERMS_APPROVED_ON"], pricingVersion = environment["ALIBABA_PRICING_VERSION"], spikeApprovalId = environment["ALIBABA_SPIKE_APPROVAL_ID"], evalApprovalId = environment["ALIBABA_EVAL_APPROVAL_ID"], approvedDialogueSamples = environment.optionalNonNegativeInt("ALIBABA_SPIKE_DIALOGUE_SAMPLES"), approvedAssessmentSamples = environment.optionalNonNegativeInt("ALIBABA_SPIKE_ASSESSMENT_SAMPLES"), spikeEvidenceSha256 = environment["ALIBABA_SPIKE_EVIDENCE_SHA256"], optionalRecording = environment.optionalBoolean("ALIBABA_OPTIONAL_RECORDING"), contentLogging = environment.optionalBoolean("ALIBABA_CONTENT_LOGGING"), audioUrl = environment.optionalBoolean("ALIBABA_AUDIO_URL"), training = environment.optionalBoolean("ALIBABA_TRAINING"), ownObjectStorage = environment.optionalBoolean("ALIBABA_OWN_OBJECT_STORAGE"),
            ),
            tencent = OfficialProviderConfig(
                enabled = environment.booleanValue("TENCENT_PROVIDER_ENABLED", false),
                workspaceId = null,
                appId = environment["TENCENT_APP_ID"],
                apiKey = environment["TENCENT_SECRET_KEY"],
                credentialId = environment["TENCENT_SECRET_ID"],
                endpoint = environment["TENCENT_SOE_N_ENDPOINT"],
                model = environment["TENCENT_SOE_N_ENGINE"],
                activationApproved = environment.booleanValue("TENCENT_ACTIVATION_APPROVED", false),
                fixedTurnCostFen = environment.optionalPositiveLong("TENCENT_FIXED_TURN_COST_FEN"),
                privacyApprovalId = environment["TENCENT_PRIVACY_APPROVAL_ID"], termsHash = environment["TENCENT_TERMS_HASH"], termsApprovedOn = environment["TENCENT_TERMS_APPROVED_ON"], pricingVersion = environment["TENCENT_PRICING_VERSION"], spikeApprovalId = environment["TENCENT_SPIKE_APPROVAL_ID"], evalApprovalId = environment["TENCENT_EVAL_APPROVAL_ID"], approvedDialogueSamples = environment.optionalNonNegativeInt("TENCENT_SPIKE_DIALOGUE_SAMPLES"), approvedAssessmentSamples = environment.optionalNonNegativeInt("TENCENT_SPIKE_ASSESSMENT_SAMPLES"), spikeEvidenceSha256 = environment["TENCENT_SPIKE_EVIDENCE_SHA256"], optionalRecording = environment.optionalBoolean("TENCENT_OPTIONAL_RECORDING"), contentLogging = environment.optionalBoolean("TENCENT_CONTENT_LOGGING"), audioUrl = environment.optionalBoolean("TENCENT_AUDIO_URL"), training = environment.optionalBoolean("TENCENT_TRAINING"), ownObjectStorage = environment.optionalBoolean("TENCENT_OWN_OBJECT_STORAGE"),
            ),
        )
    }
}

private fun Map<String, String>.longValue(name: String, default: Long): Long =
    get(name)?.toLongOrNull() ?: if (containsKey(name)) {
        throw IllegalArgumentException("$name must be an integer")
    } else {
        default
    }

private fun Map<String, String>.booleanValue(name: String, default: Boolean): Boolean = when (val value = get(name)) {
    null -> default
    "true", "TRUE", "1" -> true
    "false", "FALSE", "0" -> false
    else -> throw IllegalArgumentException("$name must be true or false")
}

private fun Map<String, String>.optionalPositiveLong(name: String): Long? = when (val value = get(name)) {
    null -> null
    else -> value.toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("$name must be a positive integer")
}
private fun Map<String,String>.optionalBoolean(name:String):Boolean? = if(!containsKey(name)) null else booleanValue(name,false)
private fun Map<String, String>.optionalNonNegativeInt(name: String): Int? = when (val value = get(name)) {
    null -> null
    else -> value.toIntOrNull()?.takeIf { it >= 0 } ?: throw IllegalArgumentException("$name must be a non-negative integer")
}
