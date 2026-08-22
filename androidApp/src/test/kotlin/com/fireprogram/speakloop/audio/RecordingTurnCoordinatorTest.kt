package com.fireprogram.speakloop.audio

import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.network.PracticeChannel
import com.fireprogram.speakloop.network.WebSocketEndpoint
import kotlinx.coroutines.*
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class RecordingTurnCoordinatorTest {
    @Test fun `exactly 120 sent frames auto commits once with matching duration and hash`() = runTest {
        val source = FiniteSource(120); val channel = FakeChannel()
        val coordinator = coordinator(channel, source)
        assertTrue(coordinator.start(true, true, true, true, AudioTurnKind.CONVERSATION))
        withTimeout(1_000) { channel.commitSent.await() }
        val commits = channel.messages.filterIsInstance<AudioTurnCommit>()
        assertEquals(1, commits.size); assertEquals(12_000L, commits.single().durationMs)
        assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(ByteArray(3200 * 120)).joinToString("") { "%02x".format(it) }, commits.single().sha256)
        assertTrue(channel.messages.none { it is CancelAudioTurn }); assertEquals(RecordingState.AWAITING_RESULT, coordinator.currentState())
        val terminal=coordinator.terminals.first() as RecordingTerminal.Awaiting
        assertFalse(terminal.manual); assertEquals(commits.single().turnId,terminal.turnId);assertEquals(12_000L,terminal.durationMs)
    }
    @Test fun `start sends metadata before capture and failed send never starts source`() = runTest {
        val source = FakeSource(); val channel = FakeChannel(failStart = true)
        val coordinator = coordinator(channel, source)
        assertFalse(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION)); assertEquals(0,source.starts)
    }
    @Test fun `scripted start sends the frozen reference and exact card context`() = runTest {
        val channel=FakeChannel(blockFrame=true); val coordinator=coordinator(channel,FakeSource())
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.SCRIPTED,"I enjoy visiting the park",ScriptedRetryContext("card-7")))
        val start=channel.messages.filterIsInstance<AudioTurnStart>().single()
        assertEquals("I enjoy visiting the park",start.referenceText); assertEquals("card-7",start.scriptedRetry?.cardId)
        coordinator.emergencyStopNow(); testScheduler.runCurrent(); channel.releaseFrame.complete(Unit)
    }
    @Test fun `zero frame capture cancels and returns idle without a commit`() = runTest {
        val source=FiniteSource(0); val channel=FakeChannel(); val coordinator=coordinator(channel,source)
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION))
        withTimeout(1_000) { channel.cancelSent.await() }
        assertEquals(RecordingState.IDLE,coordinator.currentState())
        assertTrue(channel.messages.none { it is AudioTurnCommit })
        assertTrue(coordinator.terminals.first() is RecordingTerminal.Aborted)
    }
    @Test fun `started handle is synchronously published before immediate terminal`() = runTest {
        val channel=FakeChannel(); val coordinator=coordinator(channel,FiniteSource(0)); var handle:RecordingHandle?=null
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={ handle=it }))
        val terminal=coordinator.terminals.first() as RecordingTerminal.Aborted
        assertNotNull(handle); assertEquals(handle!!.generation,terminal.generation); assertEquals(handle!!.turnId,terminal.turnId)
    }
    @Test fun `permission gate and double stop are idempotent`() = runTest {
        val source = FakeSource(); val channel = FakeChannel(blockFrame = true); val coordinator = coordinator(channel, source)
        assertFalse(coordinator.start(false,true,true,true,AudioTurnKind.CONVERSATION)); assertEquals(0,source.starts)
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION)); withTimeout(1_000) { channel.frameEntered.await() }
        val firstStop = async { coordinator.stop(false) }; testScheduler.runCurrent(); channel.releaseFrame.complete(Unit); firstStop.await(); coordinator.stop(false)
        withTimeout(1_000) { channel.cancelSent.await() }
        assertEquals(RecordingState.IDLE, coordinator.currentState())
        assertTrue(channel.messages.any { it is CancelAudioTurn })
    }
    @Test fun `manual double stop sends exactly one commit`() = runTest {
        val source=FakeSource();val channel=FakeChannel(blockFrame=true);val coordinator=coordinator(channel,source)
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION));channel.frameEntered.await()
        val first=async{coordinator.stop()};val second=async{coordinator.stop()};testScheduler.runCurrent();channel.releaseFrame.complete(Unit)
        assertTrue(first.await());assertFalse(second.await());channel.commitSent.await();assertEquals(1,channel.messages.filterIsInstance<AudioTurnCommit>().size)
    }
    @Test fun `emergency during blocked start never starts mic and sends one cancel`() = runTest {
        val source = FakeSource(); val channel = FakeChannel(blockStart = true); val coordinator = coordinator(channel, source)
        val start = async { coordinator.start(true, true, true, true, AudioTurnKind.CONVERSATION) }
        withTimeout(1_000) { channel.startEntered.await() }
        coordinator.emergencyStopNow(); coordinator.emergencyStopNow(); testScheduler.runCurrent(); channel.releaseStart.complete(Unit); testScheduler.runCurrent()
        assertFalse(withTimeout(1_000) { start.await() }); withTimeout(1_000) { channel.cancelSent.await() }
        assertEquals(0, source.starts); assertEquals(1, channel.messages.filterIsInstance<CancelAudioTurn>().size)
    }
    @Test fun `exact ready is required before the microphone can start`() = runTest {
        val source=FakeSource(); val channel=FakeChannel(blockFrame=true)
        val coordinator=coordinator(channel,source,requireTurnReady=true)
        val starting=async { coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION) }
        testScheduler.runCurrent()
        val request=channel.messages.filterIsInstance<AudioTurnStart>().single()
        assertEquals(0,source.starts)
        assertFalse(coordinator.acceptTurnReady(AudioTurnReady(turnId=request.turnId,captureGeneration=request.captureGeneration+1,captureDeadlineEpochMs=1)))
        testScheduler.runCurrent(); assertEquals(0,source.starts)
        assertTrue(coordinator.acceptTurnReady(AudioTurnReady(turnId=request.turnId,captureGeneration=request.captureGeneration,captureDeadlineEpochMs=1)))
        assertTrue(starting.await()); assertEquals(1,source.starts)
        coordinator.emergencyStopNow(); testScheduler.runCurrent(); channel.releaseFrame.complete(Unit)
    }
    @Test fun `ready timeout cancels without ever starting the microphone`() = runTest {
        val source=FakeSource(); val channel=FakeChannel()
        val coordinator=coordinator(channel,source,requireTurnReady=true)
        val starting=async { coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION) }
        testScheduler.runCurrent(); assertEquals(0,source.starts)
        testScheduler.advanceTimeBy(1_999); testScheduler.runCurrent(); assertFalse(starting.isCompleted)
        testScheduler.advanceTimeBy(1); testScheduler.runCurrent()
        assertFalse(starting.await()); assertEquals(0,source.starts)
        assertEquals(1,channel.messages.filterIsInstance<CancelAudioTurn>().size)
    }
    @Test fun `emergency during blocked frame cancels the turn without commit`() = runTest {
        val source = FakeSource(); val channel = FakeChannel(blockFrame = true); val coordinator = coordinator(channel, source)
        assertTrue(coordinator.start(true, true, true, true, AudioTurnKind.CONVERSATION))
        withTimeout(1_000) { channel.frameEntered.await() }

        coordinator.emergencyStopNow()
        testScheduler.runCurrent()

        withTimeout(1_000) { channel.cancelSent.await() }
        assertEquals(1, source.releases)
        assertEquals(1, channel.messages.filterIsInstance<CancelAudioTurn>().size)
        assertTrue(channel.messages.none { it is AudioTurnCommit })
        assertEquals(RecordingState.IDLE, coordinator.currentState())
    }
    @Test fun `late wrong result cannot clear awaiting turn`() = runTest {
        val channel = FakeChannel(blockFrame = true); val coordinator = coordinator(channel, FakeSource())
        assertTrue(coordinator.start(true, true, true, true, AudioTurnKind.CONVERSATION)); withTimeout(1_000) { channel.frameEntered.await() }
        val stop = async { coordinator.stop() }; testScheduler.runCurrent(); channel.releaseFrame.complete(Unit); assertTrue(stop.await()); withTimeout(1_000) { channel.commitSent.await() }
        coordinator.onResultCompleted(null); coordinator.onResultCompleted("old")
        assertEquals(RecordingState.AWAITING_RESULT, coordinator.currentState())
        coordinator.onResultCompleted(requireNotNull(channel.commitTurnId)); assertEquals(RecordingState.FEEDBACK_RETAINED, coordinator.currentState())
    }
    @Test fun `lifecycle discard clears committed awaiting vault and returns idle immediately`() = runTest {
        val channel=FakeChannel(blockFrame=true); val coordinator=coordinator(channel,FakeSource())
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION)); channel.frameEntered.await()
        val stop=async{coordinator.stop()}; testScheduler.runCurrent(); channel.releaseFrame.complete(Unit); assertTrue(stop.await())
        assertNotNull(coordinator.favorite()); assertNotNull(coordinator.discardAwaitingNow()); assertNull(coordinator.favorite()); assertEquals(RecordingState.IDLE,coordinator.currentState())
    }
    @Test fun `commit and lifecycle discard barrier ends idle with one terminal`() = runTest {
        val channel=FakeChannel(blockFrame=true,blockCommit=true); val coordinator=coordinator(channel,FakeSource())
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION)); channel.frameEntered.await()
        val stop=async{coordinator.stop()}; testScheduler.runCurrent(); channel.releaseFrame.complete(Unit); channel.commitEntered.await()
        val discard=coordinator.discardAwaitingNow(); assertNotNull(discard); assertEquals(RecordingState.IDLE,coordinator.currentState())
        channel.releaseCommit.complete(Unit); stop.await(); assertEquals(RecordingState.IDLE,coordinator.currentState()); assertEquals(discard,coordinator.latestOutcome())
    }
    @Test fun `cancel claim before blocked frame append reports zero frames`() = runTest {
        val channel=FakeChannel(blockFrame=true);val coordinator=coordinator(channel,FakeSource())
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION));channel.frameEntered.await()
        coordinator.cancel()
        val terminal=coordinator.terminals.first() as RecordingTerminal.Aborted
        assertTrue(terminal.zeroFrames);assertEquals(RecordingState.IDLE,coordinator.currentState())
    }
    @Test fun `completed append before cancel claim reports nonzero frames`() = runTest {
        val channel=AppendThenBlockChannel();val coordinator=coordinator(channel,FakeSource())
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION));channel.secondFrameEntered.await()
        coordinator.cancel()
        val terminal=coordinator.terminals.first() as RecordingTerminal.Aborted
        assertFalse(terminal.zeroFrames);assertEquals(RecordingState.IDLE,coordinator.currentState())
    }
    @Test fun `frame timeout is anchored before blocking read and wipes caller vault and wire state`() = runTest {
        val clock=MutableClock()
        val source=AdvancingSource(clock,100)
        val channel=FakeChannel(blockFrame=true)
        val coordinator=RecordingTurnCoordinator(channel,source,this,clock,captureDispatcher=UnconfinedTestDispatcher(testScheduler))
        assertTrue(coordinator.start(true,true,true,true,AudioTurnKind.CONVERSATION))
        channel.frameEntered.await()
        // The read already consumed 100ms. A fresh 20s timeout here would be a
        // privacy extension; the deadline is 19,900ms from the start of send.
        testScheduler.advanceTimeBy(19_899); testScheduler.runCurrent()
        assertTrue(channel.messages.none { it is CancelAudioTurn })
        testScheduler.advanceTimeBy(1); testScheduler.runCurrent()
        channel.cancelSent.await()
        assertEquals(RecordingState.IDLE,coordinator.currentState())
        assertTrue(channel.messages.none { it is AudioTurnCommit })
        assertTrue(source.lastFrame.all { it==0.toByte() })
    }
    private fun TestScope.coordinator(channel: PracticeChannel, source: AudioSource, requireTurnReady:Boolean=false) = RecordingTurnCoordinator(channel, source, this, object:Clock { override fun nowMs()=0L }, captureDispatcher = UnconfinedTestDispatcher(testScheduler), requireTurnReady=requireTurnReady)
    private class FakeSource: AudioSource { var starts=0; var releases=0; override fun start(){starts++}; override fun readFrame()=ByteArray(3200); override fun stopAndRelease(){ releases++ } }
    private class MutableClock(var value:Long=0):Clock { override fun nowMs():Long=value }
    private class AdvancingSource(private val clock:MutableClock,private val advance:Long):AudioSource {
        lateinit var lastFrame:ByteArray
        override fun start()=Unit
        override fun readFrame():ByteArray = ByteArray(3200){9}.also { lastFrame=it;clock.value+=advance }
        override fun stopAndRelease()=Unit
    }
    private class FiniteSource(private var remaining: Int): AudioSource { override fun start() = Unit; override fun readFrame() = if (remaining-- > 0) ByteArray(3200) else throw IllegalStateException("done"); override fun stopAndRelease() = Unit }
    private class FakeChannel(private val failStart:Boolean=false, private val blockStart:Boolean=false, private val blockFrame:Boolean=false,private val blockCommit:Boolean=false): PracticeChannel {
        val messages=mutableListOf<ClientDialogueMessage>(); val startEntered=CompletableDeferred<Unit>(); val releaseStart=CompletableDeferred<Unit>(); val frameEntered=CompletableDeferred<Unit>(); val releaseFrame=CompletableDeferred<Unit>(); val commitEntered=CompletableDeferred<Unit>(); val releaseCommit=CompletableDeferred<Unit>(); val commitSent=CompletableDeferred<Unit>(); val cancelSent=CompletableDeferred<Unit>(); var commitTurnId:String?=null
        override suspend fun connect(endpoint:WebSocketEndpoint,accessToken:String,sessionId:String,lastAckedSequence:Long)=Unit
        override suspend fun send(message:ClientDialogueMessage){ if(message is AudioTurnStart) { startEntered.complete(Unit); if(failStart) error("down"); if(blockStart) releaseStart.await() }; if(message is AudioTurnCommit){commitEntered.complete(Unit);if(blockCommit)releaseCommit.await()}; messages+=message; if(message is AudioTurnCommit) { commitTurnId=message.turnId; commitSent.complete(Unit) }; if(message is CancelAudioTurn) cancelSent.complete(Unit) }
        override suspend fun sendAudioFrame(frame:ByteArray){ frameEntered.complete(Unit); if(blockFrame) releaseFrame.await() }
        override suspend fun receive():ServerDialogueMessage?=null; override suspend fun close()=Unit
    }
    private class AppendThenBlockChannel:PracticeChannel {
        val secondFrameEntered=CompletableDeferred<Unit>();private var frames=0
        override suspend fun connect(endpoint:WebSocketEndpoint,accessToken:String,sessionId:String,lastAckedSequence:Long)=Unit
        override suspend fun send(message:ClientDialogueMessage)=Unit
        override suspend fun sendAudioFrame(frame:ByteArray){frames++;if(frames==2){secondFrameEntered.complete(Unit);awaitCancellation()}}
        override suspend fun receive():ServerDialogueMessage?=null;override suspend fun close()=Unit
    }
}
