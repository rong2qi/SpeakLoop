package com.fireprogram.speakloop.weekly

import com.fireprogram.speakloop.contract.v1.ScoringFingerprintV1
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentEvaluation
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentSegment
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentStatus
import com.fireprogram.speakloop.data.local.WeeklySummaryRead
import kotlin.math.abs

/** Frozen local prompts. The prompt text is never written to Room plaintext. */
data class WeeklyPrompt(
    val id: String,
    val version: Int,
    val readingSlices: List<String>,
    val freeSpeechPromptEn: String,
)

object WeeklyPromptCatalog {
    /** Five immutable 3--12 word English slices, mirrored by server WeeklyPromptPolicy. */
    val fixedReading = listOf("I usually plan my week", "Clear speech helps people understand ideas", "I take small steps every day", "Practice builds calm speaking confidence", "I listen and respond naturally")
    val freePrompts = listOf("weekly-free-routine-a" to "Describe one routine that helps you manage a busy week.", "weekly-free-habit-b" to "Describe a small habit that you want to improve.")
    fun forWeek(isoWeekNumber: Int): WeeklyPrompt { val free=freePrompts[Math.floorMod(isoWeekNumber,freePrompts.size)]; return WeeklyPrompt(free.first,1,fixedReading,free.second) }
}

enum class WeeklyRunPhase { NOT_STARTED, READING, FREE_SPEECH, COMPLETE, INVALID }
data class WeeklyRunState(val phase: WeeklyRunPhase, val elapsedActiveMs: Long, val invalidReason: String? = null)

/**
 * Monotonic foreground-only clock. An interruption invalidates the whole run;
 * there is deliberately no resume or partial-run merge API.
 */
class WeeklyAssessmentClock {
    private var startedAtMs: Long? = null
    private var lastNowMs: Long? = null
    private var elapsedMs = 0L
    private var state = WeeklyRunState(WeeklyRunPhase.NOT_STARTED, 0)

    fun start(nowMs: Long, foreground: Boolean): WeeklyRunState {
        require(nowMs >= 0)
        state = if (foreground) WeeklyRunState(WeeklyRunPhase.READING, 0) else WeeklyRunState(WeeklyRunPhase.INVALID, 0, "NOT_FOREGROUND")
        startedAtMs = nowMs; lastNowMs = nowMs; elapsedMs = 0
        return state
    }

    fun tick(nowMs: Long, foreground: Boolean): WeeklyRunState {
        val previous = lastNowMs ?: return state
        require(nowMs >= previous) { "Monotonic clock moved backwards" }
        lastNowMs = nowMs
        if (state.phase == WeeklyRunPhase.INVALID || state.phase == WeeklyRunPhase.COMPLETE) return state
        if (!foreground) return invalidate("INTERRUPTED")
        elapsedMs += nowMs - previous
        state = when {
            elapsedMs < READING_MS -> WeeklyRunState(WeeklyRunPhase.READING, elapsedMs)
            elapsedMs < TOTAL_MS -> WeeklyRunState(WeeklyRunPhase.FREE_SPEECH, elapsedMs)
            else -> WeeklyRunState(WeeklyRunPhase.COMPLETE, TOTAL_MS)
        }
        return state
    }

    fun invalidate(reason: String): WeeklyRunState {
        if (state.phase != WeeklyRunPhase.COMPLETE) state = WeeklyRunState(WeeklyRunPhase.INVALID, elapsedMs.coerceAtMost(TOTAL_MS), reason)
        return state
    }

    companion object { const val READING_MS = 60_000L; const val FREE_SPEECH_MS = 120_000L; const val TOTAL_MS = READING_MS + FREE_SPEECH_MS }
}

data class WeeklyChunkPlan(val segment: WeeklyAssessmentSegment, val chunkIndex: Int, val maxDurationMs: Long)
object WeeklyChunkPlanner {
    const val MAX_CHUNK_MS = 12_000L
    fun chunks(segment: WeeklyAssessmentSegment, durationMs: Long): List<WeeklyChunkPlan> {
        require(durationMs in 1..if (segment == WeeklyAssessmentSegment.READING) WeeklyAssessmentClock.READING_MS else WeeklyAssessmentClock.FREE_SPEECH_MS)
        return generateSequence(0L) { it + MAX_CHUNK_MS }.takeWhile { it < durationMs }
            .mapIndexed { index, offset -> WeeklyChunkPlan(segment, index, minOf(MAX_CHUNK_MS, durationMs - offset)) }.toList()
    }
}

object WeeklyEvaluationValidator {
    fun valid(e: WeeklyAssessmentEvaluation?): Boolean {
        if (e?.status != WeeklyAssessmentStatus.VALID || e.fingerprint == null) return false
        val coverage = e.readingCoverage ?: return false
        val speech = e.freeSpeechValidMs ?: return false
        val pronunciation = e.pronunciationScore ?: return false
        val fluency = e.fluencyScore ?: return false
        val total = e.totalScore ?: return false
        return coverage in 0.9..1.0 && speech >= 60_000 && listOf(pronunciation, fluency, total).all { it in 0.0..100.0 } &&
            abs(total - ((pronunciation + fluency) / 2.0)) < 0.000_001
    }

    fun invalid(reason: String) = WeeklyAssessmentEvaluation(status = WeeklyAssessmentStatus.INVALID, invalidReason = reason)
}

data class WeeklyTrendPoint(val runId: String, val completedAtMs: Long, val score: Double, val fingerprint: ScoringFingerprintV1, val baselineStart: Boolean, val pronunciation:Double=0.0, val fluency:Double=0.0)

/** Only valid, non-fake results enter trends; fingerprint changes create a visible baseline break. */
object WeeklyTrendBuilder {
    fun build(runs: List<WeeklyStoredRun>): List<WeeklyTrendPoint> {
        var previous: ScoringFingerprintV1? = null
        return runs.sortedBy { it.completedAtMs }.mapNotNull { run ->
            val e = run.evaluation
            if (!WeeklyEvaluationValidator.valid(e) || e!!.fingerprint!!.providerId == "fake") null
            else WeeklyTrendPoint(run.runId, run.completedAtMs, e.totalScore!!, e.fingerprint!!, previous != e.fingerprint, e.pronunciationScore!!, e.fluencyScore!!).also { previous = e.fingerprint }
        }
    }
    /** Callers must pass typed repository reads; missing, wrong-kind and corrupt rows never enter a trend. */
    fun fromAvailable(reads: List<Pair<String, Pair<Long, WeeklySummaryRead>>>): List<WeeklyTrendPoint> = build(
        reads.mapNotNull { (sessionId, value) ->
            val (completedAtMs, read) = value
            (read as? WeeklySummaryRead.Available)?.value?.let { WeeklyStoredRun(it.runId.ifBlank { sessionId }, completedAtMs, it.evaluation) }
        },
    )
}

data class WeeklyStoredRun(val runId: String, val completedAtMs: Long, val evaluation: WeeklyAssessmentEvaluation?)
