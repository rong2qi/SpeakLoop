package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.*
import kotlin.test.*

class WeeklyProtocolStateTest {
    private val sha = "a".repeat(64)
    private fun reading(i: Int) = WeeklyAssessmentContext(WeeklyPromptPolicy.READING_ID, 1, WeeklyAssessmentSegment.READING, 0, i)
    private fun free(i: Int, id: String = "weekly-free-routine-a") = WeeklyAssessmentContext(id, 1, WeeklyAssessmentSegment.FREE_SPEECH, 1, i)
    private fun start(s: WeeklyProtocolState, id: String, c: WeeklyAssessmentContext) = s.start(id, if (c.segment == WeeklyAssessmentSegment.READING) AudioTurnKind.WEEKLY_READING else AudioTurnKind.WEEKLY_FREE_SPEECH, if (c.segment == WeeklyAssessmentSegment.READING) WeeklyPromptPolicy.readingSlice(c.chunkIndex) else null, c)
    private fun evaluation() = WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.ABSTAINED)

    @Test fun `requires five reading and ten free chunks before a one-time completion`() {
        val s = WeeklyProtocolState(); assertTrue(s.attach())
        repeat(5) { assertEquals(WeeklyProtocolState.Start.Accept, start(s, "r$it", reading(it))); assertEquals((it + 1) * 12_000L, s.commit("r$it", reading(it), 12_000, sha)?.cumulativeMs) }
        repeat(10) { assertEquals(WeeklyProtocolState.Start.Accept, start(s, "f$it", free(it))); assertEquals((it + 6) * 12_000L, s.commit("f$it", free(it), 12_000, sha)?.cumulativeMs) }
        assertIs<WeeklyProtocolState.Completion.First>(s.complete("run", evaluation()))
        assertIs<WeeklyProtocolState.Completion.Replay>(s.complete("run", evaluation()))
        assertEquals(WeeklyProtocolState.Completion.Reject, s.complete("other", evaluation()))
    }

    @Test fun `committed context replay sends acknowledgement without a pending audio turn`() {
        val s = WeeklyProtocolState(); s.attach()
        assertEquals(WeeklyProtocolState.Start.Accept, start(s, "r0", reading(0)))
        val accepted = requireNotNull(s.commit("r0", reading(0), 12_000, sha))
        assertEquals(WeeklyProtocolState.Start.Replay(accepted), start(s, "r0", reading(0)))
    }

    @Test fun `accepted replay is rejected while a later chunk is pending`() {
        val s = WeeklyProtocolState(); s.attach()
        assertEquals(WeeklyProtocolState.Start.Accept, start(s, "r0", reading(0)))
        assertNotNull(s.commit("r0", reading(0), 12_000, sha))
        assertEquals(WeeklyProtocolState.Start.Accept, start(s, "r1", reading(1)))
        assertEquals(WeeklyProtocolState.Start.Reject, start(s, "r0", reading(0)))
        assertEquals(WeeklyAssessmentStatus.INVALID, s.evaluation().status)
    }

    @Test fun `turn and context conflicts pending duplicate and detach invalidate permanently`() {
        val conflict = WeeklyProtocolState(); conflict.attach()
        assertEquals(WeeklyProtocolState.Start.Accept, start(conflict, "r0", reading(0)))
        assertEquals(WeeklyProtocolState.Start.Reject, start(conflict, "r0", reading(0)))
        assertEquals(WeeklyProtocolState.Start.Reject, start(conflict, "r1", reading(1)))
        val detached = WeeklyProtocolState(); detached.attach(); assertEquals(WeeklyProtocolState.Start.Accept, start(detached, "r0", reading(0))); detached.detach()
        assertFalse(detached.attach())
    }

    @Test fun `free prompt locks at first block and reading reference is exact`() {
        val bad = WeeklyProtocolState(); bad.attach()
        assertEquals(WeeklyProtocolState.Start.Reject, bad.start("bad", AudioTurnKind.WEEKLY_READING, "I usually plan my busy week", reading(0)))
        val s = WeeklyProtocolState(); s.attach()
        repeat(5) { start(s, "r$it", reading(it)); s.commit("r$it", reading(it), 12_000, sha) }
        assertEquals(WeeklyProtocolState.Start.Accept, start(s, "f0", free(0)))
        s.commit("f0", free(0), 12_000, sha)
        assertEquals(WeeklyProtocolState.Start.Reject, start(s, "f1", free(1, "weekly-free-habit-b")))
    }

    @Test fun `confirmed weekly evidence aggregates 50 50 scores with a stable fingerprint`() {
        val s = WeeklyProtocolState(); s.attach()
        repeat(5) { index ->
            val context = reading(index); assertEquals(WeeklyProtocolState.Start.Accept, start(s, "r$index", context))
            val words = WeeklyPromptPolicy.readingSlice(index)!!.split(' ').map { WordEvidenceV1(it, score = 50.0) }
            assertNotNull(s.commitAssessed("r$index", context, 12_000, sha, PronunciationEvidenceV1(PronunciationEvidenceStatus.CONFIRMED, providerId = "fixture", modelVersion = "v1", words = words), "fixture", "v1"))
        }
        repeat(10) { index ->
            val context = free(index); assertEquals(WeeklyProtocolState.Start.Accept, start(s, "f$index", context))
            assertNotNull(s.commitAssessed("f$index", context, 12_000, sha, PronunciationEvidenceV1(PronunciationEvidenceStatus.CONFIRMED, providerId = "fixture", modelVersion = "v1", integrity = .5), "fixture", "v1", 50.0, 12_000))
        }
        val evaluation = s.evaluation()
        assertEquals(WeeklyAssessmentStatus.VALID, evaluation.status); assertEquals(50.0, evaluation.pronunciationScore); assertEquals(50.0, evaluation.fluencyScore); assertEquals(50.0, evaluation.totalScore)
        assertEquals("fixture", evaluation.fingerprint?.providerId)
    }

    @Test fun `coverage uses integer word counts and rejects the nearest value below ninety percent`() {
        val totalWords = (0 until 5).sumOf { WeeklyPromptPolicy.readingSlice(it)!!.trim().split(Regex("\\s+")).size }
        assertEquals(27, totalWords, "frozen weekly prompt word count is the coverage denominator")
        assertTrue(24.0 / totalWords < .90, "24/27 is the nearest attainable below-threshold coverage (88.8…%)")

        val below = fullyAssessedState(scoredWords = 24)
        assertEquals(WeeklyAssessmentStatus.INVALID, below.evaluation().status)

        // The frozen corpus has 27 words, so exact .90 is not representable with an
        // integer numerator.  25/27 is the first attainable value above the inclusive gate.
        assertEquals(WeeklyAssessmentStatus.VALID, fullyAssessedState(scoredWords = 25).evaluation().status)
    }

    @Test fun `free speech duration includes sixty seconds and excludes one millisecond below it`() {
        val valid = fullyAssessedState(scoredWords = 27)
        assertEquals(WeeklyAssessmentStatus.VALID, valid.evaluation().status)

        val below = fullyAssessedState(scoredWords = 27)
        setPrivate(below, "freeValidMs", 59_999L)
        assertEquals(WeeklyAssessmentStatus.INVALID, below.evaluation().status)

        val upper = fullyAssessedState(scoredWords = 27)
        setPrivate(upper, "freeValidMs", 120_000L)
        assertEquals(WeeklyAssessmentStatus.VALID, upper.evaluation().status)

        val over = fullyAssessedState(scoredWords = 27)
        setPrivate(over, "freeValidMs", 120_001L)
        assertEquals(WeeklyAssessmentStatus.INVALID, over.evaluation().status)
    }

    @Test fun `provider and model changes invalidate a weekly aggregate`() {
        val providerMismatch = WeeklyProtocolState().also { it.attach() }
        val first = reading(0)
        assertEquals(WeeklyProtocolState.Start.Accept, start(providerMismatch, "r0", first))
        assertNotNull(providerMismatch.commitAssessed("r0", first, 12_000, sha, confirmedWords(first), "provider-a", "model-a"))
        val second = reading(1)
        assertEquals(WeeklyProtocolState.Start.Accept, start(providerMismatch, "r1", second))
        assertNull(providerMismatch.commitAssessed("r1", second, 12_000, sha, confirmedWords(second), "provider-b", "model-a"))
        assertEquals(WeeklyAssessmentStatus.INVALID, providerMismatch.evaluation().status)

        val modelMismatch = WeeklyProtocolState().also { it.attach() }
        assertEquals(WeeklyProtocolState.Start.Accept, start(modelMismatch, "r0", first))
        assertNotNull(modelMismatch.commitAssessed("r0", first, 12_000, sha, confirmedWords(first), "provider-a", "model-a"))
        assertEquals(WeeklyProtocolState.Start.Accept, start(modelMismatch, "r1", second))
        assertNull(modelMismatch.commitAssessed("r1", second, 12_000, sha, confirmedWords(second), "provider-a", "model-b"))
        assertEquals(WeeklyAssessmentStatus.INVALID, modelMismatch.evaluation().status)
    }

    @Test fun `free valid speech uses provider duration exactly and fluency is independently weighted`() {
        assertEquals(WeeklyAssessmentStatus.INVALID, fullyAssessedState(27, validSpeechMs = 1_000).evaluation().status, "ten one-second chunks are not 60 seconds")
        assertEquals(WeeklyAssessmentStatus.VALID, fullyAssessedWithFreeDurations(List(5) { 12_000L } + List(5) { 0L }).evaluation().status, "five 12-second valid portions are 60 seconds")
        assertEquals(WeeklyAssessmentStatus.VALID, fullyAssessedState(27, validSpeechMs = 12_000).evaluation().status, "120 seconds is inclusive")

        val nullSpeech = fullyAssessedState(27, validSpeechMs = null)
        assertEquals(WeeklyAssessmentStatus.INVALID, nullSpeech.evaluation().status)
        val negative = fullyAssessedState(27, validSpeechMs = -1)
        assertEquals(WeeklyAssessmentStatus.INVALID, negative.evaluation().status)
        val overChunk = fullyAssessedState(27, validSpeechMs = 12_001)
        assertEquals(WeeklyAssessmentStatus.INVALID, overChunk.evaluation().status)

        val weighted = fullyAssessedState(27, validSpeechMs = 12_000, fluency = 60.0, integrity = .99)
        assertEquals(60.0, weighted.evaluation().fluencyScore, "integrity must not substitute for free-speech fluency")
    }

    @Test fun `reading accepts only ordered public-prompt subsequences and score boundaries`() {
        assertEquals(WeeklyAssessmentStatus.VALID, fullyAssessedState(25).evaluation().status)
        assertEquals(WeeklyAssessmentStatus.VALID, fullyAssessedState(27).evaluation().status)
        assertEquals(WeeklyAssessmentStatus.INVALID, fullyAssessedState(24).evaluation().status)
        assertEquals(0.0, fullyAssessedState(27, score = 0.0).evaluation().pronunciationScore)
        assertEquals(100.0, fullyAssessedState(27, score = 100.0).evaluation().pronunciationScore)
        assertEquals(WeeklyAssessmentStatus.INVALID, fullyAssessedState(27, score = 100.01).evaluation().status)
        assertEquals(WeeklyAssessmentStatus.INVALID, fullyAssessedState(27, score = Double.NaN).evaluation().status)

        listOf(
            listOf("unrelated"),
            listOf("usually", "I"),
            listOf("I", "I"),
            WeeklyPromptPolicy.readingSlice(0)!!.split(' ') + "extra",
        ).forEach { malformed ->
            val state = WeeklyProtocolState().also { it.attach() }
            val context = reading(0)
            assertEquals(WeeklyProtocolState.Start.Accept, start(state, "bad-${malformed.hashCode()}", context))
            val evidence = PronunciationEvidenceV1(PronunciationEvidenceStatus.CONFIRMED, providerId = "fixture", modelVersion = "v1", words = malformed.map { WordEvidenceV1(it, score = 50.0) })
            assertNotNull(state.commitAssessed("bad-${malformed.hashCode()}", context, 12_000, sha, evidence, "fixture", "v1"))
            assertEquals(WeeklyAssessmentStatus.INVALID, state.evaluation().status)
        }
    }

    @Test fun `malformed scoring fingerprint identity invalidates before a weekly result is exposed`() {
        val state = WeeklyProtocolState().also { it.attach() }
        val context = reading(0)
        assertEquals(WeeklyProtocolState.Start.Accept, start(state, "bad-fingerprint", context))
        assertNull(state.commitAssessed("bad-fingerprint", context, 12_000, sha, confirmedWords(context), "provider-a", "model..v1"))
        assertEquals(WeeklyAssessmentStatus.INVALID, state.evaluation().status)
    }

    private fun fullyAssessedState(scoredWords: Int, validSpeechMs: Long? = 12_000, fluency: Double? = 50.0, integrity: Double = .5, score: Double = 50.0, freeChunks: Int = 10): WeeklyProtocolState {
        val state = WeeklyProtocolState().also { assertTrue(it.attach()) }
        var remaining = scoredWords
        repeat(5) { index ->
            val context = reading(index)
            assertEquals(WeeklyProtocolState.Start.Accept, start(state, "r$index", context))
            val expected = WeeklyPromptPolicy.readingSlice(index)!!.trim().split(Regex("\\s+"))
            val count = minOf(remaining, expected.size)
            remaining -= count
            val words = expected.take(count).map { WordEvidenceV1(it, score = score) }
            assertNotNull(state.commitAssessed("r$index", context, 12_000, sha, PronunciationEvidenceV1(PronunciationEvidenceStatus.CONFIRMED, providerId = "fixture", modelVersion = "v1", words = words), "fixture", "v1"))
        }
        repeat(freeChunks) { index ->
            val context = free(index)
            assertEquals(WeeklyProtocolState.Start.Accept, start(state, "f$index", context))
            assertNotNull(state.commitAssessed("f$index", context, 12_000, sha, PronunciationEvidenceV1(PronunciationEvidenceStatus.CONFIRMED, providerId = "fixture", modelVersion = "v1", integrity = integrity), "fixture", "v1", fluency, validSpeechMs))
        }
        assertEquals(0, remaining)
        return state
    }

    private fun fullyAssessedWithFreeDurations(durations: List<Long>): WeeklyProtocolState {
        require(durations.size == 10)
        // Build a fresh state to test the public aggregation path with an exact duration pattern.
        val fresh = WeeklyProtocolState().also { assertTrue(it.attach()) }
        repeat(5) { index ->
            val context = reading(index)
            assertEquals(WeeklyProtocolState.Start.Accept, start(fresh, "r$index", context))
            assertNotNull(fresh.commitAssessed("r$index", context, 12_000, sha, confirmedWordsForFixture(context), "fixture", "v1"))
        }
        repeat(10) { index ->
            val context = free(index)
            assertEquals(WeeklyProtocolState.Start.Accept, start(fresh, "f$index", context))
            assertNotNull(fresh.commitAssessed("f$index", context, 12_000, sha, PronunciationEvidenceV1(PronunciationEvidenceStatus.CONFIRMED, providerId = "fixture", modelVersion = "v1", integrity = .5), "fixture", "v1", 50.0, durations[index]))
        }
        return fresh
    }

    private fun confirmedWordsForFixture(context: WeeklyAssessmentContext) = PronunciationEvidenceV1(
        PronunciationEvidenceStatus.CONFIRMED, providerId = "fixture", modelVersion = "v1",
        words = WeeklyPromptPolicy.readingSlice(context.chunkIndex)!!.trim().split(Regex("\\s+")).map { WordEvidenceV1(it, score = 50.0) },
    )

    private fun confirmedWords(context: WeeklyAssessmentContext) = PronunciationEvidenceV1(
        PronunciationEvidenceStatus.CONFIRMED, providerId = "provider-a", modelVersion = "model-a",
        words = WeeklyPromptPolicy.readingSlice(context.chunkIndex)!!.trim().split(Regex("\\s+")).map { WordEvidenceV1(it, score = 50.0) },
    )

    private fun setPrivate(state: WeeklyProtocolState, fieldName: String, value: Any) {
        WeeklyProtocolState::class.java.getDeclaredField(fieldName).apply { isAccessible = true }.set(state, value)
    }

    @Test fun `only one websocket attachment is allowed`() { val s = WeeklyProtocolState(); assertTrue(s.attach()); assertFalse(s.attach()) }
}
