package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.TurnResult
import com.fireprogram.speakloop.server.util.EpochClock
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

sealed interface TurnClaim {
    data class Owner(val future: CompletableFuture<TurnResult>) : TurnClaim
    data class Existing(val future: CompletableFuture<TurnResult>) : TurnClaim
}
sealed interface ReplayOutcome {
    data class Available(val results: List<TurnResult>) : ReplayOutcome
    data class Unavailable(val reason: String, val lastAckedSequence: Long?) : ReplayOutcome
}

/** In-memory, content-free-after-45-seconds recovery buffer. It is intentionally not durable. */
class TurnResultStore(private val clock: EpochClock, private val windowMs: Long = 45_000L) {
    private val sessions = ConcurrentHashMap<String, SessionBuffer>()

    fun claim(sessionId: String, turnId: String): TurnClaim {
        val buffer = sessions.computeIfAbsent(sessionId) { SessionBuffer() }
        synchronized(buffer) {
            prune(buffer)
            val future = buffer.byTurnId[turnId]
            return if (future == null) {
                val created = CompletableFuture<TurnResult>()
                buffer.byTurnId[turnId] = created
                TurnClaim.Owner(created)
            } else TurnClaim.Existing(future)
        }
    }

    fun complete(sessionId: String, turnId: String, create: (Long) -> TurnResult): TurnResult {
        val buffer = sessions.computeIfAbsent(sessionId) { SessionBuffer() }
        synchronized(buffer) {
            val future = buffer.byTurnId[turnId] ?: error("Turn was not claimed")
            val result = create(buffer.nextSequence.getAndIncrement())
            buffer.results[result.sequence] = TimedResult(result, clock.nowEpochMs())
            future.complete(result)
            return result
        }
    }

    fun fail(sessionId: String, turnId: String, throwable: Throwable) {
        sessions[sessionId]?.let { buffer -> synchronized(buffer) {
            buffer.byTurnId.remove(turnId)?.completeExceptionally(throwable)
        } }
    }

    fun await(claim: TurnClaim.Existing): TurnResult = claim.future.get()

    fun acknowledge(sessionId: String, upToSequence: Long) {
        val buffer = sessions[sessionId] ?: return
        synchronized(buffer) {
            prune(buffer)
            buffer.results.headMap(upToSequence, true).values.forEach { timed -> buffer.byTurnId.remove(timed.result.envelope.turnId) }
            buffer.results.headMap(upToSequence, true).clear()
            buffer.acknowledgedSequence = maxOf(buffer.acknowledgedSequence, upToSequence)
        }
    }

    fun replay(sessionId: String, afterSequence: Long): ReplayOutcome {
        val buffer = sessions[sessionId] ?: return if (afterSequence == 0L) ReplayOutcome.Available(emptyList())
        else ReplayOutcome.Unavailable("UNKNOWN_SESSION", null)
        synchronized(buffer) {
            prune(buffer)
            val highest = buffer.nextSequence.get() - 1
            if (afterSequence < buffer.acknowledgedSequence) return ReplayOutcome.Unavailable("ACKNOWLEDGED_RESULTS_CLEARED", buffer.acknowledgedSequence)
            if (afterSequence > highest) return ReplayOutcome.Unavailable("SEQUENCE_GAP", buffer.acknowledgedSequence)
            val results = buffer.results.tailMap(afterSequence, false).values.map(TimedResult::result)
            if (afterSequence < highest && results.isEmpty()) return ReplayOutcome.Unavailable("RECOVERY_WINDOW_EXPIRED", buffer.acknowledgedSequence)
            return ReplayOutcome.Available(results)
        }
    }

    fun removeSession(sessionId: String) { sessions.remove(sessionId) }

    private fun prune(buffer: SessionBuffer) {
        val cutoff = clock.nowEpochMs() - windowMs
        val expired = buffer.results.values.filter { it.createdAtMs <= cutoff }
        expired.forEach { timed ->
            buffer.results.remove(timed.result.sequence)
            buffer.byTurnId.remove(timed.result.envelope.turnId)
        }
    }

    private class SessionBuffer {
        val nextSequence = AtomicLong(1)
        val results = java.util.TreeMap<Long, TimedResult>()
        val byTurnId = mutableMapOf<String, CompletableFuture<TurnResult>>()
        var acknowledgedSequence: Long = 0
    }
    private data class TimedResult(val result: TurnResult, val createdAtMs: Long)
}
