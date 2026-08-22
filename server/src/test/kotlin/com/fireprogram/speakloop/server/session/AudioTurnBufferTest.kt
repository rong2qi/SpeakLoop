package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentContext
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentSegment
import com.fireprogram.speakloop.server.MutableEpochClock
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AudioTurnBufferTest {
    @Test fun `commit validates exact 100ms frame duration and clears bytes`() {
        val clock = MutableEpochClock(1_000); val buffer = AudioTurnBuffer(clock); val bytes = ByteArray(3200)
        buffer.start("t", AudioTurnKind.CONVERSATION, null); buffer.append(bytes)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val completed = buffer.commit("t", digest, 100)
        assertFalse(buffer.hasActiveTurn())
        assertTrue(completed.expiresAtEpochMs == 21_000L)
        completed.close()
        assertTrue(completed.bytes.all { it == 0.toByte() })
    }
    @Test fun `completed rejection-path copy is wiped after route owner closes it`() {
        var allocated:ByteArray?=null; val buffer=AudioTurnBuffer(MutableEpochClock()){ByteArray(it).also{allocated=it}}; val pcm=ByteArray(3200){0x6d}; buffer.start("turn-sentinel",AudioTurnKind.CONVERSATION,null); buffer.append(pcm)
        val sha=MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}; val completed=buffer.commit("turn-sentinel",sha,100)
        assertTrue(requireNotNull(allocated).any{it!=0.toByte()}); completed.close(); assertTrue(requireNotNull(allocated).all{it==0.toByte()})
    }
    @Test fun `wrong frame is rejected`() {
        val buffer = AudioTurnBuffer(MutableEpochClock()); buffer.start("t", AudioTurnKind.CONVERSATION, null)
        assertFailsWith<IllegalArgumentException> { buffer.append(ByteArray(1)) }
    }

    @Test fun `binary without start is rejected`() {
        assertFailsWith<IllegalStateException> { AudioTurnBuffer(MutableEpochClock()).append(ByteArray(3200)) }
    }

    @Test fun `deadline permits 19999 and rejects 20000 while clearing`() {
        val clock = MutableEpochClock(1_000); val buffer = AudioTurnBuffer(clock)
        buffer.start("t", AudioTurnKind.CONVERSATION, null); clock.epochMs = 20_999; buffer.append(ByteArray(3200))
        clock.epochMs = 21_000
        assertFailsWith<IllegalStateException> { buffer.append(ByteArray(3200)) }
        assertFalse(buffer.hasActiveTurn())
    }

    @Test fun `cancel mismatch preserves active turn`() {
        val buffer = AudioTurnBuffer(MutableEpochClock()); buffer.start("t", AudioTurnKind.CONVERSATION, null)
        assertFailsWith<IllegalArgumentException> { buffer.cancel("other") }
        kotlin.test.assertTrue(buffer.hasActiveTurn())
    }

    @Test fun `cancel expiry and commit failure wipe captured plaintext`() {
        val clock = MutableEpochClock(); val buffer = AudioTurnBuffer(clock); val sentinel = ByteArray(3200) { 0x5a.toByte() }
        buffer.start("t", AudioTurnKind.CONVERSATION, null); buffer.append(sentinel)
        val cancelled = requireNotNull(buffer.activeBytesForTest()); buffer.cancel("t")
        assertTrue(cancelled.all { it == 0.toByte() })
        buffer.start("bad", AudioTurnKind.CONVERSATION, null); buffer.append(sentinel)
        val failed = requireNotNull(buffer.activeBytesForTest())
        assertFailsWith<IllegalArgumentException> { buffer.commit("bad", "0".repeat(64), 100) }
        assertTrue(failed.all { it == 0.toByte() })
        buffer.start("expired", AudioTurnKind.CONVERSATION, null); buffer.append(sentinel)
        val expired = requireNotNull(buffer.activeBytesForTest()); clock.epochMs += 20_000
        assertFailsWith<IllegalStateException> { buffer.append(sentinel) }
        assertTrue(expired.all { it == 0.toByte() })
    }

    @Test fun `invalid sha wipes both active buffer and allocated completed copy`() {
        var allocated: ByteArray? = null
        val buffer = AudioTurnBuffer(MutableEpochClock()) { size -> ByteArray(size).also { allocated = it } }
        val sentinel = ByteArray(3200) { 0x4d.toByte() }
        buffer.start("sha", AudioTurnKind.CONVERSATION, null); buffer.append(sentinel)
        val active = requireNotNull(buffer.activeBytesForTest())
        assertFailsWith<IllegalArgumentException> { buffer.commit("sha", "0".repeat(64), 100) }
        assertTrue(active.all { it == 0.toByte() })
        assertTrue(requireNotNull(allocated).all { it == 0.toByte() })
    }

    @Test fun `single active exact frame and max frame boundaries are enforced`() {
        val buffer = AudioTurnBuffer(MutableEpochClock()); buffer.start("t", AudioTurnKind.CONVERSATION, null)
        assertFailsWith<IllegalStateException> { buffer.start("other", AudioTurnKind.CONVERSATION, null) }
        listOf(3199, 3201, 32769).forEach { assertFailsWith<IllegalArgumentException> { buffer.append(ByteArray(it)) } }
        repeat(200) { buffer.append(ByteArray(3200)) }
        assertFailsWith<IllegalArgumentException> { buffer.append(ByteArray(3200)) }
    }

    @Test fun `zero frame and invalid duration or hash fail commit`() {
        val buffer = AudioTurnBuffer(MutableEpochClock()); buffer.start("zero", AudioTurnKind.CONVERSATION, null)
        assertFailsWith<IllegalArgumentException> { buffer.commit("zero", "00", 0) }
        buffer.start("one", AudioTurnKind.CONVERSATION, null); buffer.append(ByteArray(3200))
        assertFailsWith<IllegalArgumentException> { buffer.commit("one", "00", 100) }
    }
    @Test fun `weekly chunks are exactly twelve seconds and never accept frame 121`() {
        val context=WeeklyAssessmentContext("weekly-reading-anchor",1,WeeklyAssessmentSegment.READING,0,0); val bytes=ByteArray(3200)
        val buffer=AudioTurnBuffer(MutableEpochClock()); buffer.start("weekly",AudioTurnKind.WEEKLY_READING,"I usually plan my week",context)
        repeat(120){buffer.append(bytes)}; val sha=MessageDigest.getInstance("SHA-256").digest(ByteArray(3200*120)).joinToString(""){"%02x".format(it)}
        assertFailsWith<IllegalArgumentException>{buffer.commit("weekly",sha,11_999)}; assertFalse(buffer.hasActiveTurn())
        val overflow=AudioTurnBuffer(MutableEpochClock()); overflow.start("weekly",AudioTurnKind.WEEKLY_READING,"I usually plan my week",context); repeat(120){overflow.append(bytes)}; assertFailsWith<IllegalArgumentException>{overflow.append(bytes)}; assertFailsWith<IllegalStateException>{overflow.commit("weekly",sha,12_000)}
    }
}
