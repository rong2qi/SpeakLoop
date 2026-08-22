package com.fireprogram.speakloop.server.routes

import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentContext
import com.fireprogram.speakloop.server.provider.AssessmentUpload
import com.fireprogram.speakloop.server.provider.ProviderOperation
import java.security.MessageDigest

/**
 * Per-websocket, deliberately non-resumable ownership record for a weekly upload.
 * It contains no audio, transcript, reference text, or provider URL.  The upload is
 * only reachable by the socket that opened it, so reconnects cannot revive a billable
 * request after the original owner disconnects.
 */
internal data class ActiveStreamingAssessment(
    val turnId: String,
    val generation: Long,
    val deadlineEpochMs: Long,
    val kind: AudioTurnKind,
    val operation: ProviderOperation,
    val costFen: Long,
    val upload: AssessmentUpload,
    val capture: StreamingCapture,
    val weekly: WeeklyAssessmentContext,
)

/** Content-free capture ledger: it never retains a PCM frame after writePcm returns. */
internal class StreamingCapture(
    val turnId: String,
    val generation: Long,
    val deadlineEpochMs: Long,
) : AutoCloseable {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var frames = 0
    private var committed = false

    fun append(frame: ByteArray) {
        check(!committed)
        check(frames < MAX_FRAMES)
        require(frame.size == FRAME_BYTES)
        digest.update(frame)
        frames++
    }

    fun commit(turnId: String, sha256: String, durationMs: Long) {
        check(!committed)
        require(this.turnId == turnId)
        require(frames == MAX_FRAMES && durationMs == DURATION_MS)
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        committed = true
        require(MessageDigest.isEqual(actual.toByteArray(), sha256.lowercase().toByteArray()))
    }

    override fun close() {
        committed = true
        digest.reset()
    }

    companion object { const val FRAME_BYTES = 3_200; const val MAX_FRAMES = 120; const val DURATION_MS = 12_000L }
}

internal suspend fun ActiveStreamingAssessment.abortQuietly() {
    capture.close()
    runCatching { upload.abort() }
    runCatching { upload.close() }
}
