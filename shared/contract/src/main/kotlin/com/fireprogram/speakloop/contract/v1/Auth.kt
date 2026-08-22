package com.fireprogram.speakloop.contract.v1

import kotlinx.serialization.Serializable

@Serializable
data class PairRequest(
    val apiVersion: String = API_VERSION,
    val deviceId: String,
    val displayName: String,
    /** Code shown only by the server owner's local CLI. */
    val pairingCode: String,
)

@Serializable
data class PairResponse(
    val apiVersion: String = API_VERSION,
    val accessToken: String,
    val tokenType: String = "Bearer",
    val expiresAtEpochMs: Long,
    val deviceId: String,
)
