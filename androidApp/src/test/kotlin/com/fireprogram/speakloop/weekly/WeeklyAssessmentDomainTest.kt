package com.fireprogram.speakloop.weekly

import com.fireprogram.speakloop.contract.v1.ScoringFingerprintV1
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentEvaluation
import com.fireprogram.speakloop.contract.v1.WeeklyAssessmentStatus
import org.junit.Assert.*
import org.junit.Test

class WeeklyAssessmentDomainTest {
    @Test fun `clock has exact 60 and 180 second boundaries and interruption restarts`() {
        val clock = WeeklyAssessmentClock(); assertEquals(WeeklyRunPhase.READING, clock.start(0, true).phase)
        assertEquals(WeeklyRunPhase.READING, clock.tick(59_999, true).phase)
        assertEquals(WeeklyRunPhase.FREE_SPEECH, clock.tick(60_000, true).phase)
        assertEquals(WeeklyRunPhase.FREE_SPEECH, clock.tick(179_999, true).phase)
        assertEquals(WeeklyRunPhase.COMPLETE, clock.tick(180_000, true).phase)
        val interrupted = WeeklyAssessmentClock(); interrupted.start(0, true); assertEquals(WeeklyRunPhase.INVALID, interrupted.tick(1, false).phase)
        assertEquals(WeeklyRunPhase.READING, interrupted.start(2, true).phase)
    }

    @Test fun `validator requires anchors speech threshold and exact half weighting`() {
        val fp = ScoringFingerprintV1("provider", "v1", "weekly", "p1")
        fun e(coverage:Double=0.9, speech:Long=60_000, total:Double=75.0) = WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.VALID, readingCoverage=coverage, freeSpeechValidMs=speech, pronunciationScore=80.0, fluencyScore=70.0, totalScore=total, fingerprint=fp)
        assertTrue(WeeklyEvaluationValidator.valid(e()))
        assertThrows(IllegalArgumentException::class.java) { e(coverage=0.8999) }
        assertThrows(IllegalArgumentException::class.java) { e(speech=59_999) }
        assertThrows(IllegalArgumentException::class.java) { e(total=74.9) }
    }

    @Test fun `chunks never exceed twelve seconds`() {
        assertEquals(5, WeeklyChunkPlanner.chunks(com.fireprogram.speakloop.contract.v1.WeeklyAssessmentSegment.READING, 60_000).size)
        assertTrue(WeeklyChunkPlanner.chunks(com.fireprogram.speakloop.contract.v1.WeeklyAssessmentSegment.FREE_SPEECH, 120_000).all { it.maxDurationMs <= 12_000 })
    }

    @Test fun `trend excludes fake invalid and starts new baseline on fingerprint change`() {
        val a=ScoringFingerprintV1("provider", "v1", "weekly", "p1"); val b=ScoringFingerprintV1("provider", "v2", "weekly", "p1")
        fun valid(id:String,time:Long,fp:ScoringFingerprintV1)=WeeklyStoredRun(id,time,WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.VALID,readingCoverage=.9,freeSpeechValidMs=60_000,pronunciationScore=70.0,fluencyScore=80.0,totalScore=75.0,fingerprint=fp))
        val fake=WeeklyStoredRun("fake",2,WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.ABSTAINED))
        val points=WeeklyTrendBuilder.build(listOf(valid("one",1,a),fake,WeeklyStoredRun("bad",3,WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.INVALID,invalidReason="INTERRUPTED")),valid("two",4,a),valid("three",5,b)))
        assertEquals(listOf("one","two","three"),points.map { it.runId }); assertEquals(listOf(true,false,true),points.map { it.baselineStart })
    }
}
