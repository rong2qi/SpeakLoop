package com.fireprogram.speakloop.ui.practice

import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.onboarding.OnboardingStorage
import com.fireprogram.speakloop.onboarding.OnboardingStore
import com.fireprogram.speakloop.session.BudgetRefreshState
import com.fireprogram.speakloop.session.SessionStartResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PracticeProductDomainTest {
    private val dispatcher=StandardTestDispatcher()
    @Before fun setMain(){Dispatchers.setMain(dispatcher)}
    @After fun resetMain(){Dispatchers.resetMain()}

    @Test fun `onboarding enters product only after verified commit`() {
        val ok=PracticeViewModel(onboardingStore=OnboardingStore(MemoryOnboarding()))
        assertEquals(OnboardingUiState.Required,ok.onboarding.value);ok.completeOnboarding();assertEquals(OnboardingUiState.Completed,ok.onboarding.value)
        val failed=PracticeViewModel(onboardingStore=OnboardingStore(MemoryOnboarding(commit=false)))
        failed.completeOnboarding();assertTrue(failed.onboarding.value is OnboardingUiState.CommitFailed)
    }

    @Test fun `missing onboarding store fails closed and cannot enter product`() {
        val vm=PracticeViewModel(onboardingStore=null)
        assertEquals(OnboardingUiState.Required,vm.onboarding.value)
        vm.completeOnboarding()
        assertEquals(OnboardingUiState.CommitFailed("ONBOARDING_STORAGE"),vm.onboarding.value)
    }

    @Test fun `custom topic validates zero one two hundred and two hundred one Unicode code points with zero invalid starts`()=runTest(dispatcher) {
        var starts=0;val vm=PracticeViewModel(configuredSessionStarter={_,_->starts++;SessionStartResult.BudgetUnavailable})
        vm.selectCustomTopic();vm.editCustomTopic(" \u2003 ");if(vm.preparePracticeStart())vm.beginConfiguredSession(true);runCurrent();assertEquals("SL-E016",vm.topic.value.errorCode);assertEquals(0,starts)
        vm.editCustomTopic(" 😀 ");assertTrue(vm.preparePracticeStart());assertEquals(CustomPracticeTopicV1("😀"),vm.frozenTopicForTest())
        vm.editCustomTopic("😀".repeat(200));assertTrue(vm.preparePracticeStart());assertEquals(200,(vm.frozenTopicForTest() as CustomPracticeTopicV1).normalizedText.codePointCount(0,400))
        vm.editCustomTopic("😀".repeat(201));if(vm.preparePracticeStart())vm.beginConfiguredSession(true);runCurrent();assertEquals("SL-E016",vm.topic.value.errorCode);assertEquals(0,starts)
    }

    @Test fun `permission callback uses exact topic frozen before selection changes`()=runTest(dispatcher) {
        var received:PracticeTopicV1?=null
        val vm=PracticeViewModel(configuredSessionStarter={_,topic->received=topic;SessionStartResult.BudgetUnavailable})
        vm.selectCustomTopic();vm.editCustomTopic("  travel with friends  ");assertTrue(vm.preparePracticeStart());vm.editCustomTopic("a different later topic");vm.beginConfiguredSession(true);runCurrent()
        assertEquals(CustomPracticeTopicV1("travel with friends"),received)
    }

    @Test fun `budget thresholds gate normal saving blocked and unknown modes`() {
        fun ui(projected:Long)=BudgetUiState.from(BudgetRefreshState.Available(budget(projected)))
        assertEquals(BudgetModeUi.NORMAL,ui(17_499).mode);assertTrue(ui(17_499).canStartCloud)
        assertEquals(BudgetModeUi.SAVING,ui(17_500).mode);assertTrue(ui(17_500).canStartCloud)
        assertEquals(BudgetModeUi.SAVING,ui(18_999).mode);assertTrue(ui(18_999).canStartCloud)
        assertEquals(BudgetModeUi.BLOCKED,ui(19_000).mode);assertFalse(ui(19_000).canStartCloud)
        assertEquals(BudgetModeUi.BLOCKED,ui(20_000).mode);assertFalse(ui(20_000).canStartCloud)
        assertEquals(BudgetModeUi.UNKNOWN,BudgetUiState.from(BudgetRefreshState.Unavailable).mode);assertFalse(BudgetUiState.from(BudgetRefreshState.Unavailable).canStartCloud)
    }

    @Test fun `AC 042 saving budget shows stable code and contract copy`() {
        val status=BudgetUiState.from(BudgetRefreshState.Available(budget(17_500))).status()
        assertEquals("SL-E009",status.code);assertEquals("本月已接近预算上限，已切换为节省模式。",status.copyZh)
    }

    @Test fun `AC 043 blocked budget at 190 shows stable code and contract copy`() {
        val status=BudgetUiState.from(BudgetRefreshState.Available(budget(19_000))).status()
        assertEquals("SL-E010",status.code);assertEquals("本月云端练习额度已用完，仍可离线复习。",status.copyZh)
        val error=PracticeReducer.fromStart(SessionStartResult.BudgetBlocked) as PracticeScreenState.Error
        assertEquals("SL-E010",error.code);assertEquals(status.copyZh,error.copyZh)
    }

    @Test fun `AC 044 hard ceiling at 200 stays blocked with no cloud start`() {
        val ui=BudgetUiState.from(BudgetRefreshState.Available(budget(20_000)))
        assertEquals(BudgetModeUi.BLOCKED,ui.mode);assertFalse(ui.canStartCloud);assertEquals("SL-E010",ui.status().code)
    }

    @Test fun `AC 045 unknown budget fails closed with exact copy`() {
        val ui=BudgetUiState.from(BudgetRefreshState.Unavailable);val status=ui.status()
        assertFalse(ui.canStartCloud);assertEquals("SL-E011",status.code);assertEquals("暂时无法确认本月额度，云端练习已暂停。",status.copyZh)
        val error=PracticeReducer.fromStart(SessionStartResult.BudgetUnavailable) as PracticeScreenState.Error
        assertEquals("SL-E011",error.code);assertEquals(status.copyZh,error.copyZh)
        val offline=requireNotNull(ui.offlineStatus());assertEquals("SL-E018",offline.code);assertEquals("当前无法开始云端练习，仍可离线复习。",offline.copyZh)
    }

    @Test fun `timer phase decomposition is exact at all six boundaries and pause is free`() {
        fun clock(ms:Long)=PracticeClockUi(ms,900_000-ms,when{ms>=900_000->PracticeGate.FINISHED;ms>=660_000->PracticeGate.REVIEW;ms>=60_000->PracticeGate.CONVERSATION;else->PracticeGate.WARMUP})
        assertEquals(PracticeGate.WARMUP,clock(59_999).gate);assertEquals(PracticeGate.CONVERSATION,clock(60_000).gate);assertEquals(PracticeGate.CONVERSATION,clock(659_999).gate);assertEquals(PracticeGate.REVIEW,clock(660_000).gate);assertEquals(PracticeGate.REVIEW,clock(899_999).gate);assertEquals(PracticeGate.FINISHED,clock(900_000).gate)
        assertEquals(PracticePhaseDurations(60_000,600_000,240_000),clock(900_000).phaseDurations())
        val timer=ActivePracticeTimer();timer.advance(0,true);timer.advance(60_000,false);assertEquals(60_000,timer.advance(600_000,false).elapsedMs)
    }

    @Test fun `summary early full and duplicate events are strictly derived`() {
        val p=PracticeSessionProgressTracker();p.result(1,PronunciationEvidenceStatus.CONFIRMED,true);p.result(1,PronunciationEvidenceStatus.ABSTAINED,true);p.result(2,PronunciationEvidenceStatus.ABSTAINED,false);p.error("t3","X");p.error("t3","Y");p.skip("2");p.skip("2")
        val early=p.summary(PracticeClockUi(100_000,800_000,PracticeGate.CONVERSATION));assertEquals(60_000,early.warmupMs);assertEquals(40_000,early.conversationMs);assertEquals(2,early.confirmedTurns);assertEquals(1,early.e2Count);assertEquals(1,early.abstainedCount);assertEquals(1,early.skippedCount);assertEquals(1,early.errorCount);assertFalse(early.completed15Min)
        val full=p.summary(PracticeClockUi(900_000,0,PracticeGate.FINISHED));assertEquals(240_000,full.reviewMs);assertTrue(full.completed15Min)
    }

    @Test fun `view model early and full finish are idempotent`() {
        var now=60_000L;val early=PracticeViewModel(elapsedRealtime={now});early.installPendingForTest("t",AudioTurnKind.CONVERSATION,false);early.advanceTimer(0);early.advanceTimer(now);early.finishSession();val first=early.finishedSummary.value!!.summary;early.finishSession();assertEquals(first,early.finishedSummary.value!!.summary);assertFalse(first.completed15Min)
        val full=PracticeViewModel();full.installPendingForTest("t",AudioTurnKind.CONVERSATION,false);full.advanceTimer(0);full.advanceTimer(900_000);assertTrue(full.finishedSummary.value!!.summary.completed15Min)
    }

    @Test fun `pause and resume settle the exact transition instant`() {
        var now=0L;val vm=PracticeViewModel(elapsedRealtime={now});vm.installPendingForTest("t",AudioTurnKind.CONVERSATION,false);vm.advanceTimer(now);now=60_000;vm.pausePractice();assertEquals(60_000,vm.clock.value.elapsedMs);now=120_000;vm.advanceTimer(now);assertEquals(60_000,vm.clock.value.elapsedMs);vm.resumeAfterPause();now=180_000;vm.advanceTimer(now);assertEquals(120_000,vm.clock.value.elapsedMs)
    }

    @Test fun `awaiting and recovery states never accrue active practice time`() {
        var now=0L;val vm=PracticeViewModel(elapsedRealtime={now})
        vm.installPendingForTest("awaiting",AudioTurnKind.CONVERSATION,true);vm.advanceTimer(now)
        now=60_000;vm.advanceTimer(now);assertEquals(0,vm.clock.value.elapsedMs)
        listOf(PracticeScreenState.Connecting,PracticeScreenState.Paused,PracticeScreenState.Error("offline",PracticeErrorCodes.NETWORK)).forEach { state ->
            vm.setScreenForProductTest(state);now+=60_000;vm.advanceTimer(now);assertEquals(0,vm.clock.value.elapsedMs)
        }
    }

    @Test fun `only complete exact scripted evidence exposes E2 while malicious conversation is forced E1`()=runTest(dispatcher) {
        val conversation=PracticeViewModel();conversation.installPendingForTest("c",AudioTurnKind.CONVERSATION,true);conversation.injectForTest(result("c",1,PronunciationEvidenceStatus.CONFIRMED));val e1=conversation.state.value as PracticeScreenState.Feedback
        assertEquals("NOT_REQUESTED",e1.evidence);assertNull(e1.referenceText);assertNull(e1.actionZh);assertTrue(e1.words.isEmpty());conversation.finishSession();assertEquals(0,conversation.finishedSummary.value!!.summary.e2Count)

        val confirmed=PracticeViewModel();confirmed.installPendingForTest("t",AudioTurnKind.SCRIPTED,true,reference="American stress pattern");confirmed.injectForTest(result("t",1,PronunciationEvidenceStatus.CONFIRMED));val card=confirmed.state.value as PracticeScreenState.Feedback
        assertEquals("American stress pattern",card.referenceText);assertEquals("E2 action",card.actionZh);assertEquals("American",card.words.first().word);assertEquals("AH 88.0",card.words.first().phones.single());confirmed.finishSession();assertEquals(1,confirmed.finishedSummary.value!!.summary.e2Count)
        val abstain=PracticeViewModel();abstain.installPendingForTest("a",AudioTurnKind.CONVERSATION,true);abstain.injectForTest(result("a",1,PronunciationEvidenceStatus.ABSTAINED));assertEquals("没听清，这一轮没有评分。",(abstain.state.value as PracticeScreenState.Feedback).explanationZh)
    }

    @Test fun `incomplete or mismatched scripted evidence is fail closed and hides acoustic fields`()=runTest(dispatcher) {
        val vm=PracticeViewModel();vm.installPendingForTest("t",AudioTurnKind.SCRIPTED,true,reference="American stress pattern")
        vm.injectForTest(result("t",1,PronunciationEvidenceStatus.CONFIRMED,modelVersion=null))
        val feedback=vm.state.value as PracticeScreenState.Feedback
        assertEquals("ABSTAINED",feedback.evidence);assertEquals("没听清，这一轮没有评分。",feedback.explanationZh);assertNull(feedback.referenceText);assertTrue(feedback.words.isEmpty())
    }

    @Test fun `E2 duration gate accepts 800 through 12000 and rejects adjacent boundaries`() {
        val feedback=result("t",1,PronunciationEvidenceStatus.CONFIRMED).feedback
        assertNull(E2EvidenceGate.evaluate(AudioTurnKind.SCRIPTED,"American stress pattern",null,feedback))
        assertNull(E2EvidenceGate.evaluate(AudioTurnKind.SCRIPTED,"American stress pattern",799,feedback))
        assertNotNull(E2EvidenceGate.evaluate(AudioTurnKind.SCRIPTED,"American stress pattern",800,feedback))
        assertNotNull(E2EvidenceGate.evaluate(AudioTurnKind.SCRIPTED,"American stress pattern",12_000,feedback))
        assertNull(E2EvidenceGate.evaluate(AudioTurnKind.SCRIPTED,"American stress pattern",12_001,feedback))
    }

    @Test fun `unpaired budget refresh expires only home and never interrupts an active session`()=runTest(dispatcher) {
        val home=PracticeViewModel(onboardingStore=OnboardingStore(MemoryOnboarding(initial=true)),configuredBudgetRefresher={BudgetRefreshState.Unpaired})
        home.setScreenForProductTest(PracticeScreenState.HomeReady);home.refreshBudget();runCurrent();assertEquals(PracticeScreenState.PairingRequired,home.state.value);assertTrue(home.pairingExpired.value)
        val active=PracticeViewModel(onboardingStore=OnboardingStore(MemoryOnboarding(initial=true)),configuredBudgetRefresher={BudgetRefreshState.Unpaired})
        active.setScreenForProductTest(PracticeScreenState.Recording);active.refreshBudget();runCurrent();assertEquals(PracticeScreenState.Recording,active.state.value);assertFalse(active.pairingExpired.value)
    }

    @Test fun `stable error code mapping keeps VAD lifecycle network service and storage distinct`() {
        val provider=PracticeReducer.fromStart(SessionStartResult.ProviderPrivacyNoGo) as PracticeScreenState.Error
        assertEquals("SL-E006",provider.code);assertEquals("服务暂时不可用，练习已暂停。",provider.copyZh)
        val protocol=PracticeReducer.fromStart(SessionStartResult.ProtocolRejected("SECRET endpoint raw")) as PracticeScreenState.Error
        assertEquals("SL-E005",protocol.code);assertEquals("网络中断，这一轮录音已删除。",protocol.copyZh);assertFalse(protocol.copyZh.contains("SECRET"))
        val ack=PracticeReducer.fromSync(com.fireprogram.speakloop.network.PracticeSyncState.AckPending(1)) as PracticeScreenState.Error
        assertEquals("SL-E005",ack.code);assertEquals("网络中断，这一轮录音已删除。",ack.copyZh)
        val credential=PracticeReducer.fromSync(com.fireprogram.speakloop.network.PracticeSyncState.NewSessionRequired("expired")) as PracticeScreenState.Error
        assertEquals("SL-E017",credential.code);assertEquals("安全连接已过期，练习已暂停。",credential.copyZh)
        val local=PracticeReducer.fromSync(com.fireprogram.speakloop.network.PracticeSyncState.LocalPersistenceFailed(1)) as PracticeScreenState.Error
        assertEquals("SL-E013",local.code);assertEquals("本轮无法安全保存。",local.copyZh)
        val partial=PracticeReducer.partialFeedbackFailure();assertEquals("SL-E007",partial.code);assertEquals("本轮部分反馈不可用。",partial.copyZh)
        val paused=PracticeReducer.pausedFailure();assertEquals("SL-E004",paused.code);assertEquals("练习已暂停。回到前台后可以继续。",paused.copyZh)
        val deletion=PracticeReducer.deletionFailed();assertEquals("SL-E015",deletion.code);assertEquals("没有删除成功，请重试。",deletion.copyZh)
        assertEquals("SL-E012",PracticeErrorCodes.TEMP_AUDIO_CLEANUP)
        assertEquals("SL-E001",PracticeErrorCodes.MICROPHONE);assertEquals("SL-E002",PracticeErrorCodes.UNSCORED);assertEquals("SL-E003",PracticeErrorCodes.VAD)
    }

    @Test fun `skip continue pause and continue speaking create zero cloud sessions`()=runTest(dispatcher) {
        var starts=0
        val recording=PracticeViewModel(configuredSessionStarter={_,_->starts++;SessionStartResult.BudgetUnavailable});recording.installPendingForTest("r",AudioTurnKind.CONVERSATION,false);recording.continueSpeaking();assertEquals(PracticeScreenState.Recording,recording.state.value);recording.pausePractice();assertEquals(PracticeScreenState.Paused,recording.state.value)
        val skip=PracticeViewModel(configuredSessionStarter={_,_->starts++;SessionStartResult.BudgetUnavailable});skip.installPendingForTest("s",AudioTurnKind.CONVERSATION,true);skip.injectForTest(result("s",1,PronunciationEvidenceStatus.ABSTAINED));skip.skipFeedback();assertEquals(PracticeScreenState.ReadyToSpeak,skip.state.value)
        val proceed=PracticeViewModel(configuredSessionStarter={_,_->starts++;SessionStartResult.BudgetUnavailable});proceed.installPendingForTest("c",AudioTurnKind.CONVERSATION,true);proceed.injectForTest(result("c",1,PronunciationEvidenceStatus.ABSTAINED));proceed.continueAfterFeedback();assertEquals(PracticeScreenState.ReadyToSpeak,proceed.state.value);assertEquals(0,starts)
    }

    private fun budget(projected:Long)=BudgetSnapshotV1(month="2026-08",limitFen=20_000,fixedFen=0,committedFen=projected,reservedFen=0,projectedFen=projected,availableFen=(20_000-projected).coerceAtLeast(0),warningLevel=BudgetWarningLevel.NORMAL,newCloudSessionsAllowed=projected<19_000,failClosed=true)
    private fun result(turn:String,seq:Long,status:PronunciationEvidenceStatus,modelVersion:String?="model-1")=TurnResult(envelope=PracticeEnvelopeV1(type="turn.result",sessionId="s",turnId=turn,seq=seq,occurredAtEpochMs=1),feedback=TurnFeedbackV1(
        assistantReplyEn="ok",explanationZh="explain",primaryIssue=if(status==PronunciationEvidenceStatus.CONFIRMED)CoachingIssueV1("E2","E2 action","safe")else null,
        pronunciationEvidence=PronunciationEvidenceV1(status,referenceText="American stress pattern",providerId="provider",modelVersion=modelVersion,tipId=1,snrDb=24.0,clipRatio=.01,integrity=.99,alignmentRatio=.95,words=if(status==PronunciationEvidenceStatus.CONFIRMED)listOf(
            WordEvidenceV1("American",90.0,0,200,listOf(PhoneEvidenceV1("AH",88.0,false))),WordEvidenceV1("stress",91.0,200,400,listOf(PhoneEvidenceV1("S",89.0,false))),WordEvidenceV1("pattern",92.0,400,600,listOf(PhoneEvidenceV1("P",90.0,false))),
        )else emptyList()),providerId="provider",modelVersion=modelVersion,costFen=1))
    private class MemoryOnboarding(private val commit:Boolean=true,initial:Boolean=false):OnboardingStorage{private var value:Boolean?=initial.takeIf{it};override fun read()=value;override fun commitCompleted():Boolean{if(commit)value=true;return commit};override fun clear():Boolean{value=null;return true}}
}
