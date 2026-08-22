package com.fireprogram.speakloop.server

import com.fireprogram.speakloop.server.util.EpochClock
import com.fireprogram.speakloop.server.util.IdGenerator
import java.util.concurrent.atomic.AtomicLong

class MutableEpochClock(
    var epochMs: Long = 1_775_174_400_000,
) : EpochClock {
    override fun nowEpochMs(): Long = epochMs
}

class DeterministicIdGenerator : IdGenerator {
    private val sequence = AtomicLong(1)

    override fun id(prefix: String): String = "$prefix-${sequence.getAndIncrement()}"

    override fun pairingCode(): String = "123456"

    override fun accessToken(): String = "test-access-token-${sequence.getAndIncrement()}"
}
