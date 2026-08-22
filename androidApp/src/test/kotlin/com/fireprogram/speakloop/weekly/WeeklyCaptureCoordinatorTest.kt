package com.fireprogram.speakloop.weekly

import com.fireprogram.speakloop.audio.AudioSource
import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.network.PracticeChannel
import com.fireprogram.speakloop.network.WebSocketEndpoint
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch

class WeeklyCaptureCoordinatorTest {
 @Test fun `emergency before start never arms microphone`()= runTest {
  val source=FakeSource(); val done=CompletableDeferred<WeeklyCaptureCoordinator.Outcome>()
  val coordinator=WeeklyCaptureCoordinator(source,{0},this,workerContext=coroutineContext)
  coordinator.emergencyStop()
  coordinator.start(FakeChannel(),WeeklyPromptCatalog.forWeek(1),"run",{}, {_,_->CompletableDeferred<Boolean>()},{},{done.complete(it)})
  assertEquals(WeeklyCaptureCoordinator.Outcome.Invalid("WEEKLY_INTERRUPTED"),done.await())
  assertEquals(0,source.starts)
 }
 @Test fun `happy path captures exact weekly contract once`()= runTest {
  val source=FakeSource(); val channel=FakeChannel(); val done=CompletableDeferred<WeeklyCaptureCoordinator.Outcome>()
  WeeklyCaptureCoordinator(source,{0},this,workerContext=coroutineContext).start(channel,WeeklyPromptCatalog.forWeek(1),runId="run",onProgress={},registerAck={_,_->CompletableDeferred<Boolean>().also{it.complete(true)}},registerFinal={},onOutcome={done.complete(it)})
  assertEquals(WeeklyCaptureCoordinator.Outcome.Completed,done.await()); assertEquals(1,source.starts); assertEquals(1,source.stops); assertEquals(1800,source.reads)
  assertEquals(15,channel.messages.filterIsInstance<AudioTurnStart>().size); assertEquals(15,channel.messages.filterIsInstance<AudioTurnCommit>().size); assertEquals(1,channel.messages.filterIsInstance<CompleteWeeklyAssessment>().size)
 assertEquals(5,channel.messages.filterIsInstance<AudioTurnStart>().count{it.kind==AudioTurnKind.WEEKLY_READING}); assertEquals(10,channel.messages.filterIsInstance<AudioTurnStart>().count{it.kind==AudioTurnKind.WEEKLY_FREE_SPEECH})
 channel.messages.filterIsInstance<AudioTurnStart>().forEachIndexed { index, turn -> val c=turn.weekly!!; if(index<5){assertEquals("weekly-reading-anchor",c.promptId);assertEquals(0,c.segmentIndex);assertEquals(index,c.chunkIndex);assertEquals(WeeklyPromptCatalog.fixedReading[index],turn.referenceText)}else{assertEquals("weekly-free-habit-b",c.promptId);assertEquals(1,c.segmentIndex);assertEquals(index-5,c.chunkIndex);assertNull(turn.referenceText)} }
 }
 @Test fun `first exact ready is required before weekly microphone starts`()= runBlocking {
  val source=BlockingSource();val channel=ReadyChannel();val done=CompletableDeferred<WeeklyCaptureCoordinator.Outcome>()
  val coordinator=WeeklyCaptureCoordinator(source,{0},this,workerContext=Dispatchers.Default,requireTurnReady=true)
  coordinator.start(channel,WeeklyPromptCatalog.forWeek(1),"run",{}, {_,_->CompletableDeferred<Boolean>()},{},{done.complete(it)})
  val start=withTimeout(1_000){channel.startSent.await()}
  assertEquals(0,source.starts)
  assertFalse(coordinator.acceptTurnReady(AudioTurnReady(turnId=start.turnId,captureGeneration=start.captureGeneration+1,captureDeadlineEpochMs=1)))
  assertEquals(0,source.starts)
  assertTrue(coordinator.acceptTurnReady(AudioTurnReady(turnId=start.turnId,captureGeneration=start.captureGeneration,captureDeadlineEpochMs=1)))
  withTimeout(1_000){source.started.await()};assertEquals(1,source.starts)
  coordinator.emergencyStop();source.releaseRead.countDown()
  withTimeout(1_000){done.await()};assertEquals(1,source.stops)
 }
 private class FakeSource:AudioSource { var starts=0;var stops=0;var reads=0; override fun start(){starts++};override fun readFrame():ByteArray { reads++; return ByteArray(3200){reads.toByte()} };override fun stopAndRelease(){stops++} }
 private class BlockingSource:AudioSource { var starts=0;var stops=0;val started=CompletableDeferred<Unit>();val releaseRead=CountDownLatch(1);override fun start(){starts++;started.complete(Unit)};override fun readFrame():ByteArray{releaseRead.await();return ByteArray(3200)};override fun stopAndRelease(){stops++;releaseRead.countDown()} }
 private class FakeChannel:PracticeChannel { val messages=mutableListOf<ClientDialogueMessage>(); override suspend fun connect(endpoint:WebSocketEndpoint,accessToken:String,sessionId:String,lastAckedSequence:Long)=Unit;override suspend fun send(message:ClientDialogueMessage){messages+=message};override suspend fun sendAudioFrame(frame:ByteArray)=Unit;override suspend fun receive():ServerDialogueMessage?=null;override suspend fun close()=Unit }
 private class ReadyChannel:PracticeChannel { val startSent=CompletableDeferred<AudioTurnStart>();override suspend fun connect(endpoint:WebSocketEndpoint,accessToken:String,sessionId:String,lastAckedSequence:Long)=Unit;override suspend fun send(message:ClientDialogueMessage){if(message is AudioTurnStart)startSent.complete(message)};override suspend fun sendAudioFrame(frame:ByteArray)=Unit;override suspend fun receive():ServerDialogueMessage?=null;override suspend fun close()=Unit }
}
