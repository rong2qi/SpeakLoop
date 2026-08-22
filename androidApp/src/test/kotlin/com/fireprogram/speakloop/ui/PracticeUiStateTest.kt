package com.fireprogram.speakloop.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PracticeUiStateTest {
    @Test fun `local fake flow stays half duplex and abstains from pronunciation judgment`() {
        val feedback = PracticeUiState().start().finishFakeTurn()
        assertEquals(PracticePhase.FEEDBACK, feedback.phase)
        assertEquals("ABSTAINED", feedback.pronunciationEvidence)
        assertTrue(feedback.localDemo)
        assertEquals(PracticePhase.SCRIPTED_RETRY, feedback.openRetry().phase)
    }
}
