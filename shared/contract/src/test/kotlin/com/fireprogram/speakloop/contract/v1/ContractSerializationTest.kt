package com.fireprogram.speakloop.contract.v1

import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class ContractSerializationTest {
    private val json = Json {
        classDiscriminator = "type"
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @Test
    fun `client messages keep a stable discriminator and version`() {
        val encoded = json.encodeToString<ClientDialogueMessage>(
            UserTextTurn(turnId = "turn-1", text = "Hello"),
        )

        assertTrue(encoded.contains("\"type\":\"turn.user_text\""))
        assertTrue(encoded.contains("\"apiVersion\":\"1.0\""))
        assertEquals(
            UserTextTurn(turnId = "turn-1", text = "Hello"),
            json.decodeFromString<ClientDialogueMessage>(encoded),
        )
    }

    @Test fun `audio turn contract fixes PCM and scripted reference rules`() {
        val start = AudioTurnStart(turnId = "audio-1", kind = AudioTurnKind.SCRIPTED, referenceText = "I enjoy visiting the park", scriptedRetry = ScriptedRetryContext("card-1"))
        assertEquals(start, json.decodeFromString<ClientDialogueMessage>(json.encodeToString<ClientDialogueMessage>(start)))
        kotlin.test.assertFailsWith<IllegalArgumentException> { AudioTurnStart(turnId = "bad", kind = AudioTurnKind.CONVERSATION, referenceText = "not allowed") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { AudioTurnStart(turnId = "bad", kind = AudioTurnKind.SCRIPTED, referenceText = "too short") }
        kotlin.test.assertFailsWith<IllegalArgumentException> { AudioTurnStart(turnId = "bad", kind = AudioTurnKind.SCRIPTED, referenceText = "I enjoy visiting the park") }
    }

    @Test fun `weekly defaults preserve old clients and constrain chunk contexts`() {
        val oldRequest = json.decodeFromString<CreateSessionRequest>("{}")
        assertEquals(SessionPurpose.PRACTICE, oldRequest.purpose)
        assertEquals(null, oldRequest.practiceTopic)
        assertEquals(null, oldRequest.dialogueProviderId)
        assertEquals(null, oldRequest.assessmentProviderId)
        val weekly = AudioTurnStart(
            turnId = "weekly-0", kind = AudioTurnKind.WEEKLY_READING, referenceText = "I usually plan my week",
            weekly = WeeklyAssessmentContext("weekly-anchor-a", 1, WeeklyAssessmentSegment.READING, 0, 0),
        )
        assertEquals(weekly, json.decodeFromString<ClientDialogueMessage>(json.encodeToString<ClientDialogueMessage>(weekly)))
        kotlin.test.assertFailsWith<IllegalArgumentException> {
            AudioTurnStart(turnId = "bad", kind = AudioTurnKind.WEEKLY_FREE_SPEECH, weekly = WeeklyAssessmentContext("a", 1, WeeklyAssessmentSegment.READING, 0, 0))
        }
    }

    @Test fun `practice topics normalize Unicode by code point and freeze the daily catalog`() {
        assertEquals("hello", PracticeTopicPolicyV1.normalizeCustom("\u2003 hello \u2002"))
        assertEquals("😀", PracticeTopicPolicyV1.normalizeCustom(" 😀 "))
        assertEquals(200, PracticeTopicPolicyV1.normalizeCustom("😀".repeat(200)).codePointCount(0, "😀".repeat(200).length))
        assertFailsWith<IllegalArgumentException> { PracticeTopicPolicyV1.normalizeCustom("") }
        assertFailsWith<IllegalArgumentException> { PracticeTopicPolicyV1.normalizeCustom("😀".repeat(201)) }
        assertFailsWith<IllegalArgumentException> { PracticeTopicPolicyV1.normalize(DailyPracticeTopicV1("unknown", 1)) }
        assertFailsWith<IllegalArgumentException> { PracticeTopicPolicyV1.normalize(DailyPracticeTopicV1("daily-routines", 99)) }
        val custom = CustomPracticeTopicV1("\u2002A custom topic\u2003")
        assertEquals(CustomPracticeTopicV1("A custom topic"), PracticeTopicPolicyV1.normalize(custom))
        assertEquals(custom, json.decodeFromString<PracticeTopicV1>(json.encodeToString<PracticeTopicV1>(custom)))
    }

    @Test fun `weekly evaluation defaults to abstained when score fields are absent`() {
        val evaluation = json.decodeFromString<WeeklyAssessmentEvaluation>("{}")
        assertEquals(WeeklyAssessmentStatus.ABSTAINED, evaluation.status)
        assertEquals(null, evaluation.totalScore)
    }

    @Test fun `weekly evaluation rejects unsafe numeric and nonvalid score shapes`() {
        val fp=ScoringFingerprintV1("provider","v1","weekly","p1")
        fun valid(score:Double=75.0,free:Long=60_000, fingerprint:ScoringFingerprintV1=fp)=WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.VALID,readingCoverage=.9,freeSpeechValidMs=free,pronunciationScore=75.0,fluencyScore=75.0,totalScore=score,fingerprint=fingerprint)
        assertFailsWith<IllegalArgumentException>{valid(Double.NaN)}; assertFailsWith<IllegalArgumentException>{valid(Double.POSITIVE_INFINITY)}; assertFailsWith<IllegalArgumentException>{valid(free=120_001)}
        assertFailsWith<IllegalArgumentException>{valid(fingerprint=ScoringFingerprintV1("fake","v1","weekly","p1"))}
        assertFailsWith<IllegalArgumentException>{WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.ABSTAINED,totalScore=1.0)}
        assertFailsWith<IllegalArgumentException>{WeeklyAssessmentEvaluation(WeeklyAssessmentStatus.INVALID,invalidReason="INTERRUPTED",fingerprint=fp)}
    }

    @Test fun `practice purpose is omitted while weekly is explicit`() {
        assertTrue(!json.encodeToString(SessionDescriptorV1(sessionId="s",providerId="fake",controlWsPath="/x",media=ProxyMediaSpec("/x"),reservationId="r",reservedFen=1,expiresAtEpochMs=1,recovery=RecoveryCapabilityV1(true,1))).contains("purpose"))
        assertTrue(json.encodeToString(CreateSessionRequest(purpose=SessionPurpose.WEEKLY)).contains("WEEKLY"))
    }

    @Test
    fun `turn result round trips without losing money precision`() {
        val expected = TurnResult(
            envelope = PracticeEnvelopeV1(
                type = "turn.result",
                sessionId = "session-1",
                turnId = "turn-1",
                seq = 7,
                occurredAtEpochMs = 1000,
            ),
            feedback = TurnFeedbackV1(
                assistantReplyEn = "Practice echo: hello",
                pronunciationEvidence = PronunciationEvidenceV1(
                    status = PronunciationEvidenceStatus.ABSTAINED,
                    abstainReason = "FAKE_PROVIDER_NO_ASSESSMENT",
                ),
                abstainReason = "FAKE_PROVIDER_NO_ASSESSMENT",
                providerId = "fake",
                costFen = 1,
            ),
        )

        val encoded = json.encodeToString<ServerDialogueMessage>(expected)
        assertEquals(expected, json.decodeFromString<ServerDialogueMessage>(encoded))
    }

    @Test fun `dialogue error turn id is optional opaque correlation only`() {
        val error=DialogueError(code="SCRIPTED_CARD_INVALID",message="safe",turnId="turn-1")
        assertEquals(error,json.decodeFromString<ServerDialogueMessage>(json.encodeToString<ServerDialogueMessage>(error)))
        assertFailsWith<IllegalArgumentException>{ DialogueError(code="x",message="x",turnId="reference text leaks") }
    }

    @Test fun `audio ready carries an exact generation and relative capture lease`() {
        val ready = AudioTurnReady(
            turnId = "turn-ready",
            captureGeneration = 7,
            captureDeadlineEpochMs = 1_800_000_000_000,
            captureLeaseMs = 18_250,
        )
        assertEquals(ready, json.decodeFromString<ServerDialogueMessage>(json.encodeToString<ServerDialogueMessage>(ready)))
        assertFailsWith<IllegalArgumentException> { ready.copy(captureLeaseMs = 0) }
        assertFailsWith<IllegalArgumentException> { ready.copy(captureLeaseMs = 20_001) }
    }

    @Test
    fun `session contract exposes sealed media and recovery semantics`() {
        val expected = SessionDescriptorV1(
            sessionId = "session-1",
            providerId = "fake",
            controlWsPath = "/api/v1/ws/dialogue/session-1",
            media = ProxyMediaSpec("/api/v1/ws/dialogue/session-1"),
            recovery = RecoveryCapabilityV1(
                supported = true,
                windowSeconds = 45,
            ),
            reservationId = "reserve-1",
            reservedFen = 100,
            expiresAtEpochMs = 1234,
        )

        val encoded = json.encodeToString(expected)
        assertTrue(encoded.contains("\"type\":\"proxy\""))
        val decoded = json.decodeFromString<SessionDescriptorV1>(encoded)
        assertEquals(expected, decoded)
        assertEquals("fake", decoded.dialogueProviderId)
        assertEquals("fake-assessment", decoded.assessmentProviderId)
    }

    @Test
    fun `budget snapshot preserves the frozen fail closed fields`() {
        val snapshot = BudgetSnapshotV1(
            month = "2026-08",
            limitFen = 20_000,
            fixedFen = 8_500,
            committedFen = 100,
            reservedFen = 200,
            projectedFen = 8_800,
            availableFen = 11_200,
            warningLevel = BudgetWarningLevel.NORMAL,
            newCloudSessionsAllowed = true,
        )
        assertEquals(snapshot, json.decodeFromString<BudgetSnapshotV1>(json.encodeToString(snapshot)))
    }
}
