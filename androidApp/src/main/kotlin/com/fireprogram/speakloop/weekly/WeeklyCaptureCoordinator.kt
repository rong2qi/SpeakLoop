package com.fireprogram.speakloop.weekly

import com.fireprogram.speakloop.audio.AudioSource
import com.fireprogram.speakloop.audio.TurnReadyRegistry
import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.network.PracticeChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlin.coroutines.CoroutineContext
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A run has exactly one physical microphone lifetime and never reads the websocket. */
@OptIn(ExperimentalCoroutinesApi::class)
class WeeklyCaptureCoordinator(private val source:AudioSource, private val nowMs:()->Long, private val scope:CoroutineScope, private val watchdogDelayMs:Long=100, private val workerContext:CoroutineContext=Dispatchers.Default, private val requireTurnReady:Boolean=false) {
 data class Progress(val capturedFrames:Int,val chunk:Int)
 sealed interface Outcome { data object Completed:Outcome; data class Invalid(val reason:String):Outcome }
 private class ManagedFrame(val bytes:ByteArray,val capturedAt:Long){private val cleared=AtomicBoolean(false);@Volatile var expiry:Job?=null;fun zeroize(){if(cleared.compareAndSet(false,true)){expiry?.cancel();bytes.fill(0)}}}
 private enum class Lifecycle { INIT, RUNNING, STOPPED }
 private val physicalGate=Any();private val registryGate=Any();private val lifecycleGate=Any();private val lifecycle=AtomicReference(Lifecycle.INIT);private val stopRequested=AtomicBoolean(false);private val released=AtomicBoolean(false);private val started=AtomicBoolean(false)
 private val frames=LinkedHashSet<ManagedFrame>();private val pendingReadAt=AtomicLong(NO_READ)
 private val readyRegistry=TurnReadyRegistry()
 @Volatile private var job:Job?=null;@Volatile private var queue:Channel<ManagedFrame>?=null
 fun start(channel:PracticeChannel,prompt:WeeklyPrompt,runId:String,onProgress:(Progress)->Unit,registerAck:(String,WeeklyAssessmentContext)->CompletableDeferred<Boolean>,registerFinal:(String)->Unit,onOutcome:(Outcome)->Unit){
  check(job==null)
  val q:Channel<ManagedFrame>
  synchronized(lifecycleGate) {
   if(lifecycle.get()!=Lifecycle.INIT){ onOutcome(Outcome.Invalid("WEEKLY_INTERRUPTED")); return }
   stopRequested.set(false);released.set(false);started.set(false);pendingReadAt.set(NO_READ);q=Channel(MAX_RAW_FRAMES);queue=q
   if(!lifecycle.compareAndSet(Lifecycle.INIT,Lifecycle.RUNNING)){ q.close(); queue=null; onOutcome(Outcome.Invalid("WEEKLY_INTERRUPTED")); return }
  }
  job=scope.launch(workerContext){
   val invalid=CompletableDeferred<String?>();fun invalidate(reason:String){if(invalid.complete(reason)){stopRequested.set(true);zeroAll();releaseSource()}}
   val captureGate=CompletableDeferred<Unit>()
   val producer=launch{try{captureGate.await();if(!startSource()){invalidate("PCM_INTERRUPTED");return@launch};repeat(TOTAL_FRAMES){index->if(stopRequested.get())return@launch;val at=nowMs();pendingReadAt.set(at);val readExpiry=launch{delay(RAW_TTL_MS);invalidate("PCM_TTL_EXPIRED")};val frameBytes=try{source.readFrame()}finally{pendingReadAt.compareAndSet(at,NO_READ);readExpiry.cancel()};if(stopRequested.get()||invalid.isCompleted||nowMs()-at>=RAW_TTL_MS){frameBytes.fill(0);if(nowMs()-at>=RAW_TTL_MS)invalidate("PCM_TTL_EXPIRED");return@launch};if(frameBytes.size!=FRAME_BYTES){frameBytes.fill(0);invalidate("PCM_FRAME_INVALID");return@launch};val frame=ManagedFrame(frameBytes,at);frame.expiry=launch{delay((RAW_TTL_MS-(nowMs()-at)).coerceAtLeast(0));if(registerExpiry(frame))invalidate("PCM_TTL_EXPIRED")};if(!register(frame)){frame.zeroize();invalidate("PCM_QUEUE_FULL");return@launch};if(!q.trySend(frame).isSuccess){unregister(frame);frame.zeroize();invalidate("PCM_QUEUE_FULL");return@launch};onProgress(Progress(index+1,index/FRAMES_PER_CHUNK+1));yield()}}catch(_:Throwable){if(!invalid.isCompleted)invalidate("PCM_CAPTURE_FAILED")}finally{pendingReadAt.set(NO_READ);q.close()}}
   var outcome:Outcome=Outcome.Invalid("WEEKLY_INCOMPLETE")
   try{for(globalChunk in 0 until CHUNKS){if(invalid.reasonOrNull()!=null)break;val reading=globalChunk<READING_CHUNKS;val context=if(reading)WeeklyAssessmentContext("weekly-reading-anchor",1,WeeklyAssessmentSegment.READING,0,globalChunk)else WeeklyAssessmentContext(prompt.id,prompt.version,WeeklyAssessmentSegment.FREE_SPEECH,1,globalChunk-READING_CHUNKS);val turnId="${runId.take(55)}-$globalChunk";val generation=globalChunk+1L;val held=ArrayList<ManagedFrame>(FRAMES_PER_CHUNK);val ready=if(requireTurnReady)readyRegistry.register(turnId,generation)else null;channel.send(AudioTurnStart(turnId=turnId,captureGeneration=generation,kind=if(reading)AudioTurnKind.WEEKLY_READING else AudioTurnKind.WEEKLY_FREE_SPEECH,referenceText=if(reading)prompt.readingSlices[globalChunk]else null,weekly=context));if(ready!=null&&withTimeoutOrNull(READY_TIMEOUT_MS){ready.await()}==null){readyRegistry.cancel(turnId,generation);invalidate("WEEKLY_READY_TIMEOUT");break};if(globalChunk==0)captureGate.complete(Unit);val ack=registerAck(turnId,context);val digest=MessageDigest.getInstance("SHA-256");while(held.size<FRAMES_PER_CHUNK&&!invalid.isCompleted){val frame=q.receiveCatching().getOrNull()?:break;if(nowMs()-frame.capturedAt>=RAW_TTL_MS){invalidate("PCM_TTL_EXPIRED");break};held+=frame;digest.update(frame.bytes);channel.sendAudioFrame(frame.bytes)};if(invalid.isCompleted||held.size!=FRAMES_PER_CHUNK)break;channel.send(AudioTurnCommit(turnId=turnId,sha256=digest.digest().joinToString(""){"%02x".format(it)},durationMs=CHUNK_MS));if(withTimeoutOrNull(ACK_TIMEOUT_MS){ack.await()}!=true){invalidate("WEEKLY_ACK_INVALID");break};held.forEach{unregister(it);it.zeroize()}}
    outcome=invalid.reasonOrNull()?.let{Outcome.Invalid(it)}?:if(stopRequested.get())Outcome.Invalid("WEEKLY_INTERRUPTED")else{registerFinal(runId);channel.send(CompleteWeeklyAssessment(runId=runId));Outcome.Completed}
   }catch(_:Throwable){outcome=Outcome.Invalid(invalid.reasonOrNull()?:"WEEKLY_TRANSPORT_FAILED")}
   finally{stopRequested.set(true);lifecycle.set(Lifecycle.STOPPED);readyRegistry.cancelAll();producer.cancel();zeroAll();drain(q);releaseSource();queue=null;job=null;onOutcome(outcome)}
  }
 }
 fun acceptTurnReady(message:AudioTurnReady):Boolean=readyRegistry.complete(message)
 /** Returns only after a concurrently starting microphone has been stopped and raw memory cleared. */
 fun emergencyStop(){ readyRegistry.cancelAll(); synchronized(lifecycleGate){lifecycle.set(Lifecycle.STOPPED);stopRequested.set(true)};job?.cancel();zeroAll();queue?.let(::drain);releaseSource() }
 private fun startSource():Boolean=synchronized(physicalGate){if(stopRequested.get()||lifecycle.get()!=Lifecycle.RUNNING)false else try{source.start();started.set(true);if(stopRequested.get()||lifecycle.get()!=Lifecycle.RUNNING){releaseSourceLocked();false}else true}catch(_:Throwable){false}}
 private fun releaseSource(){synchronized(physicalGate){releaseSourceLocked()}}
 private fun releaseSourceLocked(){if(started.get()&&released.compareAndSet(false,true))try{source.stopAndRelease()}catch(_:Throwable){}}
 private fun register(frame:ManagedFrame):Boolean=synchronized(registryGate){if(lifecycle.get()!=Lifecycle.RUNNING||stopRequested.get()||frames.size>=MAX_RAW_FRAMES)false else frames.add(frame)}
 private fun unregister(frame:ManagedFrame){synchronized(registryGate){frames.remove(frame)}}
 private fun registerExpiry(frame:ManagedFrame):Boolean=synchronized(registryGate){if(!frames.remove(frame))false else { frame.zeroize();true }}
 private fun zeroAll(){val copy=synchronized(registryGate){frames.toList().also{frames.clear()}};copy.forEach{it.zeroize()}}
 private fun drain(q:Channel<ManagedFrame>){while(true)q.tryReceive().getOrNull()?.let{unregister(it);it.zeroize()}?:break}
 private fun CompletableDeferred<String?>.reasonOrNull()=if(isCompleted)runCatching{getCompleted()}.getOrNull()else null
 companion object{const val FRAME_BYTES=3200;const val FRAMES_PER_CHUNK=120;const val READING_CHUNKS=5;const val CHUNKS=15;const val TOTAL_FRAMES=1800;const val MAX_RAW_FRAMES=200;const val CHUNK_MS=12_000L;const val RAW_TTL_MS=20_000L;const val ACK_TIMEOUT_MS=5_000L;const val READY_TIMEOUT_MS=2_000L;private const val NO_READ=Long.MIN_VALUE}
}
