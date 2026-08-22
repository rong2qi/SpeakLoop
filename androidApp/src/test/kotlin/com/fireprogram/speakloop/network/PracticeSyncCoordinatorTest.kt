package com.fireprogram.speakloop.network

import com.fireprogram.speakloop.contract.v1.AckTurnResults
import com.fireprogram.speakloop.contract.v1.AsrFinal
import com.fireprogram.speakloop.contract.v1.ClientDialogueMessage
import com.fireprogram.speakloop.contract.v1.CoachingIssueV1
import com.fireprogram.speakloop.contract.v1.PracticeEnvelopeV1
import com.fireprogram.speakloop.contract.v1.ResumeUnavailable
import com.fireprogram.speakloop.contract.v1.ServerDialogueMessage
import com.fireprogram.speakloop.contract.v1.TurnFeedbackV1
import com.fireprogram.speakloop.contract.v1.TurnResult
import com.fireprogram.speakloop.data.local.EncryptedPracticeRepository
import com.fireprogram.speakloop.data.local.PracticeRecordEntity
import com.fireprogram.speakloop.data.local.PracticeRecordStore
import com.fireprogram.speakloop.security.CryptoDomain
import com.fireprogram.speakloop.security.CryptoEngine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PracticeSyncCoordinatorTest {
    @Test fun `ASR transcript is retained and result is acknowledged only after persistence`() = runTest {
        val store = InMemoryStore()
        val channel = FakeChannel()
        val coordinator = PracticeSyncCoordinator(EncryptedPracticeRepository(store, PlainCrypto), channel, { 100 })

        coordinator.onServerMessage(AsrFinal(turnId = "t1", transcript = "hello there"))
        assertEquals(PracticeSyncState.Active, coordinator.onServerMessage(result(1, "t1")))
        assertEquals("hello there", EncryptedPracticeRepository(store, PlainCrypto).load("t1")?.transcript)
        assertEquals(listOf(1L), channel.acks)

        coordinator.onServerMessage(result(1, "t1"))
        assertEquals(listOf(1L), channel.acks)
    }

    @Test fun `failed persistence never ACKs and resume unavailable requires new session`() = runTest {
        val channel = FakeChannel()
        val repo = EncryptedPracticeRepository(FailingStore, PlainCrypto)
        val coordinator = PracticeSyncCoordinator(repo, channel)

        assertEquals(PracticeSyncState.LocalPersistenceFailed(1), coordinator.onServerMessage(result(1, "t1")))
        assertTrue(channel.acks.isEmpty())
        assertEquals(PracticeSyncState.NewSessionRequired("expired"), coordinator.onServerMessage(ResumeUnavailable(reason = "expired")))
    }

    @Test fun `out of order persistence acknowledges only advanced contiguous frontier and retries failed ACK`() = runTest {
        val store = InMemoryStore(); val channel = FakeChannel(failFirstAck = true)
        val coordinator = PracticeSyncCoordinator(EncryptedPracticeRepository(store, PlainCrypto), channel)

        assertEquals(PracticeSyncState.Active, coordinator.onServerMessage(result(2, "t2")))
        assertTrue(channel.acks.isEmpty())
        assertEquals(PracticeSyncState.AckPending(2), coordinator.onServerMessage(result(1, "t1")))
        assertTrue(channel.acks.isEmpty())
        assertEquals(PracticeSyncState.Active, coordinator.onServerMessage(result(1, "t1")))
        assertEquals(listOf(2L), channel.acks)
        assertEquals(2, store.writeCount)
    }

    private fun result(sequence: Long, turnId: String) = TurnResult(
        envelope = PracticeEnvelopeV1(type = "turn.result", sessionId = "s", turnId = turnId, seq = sequence, occurredAtEpochMs = 1),
        feedback = TurnFeedbackV1(assistantReplyEn = "Try again", primaryIssue = CoachingIssueV1("stress", "重音", "evidence"), providerId = "fake", costFen = 1),
    )

    private class InMemoryStore : PracticeRecordStore {
        private val records = mutableMapOf<String, PracticeRecordEntity>()
        var writeCount = 0
        override suspend fun upsert(entity: PracticeRecordEntity) { writeCount++; records[entity.id] = entity }
        override suspend fun find(id: String) = records[id]
        override suspend fun deleteAll() { records.clear() }
    }
    private object FailingStore : PracticeRecordStore {
        override suspend fun upsert(entity: PracticeRecordEntity) = error("disk unavailable")
        override suspend fun find(id: String): PracticeRecordEntity? = null
        override suspend fun deleteAll() = Unit
    }
    private object PlainCrypto : CryptoEngine {
        override fun encrypt(domain: CryptoDomain, recordId: String, fieldType: String, plaintext: ByteArray) = plaintext
        override fun decrypt(domain: CryptoDomain, recordId: String, fieldType: String, envelope: ByteArray) = envelope
    }
    private class FakeChannel(private var failFirstAck: Boolean = false) : PracticeChannel {
        val acks = mutableListOf<Long>()
        override suspend fun connect(endpoint: WebSocketEndpoint, accessToken: String, sessionId: String, lastAckedSequence: Long) = Unit
        override suspend fun send(message: ClientDialogueMessage) { if (message is AckTurnResults) { if (failFirstAck) { failFirstAck = false; error("disconnect") }; acks += message.upToSequence } }
        override suspend fun sendAudioFrame(frame: ByteArray) = Unit
        override suspend fun receive(): ServerDialogueMessage? = null
        override suspend fun close() = Unit
    }
}
