@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.fireprogram.speakloop.contract.v1

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.EncodeDefault

@Serializable
data class CreateSessionRequest(
    val apiVersion: String = API_VERSION,
    val providerId: String? = null,
    /** Explicit dialogue selection; providerId remains the legacy alias. */
    val dialogueProviderId: String? = null,
    /** Explicit pronunciation-assessment selection. */
    val assessmentProviderId: String? = null,
    val requestedReservationFen: Long? = null,
    /** Missing on pre-weekly clients: a normal practice session is the safe default. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val purpose: SessionPurpose = SessionPurpose.PRACTICE,
    /** Null is the backwards-compatible default daily catalog topic. */
    val practiceTopic: PracticeTopicV1? = null,
)

@Serializable
enum class SessionPurpose { PRACTICE, WEEKLY }

@Serializable
sealed interface MediaSpecV1

@Serializable
data class AudioFormatV1(
    val codec: String = "PCM_S16LE",
    val sampleRateHz: Int = 16_000,
    val channels: Int = 1,
    val frameDurationMs: Int = 100,
)

@Serializable
@SerialName("proxy")
data class ProxyMediaSpec(
    val wsPath: String,
    val audio: AudioFormatV1 = AudioFormatV1(),
) : MediaSpecV1

@Serializable
@SerialName("direct")
data class DirectMediaSpec(
    val protocol: String,
    val endpoint: String,
    val ephemeralToken: String,
    val tokenExpiresAtEpochMs: Long,
    val audio: AudioFormatV1 = AudioFormatV1(),
) : MediaSpecV1

@Serializable
data class RecoveryCapabilityV1(
    val supported: Boolean,
    val windowSeconds: Long,
    val lastAckedSeq: Long? = null,
)

@Serializable
data class SessionDescriptorV1(
    val apiVersion: String = API_VERSION,
    val sessionId: String,
    val providerId: String,
    val controlWsPath: String,
    val media: MediaSpecV1,
    val reservationId: String,
    val reservedFen: Long,
    val expiresAtEpochMs: Long,
    val recovery: RecoveryCapabilityV1,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val purpose: SessionPurpose = SessionPurpose.PRACTICE,
    val dialogueProviderId: String = providerId,
    val assessmentProviderId: String = "fake-assessment",
)

typealias SessionResponse = SessionDescriptorV1

@Serializable
data class CloseSessionResponse(
    val apiVersion: String = API_VERSION,
    val sessionId: String,
    val chargedFen: Long,
    val releasedFen: Long,
)

@Serializable
data class BudgetSnapshotV1(
    val apiVersion: String = API_VERSION,
    val currency: String = "CNY",
    val month: String,
    val limitFen: Long,
    val fixedFen: Long,
    val committedFen: Long,
    val reservedFen: Long,
    val projectedFen: Long,
    val availableFen: Long,
    val warningLevel: BudgetWarningLevel,
    val newCloudSessionsAllowed: Boolean,
    val failClosed: Boolean = true,
)

typealias BudgetResponse = BudgetSnapshotV1

@Serializable
enum class BudgetWarningLevel {
    NORMAL,
    WARNING,
    CRITICAL,
    BLOCKED,
}
