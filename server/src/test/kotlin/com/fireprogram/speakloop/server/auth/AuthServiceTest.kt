package com.fireprogram.speakloop.server.auth

import com.fireprogram.speakloop.contract.v1.PairRequest
import com.fireprogram.speakloop.server.DeterministicIdGenerator
import com.fireprogram.speakloop.server.MutableEpochClock
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.util.SecureIdGenerator
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class AuthServiceTest {
    @TempDir lateinit var tempDir: Path
    @Test fun `normal window rejects a second device and replace revokes first token`() {
        val auth = AuthService(SqliteDatabase(tempDir.resolve("auth.db")), MutableEpochClock(), DeterministicIdGenerator(), 300_000, 1_000_000)
        val first = auth.openPairingWindow(false)
        val token = auth.pair(PairRequest(deviceId = "device-one", displayName = "One", pairingCode = first.pairingCode)).accessToken
        assertFailsWith<PairingWindowUnavailableException> { auth.openPairingWindow(false) }
        val replacement = auth.openPairingWindow(true)
        auth.pair(PairRequest(deviceId = "device-two", displayName = "Two", pairingCode = replacement.pairingCode))
        assertNull(auth.authenticate(token))
    }

    @Test fun `new local window closes prior unused code`() {
        val auth = AuthService(SqliteDatabase(tempDir.resolve("windows.db")), MutableEpochClock(), SecureIdGenerator(), 300_000, 1_000_000)
        val old = auth.openPairingWindow(false)
        val fresh = auth.openPairingWindow(false)
        assertFailsWith<InvalidPairingException> {
            auth.pair(PairRequest(deviceId = "device-old", displayName = "Old", pairingCode = old.pairingCode))
        }
        auth.pair(PairRequest(deviceId = "device-new", displayName = "New", pairingCode = fresh.pairingCode))
    }
}
