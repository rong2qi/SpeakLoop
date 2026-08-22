package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentContext
import com.fireprogram.speakloop.contract.v1.ScriptedRetryContext
import java.security.MessageDigest
import com.fireprogram.speakloop.server.util.EpochClock

class AudioTurnBuffer(private val clock: EpochClock, private val copyAllocator: (Int) -> ByteArray = ::ByteArray) {
    private var active: Active? = null
    /** Returns the one absolute capture deadline used by readiness and dispatch. */
    fun start(turnId: String, kind: AudioTurnKind, referenceText: String?, weekly: WeeklyAssessmentContext? = null, scriptedRetry: ScriptedRetryContext? = null): Long {
        check(active == null) { "AUDIO_TURN_ACTIVE" }
        val deadline = clock.nowEpochMs() + TTL_MS
        active = Active(turnId, kind, referenceText, weekly, scriptedRetry, deadlineMs = deadline, maxFrames = if (weekly == null) MAX_FRAMES else WEEKLY_MAX_FRAMES)
        return deadline
    }
    fun append(frame: ByteArray) {
        val turn = checkedActive()
        require(frame.size == FRAME_BYTES) { "AUDIO_FRAME_SIZE" }
        if (turn.frameCount >= turn.maxFrames || turn.size + frame.size > MAX_BYTES) { clear(); throw IllegalArgumentException("AUDIO_TURN_TOO_LARGE") }
        frame.copyInto(turn.bytes, turn.size); turn.size += frame.size; turn.frameCount++
    }
    fun commit(turnId: String, sha256: String, durationMs: Long): Completed {
        val turn = checkedActive()
        var copy: ByteArray? = null
        var handedOff = false
        try {
            require(turn.turnId == turnId) { "AUDIO_TURN_MISMATCH" }
            require(turn.frameCount in 1..turn.maxFrames && durationMs == turn.frameCount * 100L) { "AUDIO_COMMIT_INVALID" }
            copy = copyAllocator(turn.size)
            turn.bytes.copyInto(copy, endIndex = turn.size)
            require(MessageDigest.isEqual(digest(copy).toByteArray(), sha256.lowercase().toByteArray())) { "AUDIO_COMMIT_INVALID" }
            handedOff = true
            return Completed(turn.turnId, turn.kind, turn.referenceText, turn.weekly, turn.scriptedRetry, copy, turn.frameCount, turn.deadlineMs)
        } finally {
            if (!handedOff) copy?.fill(0)
            clear()
        }
    }
    fun cancel(turnId: String) {
        val turn = checkedActive()
        require(turn.turnId == turnId) { "AUDIO_TURN_MISMATCH" }
        clear()
    }
    fun clear() { active?.bytes?.fill(0); active = null }
    fun hasActiveTurn() = active != null
    /** Internal test seam: verifies wiping rather than merely dropping a reference. */
    internal fun activeBytesForTest(): ByteArray? = active?.bytes
    /** The route owns this plaintext only until provider dispatch completes. */
    class Completed(val turnId: String, val kind: AudioTurnKind, val referenceText: String?, val weekly: WeeklyAssessmentContext?, val scriptedRetry: ScriptedRetryContext?, val bytes: ByteArray, val frameCount: Int, val expiresAtEpochMs: Long) : AutoCloseable {
        override fun close() { bytes.fill(0) }
    }
    private fun checkedActive(): Active {
        val turn = active ?: error("AUDIO_TURN_MISSING")
        if (clock.nowEpochMs() >= turn.deadlineMs) { clear(); throw IllegalStateException("AUDIO_TURN_EXPIRED") }
        return turn
    }
    private data class Active(val turnId: String, val kind: AudioTurnKind, val referenceText: String?, val weekly: WeeklyAssessmentContext?, val scriptedRetry: ScriptedRetryContext?, val deadlineMs: Long, val maxFrames:Int, val bytes: ByteArray = ByteArray(minOf(MAX_BYTES, maxFrames * FRAME_BYTES)), var size: Int = 0, var frameCount: Int = 0)
    companion object {
        const val TTL_MS = 20_000L
        const val FRAME_BYTES = 3_200
        const val MAX_BYTES = 640_000
        const val MAX_FRAMES = 200
        const val WEEKLY_MAX_FRAMES = 120
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
