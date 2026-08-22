package com.fireprogram.speakloop.server.auth

import com.fireprogram.speakloop.contract.v1.PairRequest
import com.fireprogram.speakloop.contract.v1.PairResponse
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.util.EpochClock
import com.fireprogram.speakloop.server.util.IdGenerator
import com.fireprogram.speakloop.server.util.sha256
import java.security.MessageDigest

data class AuthenticatedDevice(val deviceId: String)
data class PairingWindow(val pairingId: String, val pairingCode: String, val expiresAtEpochMs: Long)

class InvalidPairingException : RuntimeException("The pairing challenge is invalid, expired, or already used")
class PairingWindowUnavailableException : RuntimeException("A device is already paired; use the local CLI --replace option")

/** Pairing codes are generated only by the server owner's local CLI. */
class AuthService(
    private val database: SqliteDatabase,
    private val clock: EpochClock,
    private val ids: IdGenerator,
    private val pairingTtlMs: Long,
    private val tokenTtlMs: Long,
) {
    fun openPairingWindow(replaceExisting: Boolean): PairingWindow {
        val now = clock.nowEpochMs()
        val pairingId = ids.id("pair")
        val code = ids.pairingCode()
        val expiresAt = now + pairingTtlMs
        database.immediateTransaction { connection ->
            if (!replaceExisting && activeDeviceExists(connection, now)) throw PairingWindowUnavailableException()
            // A local operator can open only one usable window at a time. Closing
            // old windows here prevents a stale terminal code from being paired.
            connection.prepareStatement(
                "UPDATE pairing_challenges SET consumed_at_ms = ?, closed_reason = 'REPLACED' WHERE consumed_at_ms IS NULL",
            ).use { statement ->
                statement.setLong(1, now)
                statement.executeUpdate()
            }
            connection.prepareStatement(
                """INSERT INTO pairing_challenges(
                    pairing_id, device_id, display_name, code_hash, replace_existing, expires_at_ms, closed_reason
                ) VALUES (?, '', '', ?, ?, ?, NULL)""",
            ).use { statement ->
                statement.setString(1, pairingId)
                statement.setString(2, sha256(code))
                statement.setInt(3, if (replaceExisting) 1 else 0)
                statement.setLong(4, expiresAt)
                statement.executeUpdate()
            }
        }
        return PairingWindow(pairingId, code, expiresAt)
    }

    fun pair(request: PairRequest): PairResponse {
        require(request.deviceId.matches(Regex("[A-Za-z0-9._:-]{3,128}"))) { "deviceId is invalid" }
        require(request.displayName.isNotBlank() && request.displayName.length <= 80) { "displayName is invalid" }
        val now = clock.nowEpochMs()
        val rawToken = ids.accessToken()
        database.immediateTransaction { connection ->
            val challenge = connection.prepareStatement(
                "SELECT code_hash, expires_at_ms, consumed_at_ms, replace_existing FROM pairing_challenges WHERE consumed_at_ms IS NULL ORDER BY expires_at_ms DESC LIMIT 1",
            ).use { statement ->
                statement.executeQuery().use { result ->
                    if (!result.next()) null else PairingRecord(
                        result.getString("code_hash"), result.getLong("expires_at_ms"),
                        result.getObject("consumed_at_ms") != null, result.getInt("replace_existing") == 1,
                    )
                }
            } ?: throw InvalidPairingException()
            val suppliedHash = sha256(request.pairingCode)
            if (challenge.consumed || challenge.expiresAtMs <= now || !MessageDigest.isEqual(
                    challenge.codeHash.toByteArray(Charsets.UTF_8), suppliedHash.toByteArray(Charsets.UTF_8),
                )
            ) throw InvalidPairingException()
            if (!challenge.replaceExisting && activeDeviceExists(connection, now)) throw PairingWindowUnavailableException()
            if (challenge.replaceExisting) {
                connection.prepareStatement("UPDATE auth_tokens SET revoked_at_ms = ? WHERE revoked_at_ms IS NULL").use {
                    it.setLong(1, now); it.executeUpdate()
                }
            }
            connection.prepareStatement(
                "UPDATE pairing_challenges SET device_id = ?, display_name = ?, consumed_at_ms = ? WHERE code_hash = ? AND consumed_at_ms IS NULL",
            ).use { statement ->
                statement.setString(1, request.deviceId); statement.setString(2, request.displayName.trim())
                statement.setLong(3, now); statement.setString(4, challenge.codeHash)
                if (statement.executeUpdate() != 1) throw InvalidPairingException()
            }
            connection.prepareStatement(
                "INSERT INTO auth_tokens(token_hash, device_id, created_at_ms, expires_at_ms) VALUES (?, ?, ?, ?)",
            ).use { statement ->
                statement.setString(1, sha256(rawToken)); statement.setString(2, request.deviceId)
                statement.setLong(3, now); statement.setLong(4, now + tokenTtlMs); statement.executeUpdate()
            }
        }
        return PairResponse(accessToken = rawToken, expiresAtEpochMs = now + tokenTtlMs, deviceId = request.deviceId)
    }

    fun authenticate(rawToken: String): AuthenticatedDevice? = runCatching {
        val now = clock.nowEpochMs()
        database.read { connection ->
            connection.prepareStatement(
                "SELECT device_id FROM auth_tokens WHERE token_hash = ? AND expires_at_ms > ? AND revoked_at_ms IS NULL",
            ).use { statement ->
                statement.setString(1, sha256(rawToken)); statement.setLong(2, now)
                statement.executeQuery().use { result -> if (result.next()) AuthenticatedDevice(result.getString("device_id")) else null }
            }
        }
    }.getOrNull()

    private fun activeDeviceExists(connection: java.sql.Connection, now: Long): Boolean = connection.prepareStatement(
        "SELECT 1 FROM auth_tokens WHERE expires_at_ms > ? AND revoked_at_ms IS NULL LIMIT 1",
    ).use { statement ->
        statement.setLong(1, now)
        statement.executeQuery().use { it.next() }
    }

    private data class PairingRecord(val codeHash: String, val expiresAtMs: Long, val consumed: Boolean, val replaceExisting: Boolean)
}
