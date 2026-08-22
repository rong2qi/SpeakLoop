package com.fireprogram.speakloop.ui

enum class PracticePhase { HOME, HALF_DUPLEX, FEEDBACK, SCRIPTED_RETRY }

data class PracticeUiState(
    val phase: PracticePhase = PracticePhase.HOME,
    val activePracticeSeconds: Int = 0,
    val localDemo: Boolean = true,
    val pronunciationEvidence: String = "ABSTAINED",
) {
    fun start() = copy(phase = PracticePhase.HALF_DUPLEX, activePracticeSeconds = 0)
    fun finishFakeTurn() = copy(phase = PracticePhase.FEEDBACK, activePracticeSeconds = 60)
    fun openRetry() = copy(phase = PracticePhase.SCRIPTED_RETRY)
    fun continuePractice() = copy(phase = PracticePhase.HALF_DUPLEX)
}
