package com.fireprogram.speakloop.ui.weekly

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fireprogram.speakloop.audio.*
import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.data.local.*
import com.fireprogram.speakloop.network.PracticeChannel
import com.fireprogram.speakloop.session.*
import com.fireprogram.speakloop.weekly.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.time.LocalDate
import java.time.temporal.WeekFields
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.*

sealed interface WeeklyScreenState {
 data object Home:WeeklyScreenState; data object Preparing:WeeklyScreenState
 data class Reading(val chunk:Int,val capturedFrames:Int,val text:String):WeeklyScreenState
 data class Free(val chunk:Int,val capturedFrames:Int,val prompt:String):WeeklyScreenState
 data object Finalizing:WeeklyScreenState; data class Valid(val evaluation:WeeklyAssessmentEvaluation):WeeklyScreenState
 data object Abstained:WeeklyScreenState; data class Invalid(val reason:String):WeeklyScreenState
}

/** A run is isolated: stale asynchronous work cannot release or mutate its successor. */
class WeeklyAssessmentViewModel(private val gateway:SessionGateway,private val repository:EncryptedHistoryRepository,private val coordinatorFactory:(CoroutineScope)->WeeklyCaptureCoordinator,private val nowMs:()->Long={android.os.SystemClock.elapsedRealtime()}):ViewModel(){
 private val mutableState=MutableStateFlow<WeeklyScreenState>(WeeklyScreenState.Home); val state:StateFlow<WeeklyScreenState> = mutableState.asStateFlow()
 /** Typed reads only: absent/corrupt/fake/non-valid assessments never enter the UI trend. */
 @OptIn(ExperimentalCoroutinesApi::class)
 val trend:StateFlow<List<WeeklyTrendPoint>> = repository.summaries().mapLatest { rows ->
  val reads=rows.mapNotNull { row -> (row as? HistoryRead.Available)?.value?.takeIf { it.kind==HistoryKind.WEEKLY }?.let { summary -> summary.id to ((summary.endedAtMs?:summary.startedAtMs) to repository.readWeeklySummary(summary.id)) } }
  WeeklyTrendBuilder.fromAvailable(reads)
 }.stateIn(viewModelScope,SharingStarted.WhileSubscribed(5_000),emptyList())
 private val identity=AtomicLong(0); private val active=AtomicReference<RunContext?>(null); private val cleanupScope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val pendingStart=AtomicReference<PendingStart?>(null)
 @Volatile private var focus:AudioFocusPort?=null
 private data class PendingAck(val context:WeeklyAssessmentContext,val deferred:CompletableDeferred<Boolean>)
 private class PendingStart(val token:Long,val port:AudioFocusPort,val lease:AudioFocusLease){private val released=AtomicBoolean(false);fun release(){if(released.compareAndSet(false,true))port.abandon(lease)}}
 private class RunContext(val token:Long,val focusPort:AudioFocusPort,val lease:AudioFocusLease,val ready:SessionStartResult.Ready,val localId:String,val prompt:WeeklyPrompt,val runId:String){
  val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default); val acks=ConcurrentHashMap<String,PendingAck>(); val final=CompletableDeferred<WeeklyAssessmentResult>(); val finalArmed=AtomicBoolean(false); val cleaned=AtomicBoolean(false)
  lateinit var coordinator:WeeklyCaptureCoordinator; @Volatile var receiver:Job?=null; @Volatile var capture:Job?=null
 }
 fun setAudioFocusPort(value:AudioFocusPort){focus=value}
 private fun current(c:RunContext)=identity.get()==c.token&&active.get()===c&&!c.cleaned.get()
 private fun display(c:RunContext,s:WeeklyScreenState){if(current(c))mutableState.value=s}
 fun begin(permission:Boolean,resumed:Boolean,windowFocused:Boolean)=viewModelScope.launch{
  if(mutableState.value !is WeeklyScreenState.Home&&mutableState.value !is WeeklyScreenState.Invalid&&mutableState.value !is WeeklyScreenState.Abstained&&mutableState.value !is WeeklyScreenState.Valid)return@launch
  if(!permission||!resumed||!windowFocused){mutableState.value=WeeklyScreenState.Invalid("需要前台麦克风权限");return@launch}
  val token=identity.incrementAndGet();val port=focus;val lease=port?.request(AudioFocusOwner.CAPTURE)
  if(lease==null){if(token==identity.get())mutableState.value=WeeklyScreenState.Invalid("无法取得音频焦点");return@launch};val pending=PendingStart(token,port,lease)
  if(!pendingStart.compareAndSet(null,pending)){pending.release();return@launch}
  var promoted=false
  try {
  if(token!=identity.get()){return@launch};mutableState.value=WeeklyScreenState.Preparing
  val started=gateway.start(true,SessionPurpose.WEEKLY)
  if(token!=identity.get()){if(started is SessionStartResult.Ready)cleanupDetached(started,null);return@launch}
  if(started !is SessionStartResult.Ready){mutableState.value=WeeklyScreenState.Invalid("周测会话未建立");return@launch}
  val localId=runCatching{repository.openWeeklySession()}.getOrNull()
  if(localId==null){cleanupDetached(started,null);if(token==identity.get())mutableState.value=WeeklyScreenState.Invalid("本地会话未建立");return@launch}
  if(token!=identity.get()){cleanupDetached(started,localId);return@launch}
  val prompt=WeeklyPromptCatalog.forWeek(LocalDate.now().get(WeekFields.ISO.weekOfWeekBasedYear()));val c=RunContext(token,port,lease,started,localId,prompt,"weekly-${UUID.randomUUID()}");val made=runCatching{coordinatorFactory(c.scope)}.getOrNull();if(made==null){cleanupDetached(started,localId);if(token==identity.get())mutableState.value=WeeklyScreenState.Invalid("采音组件未建立");return@launch};c.coordinator=made
  if(!pendingStart.compareAndSet(pending,null)){cleanup(c,"WEEKLY_INTERRUPTED",false);return@launch};promoted=true
  if(!active.compareAndSet(null,c)||token!=identity.get()){cleanup(c,"WEEKLY_INTERRUPTED",false);return@launch};c.receiver=c.scope.launch{receiverLoop(c)}
  runCatching{c.coordinator.start(started.channel,prompt,c.runId,{p->if(p.chunk<=5)display(c,WeeklyScreenState.Reading(p.chunk,p.capturedFrames,prompt.readingSlices[p.chunk-1]))else display(c,WeeklyScreenState.Free(p.chunk-5,p.capturedFrames,prompt.freeSpeechPromptEn))},{turn,context->CompletableDeferred<Boolean>().also{c.acks[turn]=PendingAck(context,it)}},{id->if(current(c)&&id==c.runId)c.finalArmed.set(true)},{outcome->c.capture=c.scope.launch{handleCaptureOutcome(c,outcome)}})}.onFailure{invalidate(c,"WEEKLY_CAPTURE_START_FAILED")}
  } finally { if(!promoted && pendingStart.compareAndSet(pending,null)) pending.release() }
 }
 private suspend fun receiverLoop(c:RunContext){try{while(current(c))when(val msg=c.ready.channel.receive()){
  is AudioTurnReady->{c.coordinator.acceptTurnReady(msg)}
  is WeeklyChunkAccepted->{val p=c.acks.remove(msg.turnId)?:throw IllegalStateException("WEEKLY_ACK_STALE");val reading=msg.context.segment==WeeklyAssessmentSegment.READING;val expected=if(reading)"weekly-reading-anchor" else c.prompt.id;val global=(if(reading)0 else 5)+msg.context.chunkIndex;p.deferred.complete(msg.context==p.context&&msg.context.promptId==expected&&msg.context.promptVersion==(if(reading)1 else c.prompt.version)&&msg.durationMs==12000L&&msg.cumulativeMs==(global+1)*12000L)}
  is WeeklyAssessmentResult->if(!c.finalArmed.get()||msg.runId!=c.runId||!c.final.complete(msg))throw IllegalStateException("WEEKLY_RESULT_STALE")
  else->throw IllegalStateException("WEEKLY_UNEXPECTED_MESSAGE")
 }}catch(_:Throwable){if(current(c))invalidate(c,"WEEKLY_CONNECTION_INVALID")}}
 private suspend fun handleCaptureOutcome(c:RunContext,outcome:WeeklyCaptureCoordinator.Outcome){if(!current(c))return;if(outcome is WeeklyCaptureCoordinator.Outcome.Invalid){invalidate(c,outcome.reason);return};display(c,WeeklyScreenState.Finalizing);val result=withTimeoutOrNull(5000){c.final.await()}?:run{invalidate(c,"WEEKLY_RESULT_TIMEOUT");return};if(!current(c)||!c.finalArmed.get()||result.runId!=c.runId){if(current(c))invalidate(c,"WEEKLY_RESULT_INVALID");return};val e=result.evaluation;if(e.status==WeeklyAssessmentStatus.ABSTAINED){display(c,WeeklyScreenState.Abstained);cleanup(c,null,true);return};if(!WeeklyEvaluationValidator.valid(e)||e.fingerprint?.providerId!=c.ready.session.providerId||e.fingerprint?.providerId=="fake"){invalidate(c,"WEEKLY_RESULT_INVALID");return};val saved=runCatching{repository.persistWeeklySummary(c.localId,WeeklySummaryV1(runId=result.runId,freePromptId=c.prompt.id,freePromptVersion=c.prompt.version,evaluation=e))}.getOrDefault(false);if(!current(c))return;display(c,if(saved)WeeklyScreenState.Valid(e)else WeeklyScreenState.Invalid("本地保存失败，未写入趋势"));cleanup(c,null,true)}
 fun emergencyStopNow(){val p=pendingStart.getAndSet(null);identity.incrementAndGet();p?.release();val c=active.getAndSet(null);if(c!=null)cleanup(c,"WEEKLY_INTERRUPTED",true) else if(p!=null)mutableState.value=WeeklyScreenState.Invalid("WEEKLY_INTERRUPTED")}
 private fun invalidate(c:RunContext,reason:String){if(current(c)){active.compareAndSet(c,null);identity.incrementAndGet();cleanup(c,reason,true)}}
 /** Stop/zeroization precedes all potentially blocking teardown. */
 private fun cleanup(c:RunContext,reason:String?,finalize:Boolean){if(!c.cleaned.compareAndSet(false,true))return;active.compareAndSet(c,null);c.coordinator.emergencyStop();c.acks.values.forEach{it.deferred.complete(false)};c.acks.clear();c.receiver?.cancel();c.capture?.cancel();c.focusPort.abandon(c.lease);/* Only the immediately-invalidated identity may paint an error; a successor owns its UI. */if(reason!=null&&active.get()==null&&identity.get()==c.token+1)mutableState.value=WeeklyScreenState.Invalid(reason);c.scope.cancel();cleanupScope.launch{runCatching{withTimeout(3000){c.ready.channel.close()}};runCatching{withTimeout(3000){gateway.close(c.ready.session)}};if(finalize)runCatching{withTimeout(3000){repository.finalizeSession(c.localId)}}}}
 private fun cleanupDetached(r:SessionStartResult.Ready,id:String?){cleanupScope.launch{runCatching{withTimeout(3000){r.channel.close()}};runCatching{withTimeout(3000){gateway.close(r.session)}};if(id!=null)runCatching{withTimeout(3000){repository.finalizeSession(id)}}}}
 override fun onCleared(){val p=pendingStart.getAndSet(null);identity.incrementAndGet();p?.release();val c=active.getAndSet(null);if(c!=null)cleanup(c,"WEEKLY_INTERRUPTED",true)/* process cleanup scope intentionally survives bounded teardown */}
}
