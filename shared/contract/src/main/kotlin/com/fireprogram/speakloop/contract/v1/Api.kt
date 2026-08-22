package com.fireprogram.speakloop.contract.v1

import kotlinx.serialization.Serializable

const val API_VERSION: String = "1.0"

object ApiPaths {
    const val ROOT = "/api/v1"
    const val HEALTH = "$ROOT/health"
    const val CAPABILITIES = "$ROOT/capabilities"
    const val PAIR = "$ROOT/pair"
    const val SESSION = "$ROOT/session"
    const val BUDGET = "$ROOT/budget"
    const val DIALOGUE_WS = "$ROOT/ws/dialogue"
}

@Serializable
data class ApiError(
    val apiVersion: String = API_VERSION,
    val code: String,
    val message: String,
    val retryable: Boolean = false,
    val requestId: String? = null,
)

@Serializable
enum class ServiceStatus {
    UP,
    DEGRADED,
}

@Serializable
data class HealthResponse(
    val apiVersion: String = API_VERSION,
    val status: ServiceStatus,
    val ready: Boolean,
    val databaseReady: Boolean,
    val selectedProviderReady: Boolean,
    val serverTimeEpochMs: Long,
)

@Serializable
enum class ProviderAvailability {
    AVAILABLE,
    DISABLED,
    INVALID_CONFIGURATION,
    NOT_IMPLEMENTED,
}

@Serializable
data class ProviderCapability(
    val providerId: String,
    val displayName: String,
    val availability: ProviderAvailability,
    val protocols: List<String> = emptyList(),
    val features: List<String> = emptyList(),
    val reasons: List<String> = emptyList(),
)

@Serializable
data class CapabilitiesResponse(
    val apiVersion: String = API_VERSION,
    val selectedProviderId: String,
    val providers: List<ProviderCapability>,
    val monthlyBudgetLimitFen: Long,
    val turnResultReplayIsDurable: Boolean = false,
)
