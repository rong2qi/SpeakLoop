package com.fireprogram.speakloop.ui.practice

import com.fireprogram.speakloop.audio.*
import com.fireprogram.speakloop.network.*
import kotlinx.coroutines.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import com.fireprogram.speakloop.contract.v1.*
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PracticeViewModelTurnActorTest {
    private val dispatcher=StandardTestDispatcher()
    @Before fun main(){Dispatchers.setMain(dispatcher)}
    @After fun reset(){Dispatchers.resetMain()}

    @Test fun `old duplicate result during new Recording is UI inert`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("new",AudioTurnKind.CONVERSATION,false);vm.injectForTest(result("old",1));assertEquals(PracticeScreenState.Recording,vm.state.value);assertEquals(HalfDuplexState.Capturing,vm.audioState.value)}
    @Test fun `old result during new Awaiting cannot complete reply token`()=runTest(dispatcher){val vm=PracticeViewModel();val reply=vm.installPendingForTest("new",AudioTurnKind.CONVERSATION,true);vm.injectForTest(result("old",1));assertEquals(HalfDuplexState.AwaitingReply(reply!!),vm.audioState.value);assertEquals(PracticeScreenState.Awaiting,vm.state.value)}
    @Test fun `scripted launch barrier freezes origin card while newer card appears`()=runTest(dispatcher){val vm=PracticeViewModel();val p=policy("card-a",3,0);val card=vm.seedRetryCardForTest("card-a",1,p)!!;val origin=PracticeScreenState.Feedback("ABSTAINED",retryCard=card);vm.installPendingForTest("try",AudioTurnKind.SCRIPTED,true,origin,"card-a",card.referenceText);vm.seedRetryCardForTest("card-b",2,policy("card-b",3,0));vm.injectForTest(DialogueError(code="PROVIDER_TURN_FAILED",message="x",turnId="try"));assertEquals("card-a",(vm.state.value as PracticeScreenState.Feedback).retryCard?.cardId)}
    @Test fun `awaiting emergency synchronously pauses turn actor and resume is explicit`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("turn",AudioTurnKind.CONVERSATION,true);vm.emergencyStopNow();assertEquals(PracticeScreenState.Paused,vm.state.value);assertEquals(HalfDuplexState.Paused,vm.audioState.value)}
    @Test fun `matching error restores origin while unknown error is inert`()=runTest(dispatcher){val vm=PracticeViewModel();val card=vm.seedRetryCardForTest(policy=policy("card",3,0))!!;val origin=PracticeScreenState.Feedback("ABSTAINED",retryCard=card);vm.installPendingForTest("try",AudioTurnKind.SCRIPTED,true,origin,"card",card.referenceText);vm.injectForTest(DialogueError(code="TURN_CHARGE_FAILED",message="x",turnId="old"));assertEquals(PracticeScreenState.Awaiting,vm.state.value);vm.injectForTest(DialogueError(code="TURN_CHARGE_FAILED",message="x",turnId="try"));assertEquals(origin,vm.state.value)}
    @Test fun `Paused result cleans reply and resume starts exact three second presentation`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("turn",AudioTurnKind.CONVERSATION,true);vm.emergencyStopNow();vm.injectForTest(result("turn",1,offer=true));assertEquals(PracticeScreenState.Paused,vm.state.value);vm.resumeAfterPause();assertTrue(vm.state.value is PracticeScreenState.Feedback);advanceTimeBy(2_999);runCurrent();assertTrue(vm.state.value is PracticeScreenState.Feedback);advanceTimeBy(1);runCurrent();assertEquals(PracticeScreenState.ReadyToSpeak,vm.state.value)}
    @Test fun `PCM completion barrier waits then advances at 2999 and 3000`()=runTest(dispatcher){val vm=PracticeViewModel();val reply=vm.installPendingForTest("turn",AudioTurnKind.CONVERSATION,true)!!;val output=vm.outputStartedForTest(reply)!!;vm.injectForTest(result("turn",1,offer=true));advanceTimeBy(4_000);runCurrent();assertTrue(vm.state.value is PracticeScreenState.Feedback);vm.outputCompletedForTest(output);advanceTimeBy(2_999);runCurrent();assertTrue(vm.state.value is PracticeScreenState.Feedback);advanceTimeBy(1);runCurrent();assertEquals(PracticeScreenState.ReadyToSpeak,vm.state.value)}
    @Test fun `paused scripted abort restores frozen origin on resume`()=runTest(dispatcher){val vm=PracticeViewModel();val card=vm.seedRetryCardForTest(policy=policy("card",3,0))!!;val origin=PracticeScreenState.Feedback("ABSTAINED",retryCard=card);vm.installPendingForTest("try",AudioTurnKind.SCRIPTED,true,origin,"card",card.referenceText);vm.emergencyStopNow();vm.abortPendingForTest();vm.resumeAfterPause();assertEquals(origin,vm.state.value)}
    @Test fun `old AssistantAudioChunk never starts output sink`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("new",AudioTurnKind.CONVERSATION,true);vm.injectForTest(AssistantAudioChunk(turnId="old",pcmBase64=Base64.getEncoder().encodeToString(byteArrayOf(1,2)),final=true));assertEquals(0,vm.assistantSinkStartsForTest);assertTrue(vm.audioState.value is HalfDuplexState.AwaitingReply)}
    @Test fun `current Feedback pause resume restarts full presentation delay`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("turn",AudioTurnKind.CONVERSATION,true);vm.injectForTest(result("turn",1,true));vm.emergencyStopNow();advanceTimeBy(9_000);vm.resumeAfterPause();advanceTimeBy(2_999);runCurrent();assertTrue(vm.state.value is PracticeScreenState.Feedback);advanceTimeBy(1);runCurrent();assertEquals(PracticeScreenState.ReadyToSpeak,vm.state.value)}
    @Test fun `exact unknown error cleans current while wrong turn remains inert`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("turn",AudioTurnKind.CONVERSATION,true);vm.injectForTest(DialogueError(code="UNKNOWN_FATAL",message="x",turnId="wrong"));assertTrue(vm.audioState.value is HalfDuplexState.AwaitingReply);vm.injectForTest(DialogueError(code="UNKNOWN_FATAL",message="x",turnId="turn"));assertEquals(HalfDuplexState.Idle,vm.audioState.value);assertTrue(vm.state.value is PracticeScreenState.Error)}
    @Test fun `second session may reuse sequence one without replay suppression`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("one",AudioTurnKind.CONVERSATION,true);vm.injectForTest(result("one",1,true));vm.resetSessionForTest();vm.installPendingForTest("two",AudioTurnKind.CONVERSATION,true);vm.injectForTest(result("two",1,true));assertEquals("two",(vm.state.value as PracticeScreenState.Feedback).retryCard?.cardId)}
    @Test fun `stale assistant handler cannot clear newer partial assembler`()=runTest(dispatcher){val vm=PracticeViewModel();vm.installPendingForTest("new",AudioTurnKind.CONVERSATION,true);val pcm=Base64.getEncoder().encodeToString(byteArrayOf(0,0));vm.injectForTest(AssistantAudioChunk(turnId="new",pcmBase64=pcm,final=false));assertEquals("new",vm.assemblerTurnForTest());vm.injectForTest(AssistantAudioChunk(turnId="old",pcmBase64=pcm,final=true));assertEquals("new",vm.assemblerTurnForTest());vm.injectForTest(AssistantAudioChunk(turnId="new",pcmBase64=pcm,final=true));assertNull(vm.assemblerTurnForTest())}
    @Test fun `fake TTS callback is the presentation completion barrier`()=runTest(dispatcher){val tts=FakeTts();val vm=PracticeViewModel(localQaTts=tts,localQaEnabled=true);vm.setAudioFocusPort(Focus());vm.installPendingForTest("turn",AudioTurnKind.CONVERSATION,true);vm.injectForTest(result("turn",1,true));advanceTimeBy(9_000);assertTrue(vm.state.value is PracticeScreenState.Feedback);tts.done!!.invoke();runCurrent();advanceTimeBy(2_999);runCurrent();assertTrue(vm.state.value is PracticeScreenState.Feedback);advanceTimeBy(1);runCurrent();assertEquals(PracticeScreenState.ReadyToSpeak,vm.state.value)}
    @Test fun `real coordinator scripted Awaiting lifecycle clears vault and restores frozen origin`()=runTest(dispatcher){
        val source=BlockingSource();val channel=RecordingChannel()
        val coordinator=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default)
        var handle:RecordingHandle?=null
        assertTrue("start",coordinator.start(true,true,true,true,AudioTurnKind.SCRIPTED,"I enjoy visiting the park",ScriptedRetryContext("card")){handle=it})
        assertTrue("frame",channel.frame.await(2,TimeUnit.SECONDS))
        assertTrue("stop",coordinator.stop());assertNotNull("favorite",coordinator.favorite())
        val vm=PracticeViewModel();vm.installRecorderForTest(coordinator)
        val card=vm.seedRetryCardForTest(policy=policy("card",3,0))!!;val origin=PracticeScreenState.Feedback("ABSTAINED",retryCard=card)
        vm.installPendingForTest(handle!!.turnId,AudioTurnKind.SCRIPTED,true,origin,"card",card.referenceText)
        vm.emergencyStopNow();assertEquals(RecordingState.IDLE,coordinator.currentState());assertNull(coordinator.favorite())
        vm.resumeAfterPause();assertEquals(origin,vm.state.value)
    }
    @Test fun `exact Capturing error physically releases cancels and returns Idle`()=runTest(dispatcher){val source=BlockingSource();val channel=RecordingChannel();val coordinator=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var handle:RecordingHandle?=null;assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={handle=it}));assertTrue(source.first.await(2,TimeUnit.SECONDS));val vm=PracticeViewModel();vm.installRecorderForTest(coordinator);vm.installPendingForTest(handle!!.turnId,AudioTurnKind.CONVERSATION,false);vm.injectForTest(DialogueError(code="UNKNOWN",message="x",turnId=handle!!.turnId));assertEquals(RecordingState.IDLE,coordinator.currentState());assertTrue(source.releases>0);assertTrue(channel.messages.any{it is CancelAudioTurn});assertEquals(HalfDuplexState.Idle,vm.audioState.value)}
    @Test fun `finish during real Capturing synchronously releases mic clears vault and sends no cancel`()=runTest(dispatcher){
        val source=BlockingSource();val channel=RecordingChannel();val coordinator=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var handle:RecordingHandle?=null
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={handle=it}));assertTrue(source.first.await(2,TimeUnit.SECONDS))
        val vm=PracticeViewModel();vm.installPendingForTest(handle!!.turnId,AudioTurnKind.CONVERSATION,false);vm.installRecorderForTest(coordinator)
        vm.finishSession()
        assertEquals(PracticeScreenState.Finished,vm.state.value);assertEquals(RecordingState.IDLE,coordinator.currentState());assertTrue("physical source release",source.releases>0);assertNull(coordinator.favorite());assertTrue("local finish emitted protocol cancel: ${channel.messages}",channel.messages.none{it is CancelAudioTurn})
    }
    @Test fun `finish during real Awaiting synchronously clears favorite vault and stays local only`()=runTest(dispatcher){
        val source=BlockingSource();val channel=RecordingChannel();val coordinator=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var handle:RecordingHandle?=null
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={handle=it}));assertTrue(source.first.await(2,TimeUnit.SECONDS));assertTrue(coordinator.stop());assertNotNull(coordinator.favorite())
        val vm=PracticeViewModel();vm.installPendingForTest(handle!!.turnId,AudioTurnKind.CONVERSATION,true);vm.installRecorderForTest(coordinator)
        vm.finishSession()
        assertEquals(PracticeScreenState.Finished,vm.state.value);assertEquals(RecordingState.IDLE,coordinator.currentState());assertNull(coordinator.favorite());assertTrue("local finish emitted protocol cancel: ${channel.messages}",channel.messages.none{it is CancelAudioTurn})
    }
    @Test fun `finish discards current recorder generation even when active handle is stale`()=runTest(dispatcher){
        val source=BlockingSource();val channel=RecordingChannel();val coordinator=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var handle:RecordingHandle?=null
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={handle=it}));assertTrue(source.first.await(2,TimeUnit.SECONDS))
        val vm=PracticeViewModel();vm.installPendingForTest(handle!!.turnId,AudioTurnKind.CONVERSATION,false);vm.installRecorderForTest(coordinator);vm.overrideActiveHandleForTest(RecordingHandle(handle!!.generation-1,"stale-turn"))
        vm.finishSession()
        assertEquals(PracticeScreenState.Finished,vm.state.value);assertEquals(RecordingState.IDLE,coordinator.currentState());assertTrue(source.releases>0);assertNull(coordinator.favorite());assertTrue(channel.messages.none{it is CancelAudioTurn})
    }
    @Test fun `finish fences AudioTurnStart suspended launch before microphone can start`()=runTest(dispatcher){
        val source=BlockingSource();val channel=RecordingChannel(blockStart=true);val coordinator=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default)
        val vm=PracticeViewModel();vm.installRecorderForTest(coordinator);vm.setScreenForProductTest(PracticeScreenState.ReadyToSpeak);vm.setAudioFocusPort(Focus())
        val launch=vm.startRecording(true,true,true,true);runCurrent();channel.startEntered.await()
        vm.finishSession()
        assertEquals(PracticeScreenState.Finished,vm.state.value);assertEquals(RecordingState.IDLE,coordinator.currentState());assertEquals(0,source.starts);assertNull(coordinator.favorite());assertTrue(channel.messages.none{it is CancelAudioTurn})
        channel.releaseStart.complete(Unit);runCurrent();launch.join()
        assertEquals(PracticeScreenState.Finished,vm.state.value);assertEquals(RecordingState.IDLE,coordinator.currentState());assertEquals(0,source.starts);assertTrue(channel.messages.none{it is AudioTurnCommit||it is CancelAudioTurn})
    }
    @Test fun `suspended old exact error cannot clobber replacement capturing turn`()=runTest(dispatcher){
        val oldSource=BlockingSource();val oldChannel=RecordingChannel(blockCancel=true);val oldCoordinator=RecordingTurnCoordinator(oldChannel,oldSource,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var oldHandle:RecordingHandle?=null
        assertTrue(oldCoordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={oldHandle=it}));assertTrue(oldSource.first.await(2,TimeUnit.SECONDS))
        val vm=PracticeViewModel();vm.installRecorderForTest(oldCoordinator);vm.installPendingForTest(oldHandle!!.turnId,AudioTurnKind.CONVERSATION,false)
        val oldCleanup=async{vm.injectForTest(DialogueError(code="UNKNOWN_FATAL",message="old",turnId=oldHandle!!.turnId))};runCurrent();oldChannel.cancelEntered.await()

        val newSource=BlockingSource();val newChannel=RecordingChannel();val newCoordinator=RecordingTurnCoordinator(newChannel,newSource,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var newHandle:RecordingHandle?=null
        assertTrue(newCoordinator.start(true,true,true,true,AudioTurnKind.SCRIPTED,"I enjoy visiting the park",ScriptedRetryContext("card"),onStarted={newHandle=it}));assertTrue(newSource.first.await(2,TimeUnit.SECONDS))
        vm.resetSessionForTest();vm.installPendingForTest(newHandle!!.turnId,AudioTurnKind.SCRIPTED,false,PracticeScreenState.Feedback("ABSTAINED"),"card","I enjoy visiting the park");vm.installRecorderForTest(newCoordinator)
        oldChannel.releaseCancel.complete(Unit);oldCleanup.await()

        assertEquals(newHandle!!.turnId,vm.pendingTurnIdForTest());assertEquals(PracticeScreenState.Recording,vm.state.value);assertEquals(HalfDuplexState.Capturing,vm.audioState.value);assertTrue(vm.retryBusy.value);assertEquals(RecordingState.CAPTURING,newCoordinator.currentState())
        newCoordinator.cancel()
    }

    @Test fun `manual stop suspended in commit cannot overwrite finished session`()=runTest(dispatcher){
        val source=BlockingSource();val channel=RecordingChannel(blockCommit=true,failCommitAfterRelease=true)
        val coordinator=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var handle:RecordingHandle?=null
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={handle=it}));assertTrue(source.first.await(2,TimeUnit.SECONDS))
        val vm=PracticeViewModel();vm.installPendingForTest(handle!!.turnId,AudioTurnKind.CONVERSATION,false);vm.installRecorderForTest(coordinator)
        val stop=vm.stopRecording();runCurrent();channel.commitEntered.await()
        vm.finishSession();val finished=vm.finishedSummary.value
        assertEquals(PracticeScreenState.Finished,vm.state.value);assertEquals(RecordingState.IDLE,coordinator.currentState());assertNull(coordinator.favorite());assertEquals(HalfDuplexState.Idle,vm.audioState.value)
        channel.releaseCommit.complete(Unit);stop.join();runCurrent()
        assertEquals(PracticeScreenState.Finished,vm.state.value);assertEquals(finished,vm.finishedSummary.value);assertEquals(RecordingState.IDLE,coordinator.currentState());assertNull(coordinator.favorite());assertEquals(HalfDuplexState.Idle,vm.audioState.value);assertFalse(vm.state.value is PracticeScreenState.Error)
    }

    @Test fun `old suspended manual stop cannot mutate replacement session`()=runTest(dispatcher){
        val oldSource=BlockingSource();val oldChannel=RecordingChannel(blockCommit=true,failCommitAfterRelease=true)
        val oldCoordinator=RecordingTurnCoordinator(oldChannel,oldSource,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var oldHandle:RecordingHandle?=null
        assertTrue(oldCoordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={oldHandle=it}));assertTrue(oldSource.first.await(2,TimeUnit.SECONDS))
        val vm=PracticeViewModel();vm.installPendingForTest(oldHandle!!.turnId,AudioTurnKind.CONVERSATION,false);vm.installRecorderForTest(oldCoordinator)
        val oldStop=vm.stopRecording();runCurrent();oldChannel.commitEntered.await();vm.finishSession()

        val newSource=BlockingSource();val newChannel=RecordingChannel();val newCoordinator=RecordingTurnCoordinator(newChannel,newSource,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default);var newHandle:RecordingHandle?=null
        assertTrue(newCoordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={newHandle=it}));assertTrue(newSource.first.await(2,TimeUnit.SECONDS))
        vm.resetSessionForTest();vm.installPendingForTest(newHandle!!.turnId,AudioTurnKind.CONVERSATION,false);vm.installRecorderForTest(newCoordinator)
        oldChannel.releaseCommit.complete(Unit);oldStop.join();runCurrent()

        assertEquals(newHandle!!.turnId,vm.pendingTurnIdForTest());assertEquals(PracticeScreenState.Recording,vm.state.value);assertEquals(HalfDuplexState.Capturing,vm.audioState.value);assertEquals(RecordingState.CAPTURING,newCoordinator.currentState());assertFalse(vm.state.value is PracticeScreenState.Error)
        newCoordinator.discardLocalNow()
    }

    private fun policy(card:String,limit:Int,used:Int)=ScriptedRetryPolicy(card,ScriptedRetryBudgetMode.NORMAL,limit,used,(limit-used).coerceAtLeast(0),if(used>0)used else null,used<limit)
    private fun result(turn:String,seq:Long,offer:Boolean=false)=TurnResult(envelope=PracticeEnvelopeV1(type="turn.result",sessionId="s",turnId=turn,seq=seq,occurredAtEpochMs=1),feedback=TurnFeedbackV1(assistantReplyEn="ok",suggestedPractice=if(offer)ScriptedPracticeV1("I enjoy visiting the park")else null,pronunciationEvidence=PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED),providerId="fake",costFen=1),scriptedRetryPolicy=if(offer)policy(turn,3,0)else null)
    private class FakeTts:LocalQaTtsPort{var done:(()->Unit)?=null;override fun speak(text:String,generation:Long,onDone:()->Unit)=LocalQaTtsResult.Started.also{done=onDone};override fun stop(){};override fun close(){}}
    private class Focus:AudioFocusPort{var id=0L;override fun request(owner:AudioFocusOwner)=AudioFocusLease(owner,++id);override fun abandon(lease:AudioFocusLease){};override fun abandonAll(){}}
    private class BlockingSource:AudioSource{val first=CountDownLatch(1);val release=CountDownLatch(1);@Volatile var releases=0;@Volatile var starts=0;private var n=0;override fun start(){starts++};override fun readFrame():ByteArray{if(n++==0){first.countDown();return ByteArray(3200)};release.await();throw CancellationException("released")};override fun stopAndRelease(){releases++;release.countDown()}}
    private class RecordingChannel(private val blockCancel:Boolean=false,private val blockStart:Boolean=false,private val blockCommit:Boolean=false,private val failCommitAfterRelease:Boolean=false):PracticeChannel{val messages=java.util.Collections.synchronizedList(mutableListOf<ClientDialogueMessage>());val frame=CountDownLatch(1);val startEntered=CompletableDeferred<Unit>();val releaseStart=CompletableDeferred<Unit>();val cancelEntered=CompletableDeferred<Unit>();val releaseCancel=CompletableDeferred<Unit>();val commitEntered=CompletableDeferred<Unit>();val releaseCommit=CompletableDeferred<Unit>();override suspend fun connect(endpoint:WebSocketEndpoint,accessToken:String,sessionId:String,lastAckedSequence:Long){};override suspend fun send(message:ClientDialogueMessage){messages+=message;if(message is AudioTurnStart){startEntered.complete(Unit);if(blockStart)releaseStart.await()};if(message is CancelAudioTurn){cancelEntered.complete(Unit);if(blockCancel)releaseCancel.await()};if(message is AudioTurnCommit){commitEntered.complete(Unit);if(blockCommit)releaseCommit.await();if(failCommitAfterRelease)error("commit failed")}};override suspend fun sendAudioFrame(bytes:ByteArray){frame.countDown()};override suspend fun receive():ServerDialogueMessage?=null;override suspend fun close(){}}
}
