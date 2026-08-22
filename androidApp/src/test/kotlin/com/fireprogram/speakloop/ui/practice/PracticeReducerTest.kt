package com.fireprogram.speakloop.ui.practice

import com.fireprogram.speakloop.network.PracticeSyncState
import com.fireprogram.speakloop.session.SessionStartResult
import org.junit.Assert.*
import org.junit.Test

class PracticeReducerTest {
    @Test fun `pair code is not represented in state and lifecycle requires explicit resume`() {
        var state: PracticeScreenState = PracticeScreenState.PairingRequired
        state = PracticeReducer.reduce(state, PracticeAction.BeginPairing); assertEquals(PracticeScreenState.Pairing, state)
        state = PracticeReducer.reduce(state, PracticeAction.Paired); assertEquals(PracticeScreenState.HomeReady, state)
        state = PracticeReducer.reduce(state, PracticeAction.Start); state = PracticeScreenState.ReadyToSpeak
        state = PracticeReducer.reduce(state, PracticeAction.Pause); assertEquals(PracticeScreenState.Paused, state)
        assertEquals(PracticeScreenState.ReadyToSpeak, PracticeReducer.reduce(state, PracticeAction.Resume))
    }
    @Test fun `errors and fake feedback are privacy safe`() {
        val provider=PracticeReducer.fromStart(SessionStartResult.ProviderPrivacyNoGo) as PracticeScreenState.Error
        assertEquals("SL-E006",provider.code);assertEquals("服务暂时不可用，练习已暂停。",provider.copyZh)
        val local=PracticeReducer.fromSync(PracticeSyncState.LocalPersistenceFailed(1)) as PracticeScreenState.Error
        assertEquals("SL-E013",local.code);assertEquals("本轮无法安全保存。",local.copyZh)
        val vm = PracticeViewModel(); vm.onSyncResult(PracticeSyncState.Active, "ABSTAINED")
        assertEquals(PracticeScreenState.Feedback("ABSTAINED",explanationZh="没听清，这一轮没有评分。"), vm.state.value)
    }
    @Test fun `contract copies for microphone VAD pause unscored and topic are exact`() {
        assertEquals("需要麦克风权限才能开始口语练习。",PracticeContractCopy.MICROPHONE_PERMISSION)
        assertEquals("还没说完吗？",PracticeContractCopy.VAD_PROMPT)
        assertEquals("练习已暂停。回到前台后可以继续。",PracticeContractCopy.PAUSED)
        assertEquals("没听清，这一轮没有评分。",PracticeContractCopy.UNSCORED)
        assertEquals("请输入 1–200 个字符的话题。",PracticeContractCopy.TOPIC_INVALID)
        assertEquals("SL-E003",PracticeErrorCodes.VAD)
    }
    @Test fun `idle lifecycle loss leaves home and pairing reachable rather than pausing duplex`() {
        val home=PracticeViewModel(); home.dispatch(PracticeAction.Paired); home.emergencyStopNow()
        assertEquals(PracticeScreenState.HomeReady,home.state.value)
        assertEquals(com.fireprogram.speakloop.audio.HalfDuplexState.Idle,home.audioState.value)
        val pairing=PracticeViewModel(); pairing.dispatch(PracticeAction.BeginPairing); pairing.emergencyStopNow()
        assertEquals(PracticeScreenState.Pairing,pairing.state.value)
        assertEquals(com.fireprogram.speakloop.audio.HalfDuplexState.Idle,pairing.audioState.value)
    }
    @Test fun `active timer excludes inactive time and stops at fifteen minutes`() {
        val timer = ActivePracticeTimer(); timer.tick(0, true); timer.tick(60_000, true); timer.tick(600_000, false); timer.tick(1_500_000, true)
        // The 600000..1500000 interval was paused, so it cannot be charged retrospectively.
        assertEquals(600, timer.seconds()); assertFalse(timer.finished())
    }
    @Test fun `timer phase boundaries are exact`() {
        val timer = ActivePracticeTimer(); timer.advance(0, true)
        assertEquals(PracticeGate.WARMUP, timer.advance(59_999, true).gate)
        assertEquals(PracticeGate.CONVERSATION, timer.advance(60_000, true).gate)
        assertEquals(PracticeGate.CONVERSATION, timer.advance(659_999, true).gate)
        assertEquals(PracticeGate.REVIEW, timer.advance(660_000, true).gate)
        assertEquals(PracticeGate.REVIEW, timer.advance(899_999, true).gate)
        assertEquals(PracticeGate.FINISHED, timer.advance(900_000, true).gate)
        val inactive = ActivePracticeTimer(); inactive.advance(0, true); inactive.advance(20_000, false)
        assertEquals(20_000, inactive.advance(120_000, false).elapsedMs)
    }
}
