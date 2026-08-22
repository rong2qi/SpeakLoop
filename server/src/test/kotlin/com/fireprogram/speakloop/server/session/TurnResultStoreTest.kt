package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.server.MutableEpochClock
import kotlin.test.Test
import kotlin.test.assertIs

class TurnResultStoreTest {
    @Test fun `expired and sequence-gap recovery are explicitly unavailable`() {
        val clock = MutableEpochClock(1_000)
        val store = TurnResultStore(clock)
        store.claim("s", "t")
        store.complete("s", "t") { seq -> result(seq) }
        assertIs<ReplayOutcome.Unavailable>(store.replay("s", 9))
        clock.epochMs += 45_000
        assertIs<ReplayOutcome.Unavailable>(store.replay("s", 0))
    }

    private fun result(seq: Long) = TurnResult(
        envelope = PracticeEnvelopeV1(type = "turn.result", sessionId = "s", turnId = "t", seq = seq, occurredAtEpochMs = 1),
        feedback = TurnFeedbackV1(assistantReplyEn = "ok", providerId = "fake", costFen = 1),
    )
}
