package com.fireprogram.speakloop.network

import com.fireprogram.speakloop.contract.v1.AckTurnResults
import com.fireprogram.speakloop.contract.v1.AsrFinal
import com.fireprogram.speakloop.contract.v1.ResumeUnavailable
import com.fireprogram.speakloop.contract.v1.ServerDialogueMessage
import com.fireprogram.speakloop.contract.v1.TurnResult
import com.fireprogram.speakloop.data.local.AckPersistence
import com.fireprogram.speakloop.data.local.PracticeTurn
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

sealed interface PracticeSyncState {
    data object Active : PracticeSyncState
    data class LocalPersistenceFailed(val sequence: Long) : PracticeSyncState
    data class AckPending(val sequence: Long) : PracticeSyncState
    data class NewSessionRequired(val reason: String) : PracticeSyncState
}

/** Persists durable private content before acknowledging it to the stateless server. */
class PracticeSyncCoordinator(
    private val repository: AckPersistence,
    private val channel: PracticeChannel,
    private val nowEpochMs: () -> Long = { System.currentTimeMillis() },
    initialAckedSequence: Long = 0,
) {
    private val transcripts = mutableMapOf<String, String>()
    private val persistedSequences = sortedSetOf<Long>()
    private var ackedSequence = initialAckedSequence
    private var pendingAck: Long? = null

    suspend fun onServerMessage(message: ServerDialogueMessage): PracticeSyncState = when (message) {
        is AsrFinal -> { transcripts[message.turnId] = message.transcript; PracticeSyncState.Active }
        is TurnResult -> persistThenAck(message)
        is ResumeUnavailable -> PracticeSyncState.NewSessionRequired(message.reason)
        else -> PracticeSyncState.Active
    }

    private suspend fun persistThenAck(result: TurnResult): PracticeSyncState {
        val sequence = result.sequence
        if (sequence <= ackedSequence || persistedSequences.contains(sequence)) return trySendPendingAck()
        val turnId = result.envelope.turnId ?: "sequence-$sequence"
        val transcript = result.envelope.payload["transcript"]?.jsonPrimitive?.contentOrNull ?: transcripts[turnId]
        val reference = result.feedback.pronunciationEvidence?.referenceText
            ?: result.feedback.suggestedPractice?.referenceText
        try {
            val storedSequence = repository.persist(
                PracticeTurn(turnId, result.envelope.occurredAtEpochMs, nowEpochMs(), "turn.result", sequence,
                    transcript, networkJson.encodeToString(TurnResult.serializer(), result), reference),
            )
            check(storedSequence == sequence)
        } catch (_: Exception) {
            return PracticeSyncState.LocalPersistenceFailed(sequence)
        }
        persistedSequences += sequence
        var contiguous = ackedSequence
        while (persistedSequences.contains(contiguous + 1)) contiguous++
        if (contiguous > ackedSequence) pendingAck = maxOf(pendingAck ?: ackedSequence, contiguous)
        return trySendPendingAck()
    }

    private suspend fun trySendPendingAck(): PracticeSyncState {
        val sequence = pendingAck ?: return PracticeSyncState.Active
        return try {
            channel.send(AckTurnResults(upToSequence = sequence))
            ackedSequence = sequence
            persistedSequences.removeIf { it <= sequence }
            pendingAck = null
            PracticeSyncState.Active
        } catch (_: Exception) {
            PracticeSyncState.AckPending(sequence)
        }
    }
}
