package com.fireprogram.speakloop.ui.practice

import android.os.SystemClock
import com.fireprogram.speakloop.BuildConfig
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.fireprogram.speakloop.audio.EncryptedFavoriteAudioStore
import com.fireprogram.speakloop.audio.AndroidAudioTrackSink
import com.fireprogram.speakloop.audio.PcmPlayer
import com.fireprogram.speakloop.audio.HalfDuplexAudioCoordinator
import com.fireprogram.speakloop.audio.HalfDuplexState
import com.fireprogram.speakloop.audio.AssistantAudioAssembler
import com.fireprogram.speakloop.audio.AudioFocusPort
import com.fireprogram.speakloop.audio.AudioFocusOwner
import com.fireprogram.speakloop.audio.AudioFocusLease
import com.fireprogram.speakloop.audio.LocalQaTtsPort
import com.fireprogram.speakloop.audio.LocalQaTtsResult
import com.fireprogram.speakloop.audio.RecordingState
import com.fireprogram.speakloop.audio.RecordingTerminal
import com.fireprogram.speakloop.audio.RecordingHandle
import com.fireprogram.speakloop.audio.RecordingTurnCoordinator
import com.fireprogram.speakloop.audio.SensitivePcm
import com.fireprogram.speakloop.audio.PcmPlayer.PlaybackControl
import com.fireprogram.speakloop.audio.EphemeralAudioVault
import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.AudioTurnReady
import com.fireprogram.speakloop.contract.v1.ScriptedRetryContext
import com.fireprogram.speakloop.contract.v1.ScriptedRetryPolicy
import com.fireprogram.speakloop.contract.v1.ScriptedRetryBudgetMode
import com.fireprogram.speakloop.contract.v1.DialogueError
import com.fireprogram.speakloop.contract.v1.TurnResult
import com.fireprogram.speakloop.contract.v1.AssistantAudioChunk
import com.fireprogram.speakloop.contract.v1.PracticeTopicV1
import com.fireprogram.speakloop.contract.v1.DailyPracticeTopicV1
import com.fireprogram.speakloop.contract.v1.PracticeTopicPolicyV1
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceStatus
import com.fireprogram.speakloop.data.local.EncryptedHistoryRepository
import com.fireprogram.speakloop.data.local.HistoryAckPersistence
import com.fireprogram.speakloop.data.local.HistoryState
import com.fireprogram.speakloop.data.local.HistoryDeletionCoordinator
import com.fireprogram.speakloop.data.local.HistoryRead
import com.fireprogram.speakloop.data.local.HistorySummary
import com.fireprogram.speakloop.network.PracticeChannel
import com.fireprogram.speakloop.network.PracticeSyncCoordinator
import com.fireprogram.speakloop.network.PracticeSyncState
import com.fireprogram.speakloop.session.SessionGateway
import com.fireprogram.speakloop.session.SessionStartResult
import com.fireprogram.speakloop.session.BudgetRefreshState
import com.fireprogram.speakloop.onboarding.OnboardingStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class RetryCard(val cardId:String, val referenceText:String, val sourceSequence:Long, val lastPolicySequence:Long, val policy:ScriptedRetryPolicy)
private data class PendingTurn(val turnId:String,val kind:AudioTurnKind,val cardId:String?,val frozenReference:String?,val origin:PracticeScreenState.Feedback?,val replyToken:Long?=null,val recordingDurationMs:Long?=null)
private data class ScriptedLaunch(val card:RetryCard,val origin:PracticeScreenState.Feedback)
private data class CaptureLaunchFence(val sessionEpoch:Long,val serial:Long,val scripted:Boolean)
private class ManualStopClaim(
    val sessionEpoch:Long,
    val recorder:RecordingTurnCoordinator,
    val recorderEpoch:Long,
    captureLease:AudioFocusLease?,
) {
    private var lease=captureLease
    fun takeLease():AudioFocusLease?=synchronized(this){lease.also{lease=null}}
}
private data class PresentationToken(val key:String,val sequence:Long,val replyToken:Long)
private data class FavoriteSaveClaim(val practiceSessionEpoch:Long,val turnActorEpoch:Long,val sessionId:String,val owner:RecordingTurnCoordinator,val recorderEpoch:Long,val clip:EphemeralAudioVault.ClipHandle,val turnId:String,val durationMs:Long,val favoriteId:String)
private data class ErrorCleanupClaim(
    val attempt:PendingTurn,
    val actorEpoch:Long,
    val recorder:RecordingTurnCoordinator?,
    val recorderEpoch:Long,
    val handle:RecordingHandle?,
    val captureLease:AudioFocusLease?,
    val outputLease:AudioFocusLease?,
    val outputToken:Long?,
    val transcript:String?,
)
sealed interface PracticeScreenState {
    data object PairingRequired : PracticeScreenState; data object Pairing : PracticeScreenState; data object PermissionRequired : PracticeScreenState
    data object HomeReady : PracticeScreenState; data object Connecting : PracticeScreenState; data object ReadyToSpeak : PracticeScreenState
    data object Recording : PracticeScreenState; data object Awaiting : PracticeScreenState
    data class Feedback(
        val evidence:String,
        val transcript:String?=null,
        val explanationZh:String="本轮没有可用的声学评测，因此不做确定发音判断。",
        val retryCard:RetryCard?=null,
        val referenceText:String?=null,
        val words:List<FeedbackWordUi> = emptyList(),
        val actionZh:String?=null,
        val resultSequence:Long?=null,
    ) : PracticeScreenState
    data object Paused : PracticeScreenState
    data class Error(val copyZh:String,val code:String="SL-E000",val primaryAction:PracticeErrorAction=PracticeErrorAction.RETRY,val secondaryAction:PracticeErrorAction=PracticeErrorAction.OFFLINE_HISTORY) : PracticeScreenState
    data object Finished : PracticeScreenState
}
data class RawAudioUi(val available:Boolean=false,val remainingMs:Long=0L,val playing:Boolean=false,val expired:Boolean=false) {
    companion object { fun expired()=RawAudioUi(expired=true) }
}
sealed interface PracticeAction { data object BeginPairing: PracticeAction; data object Paired: PracticeAction; data object Start: PracticeAction; data object Record: PracticeAction; data object Stop: PracticeAction; data object Pause: PracticeAction; data object Resume: PracticeAction; data object Finish: PracticeAction }
object PracticeReducer {
    fun reduce(state: PracticeScreenState, action: PracticeAction): PracticeScreenState = when (action) {
        PracticeAction.BeginPairing -> PracticeScreenState.Pairing; PracticeAction.Paired -> PracticeScreenState.HomeReady
        PracticeAction.Start -> if (state == PracticeScreenState.HomeReady) PracticeScreenState.Connecting else state
        PracticeAction.Record -> if (state == PracticeScreenState.ReadyToSpeak) PracticeScreenState.Recording else state
        PracticeAction.Stop -> if (state == PracticeScreenState.Recording) PracticeScreenState.Awaiting else state
        PracticeAction.Pause -> when (state) { PracticeScreenState.Recording, PracticeScreenState.Awaiting, PracticeScreenState.ReadyToSpeak, PracticeScreenState.Connecting, is PracticeScreenState.Feedback -> PracticeScreenState.Paused; else -> state }
        PracticeAction.Resume -> if (state == PracticeScreenState.Paused || state is PracticeScreenState.Feedback) PracticeScreenState.ReadyToSpeak else state
        PracticeAction.Finish -> PracticeScreenState.Finished
    }
    fun fromStart(result: SessionStartResult): PracticeScreenState = when (result) {
        SessionStartResult.PermissionRequired -> PracticeScreenState.PermissionRequired; SessionStartResult.ProviderPrivacyNoGo -> serviceFailure()
        SessionStartResult.UnpairedOrExpired -> PracticeScreenState.PairingRequired; SessionStartResult.BudgetUnavailable -> PracticeScreenState.Error("暂时无法确认本月额度，云端练习已暂停。",PracticeErrorCodes.BUDGET_UNKNOWN)
        SessionStartResult.BudgetBlocked -> PracticeScreenState.Error("本月云端练习额度已用完，仍可离线复习。",PracticeErrorCodes.BUDGET_BLOCKED,PracticeErrorAction.OFFLINE_HISTORY,PracticeErrorAction.NONE); is SessionStartResult.ProtocolRejected -> networkFailure()
        is SessionStartResult.Ready -> PracticeScreenState.ReadyToSpeak
    }
    fun fromSync(sync: PracticeSyncState): PracticeScreenState = when (sync) {
        PracticeSyncState.Active -> PracticeScreenState.Awaiting; is PracticeSyncState.AckPending -> networkFailure()
        is PracticeSyncState.LocalPersistenceFailed -> safeSaveFailure(); is PracticeSyncState.NewSessionRequired -> credentialExpired()
    }

    fun networkFailure()=PracticeScreenState.Error(PracticeContractCopy.NETWORK_FAILURE,PracticeErrorCodes.NETWORK)
    fun serviceFailure()=PracticeScreenState.Error(PracticeContractCopy.SERVICE_FAILURE,PracticeErrorCodes.SERVICE)
    fun partialFeedbackFailure()=PracticeScreenState.Error(PracticeContractCopy.PARTIAL_FEEDBACK,PracticeErrorCodes.PARTIAL_FEEDBACK)
    fun safeSaveFailure()=PracticeScreenState.Error(PracticeContractCopy.SAFE_SAVE_FAILURE,PracticeErrorCodes.LOCAL_SAVE)
    fun pausedFailure()=PracticeScreenState.Error(PracticeContractCopy.PAUSED,PracticeErrorCodes.LIFECYCLE)
    fun credentialExpired()=PracticeScreenState.Error(PracticeContractCopy.CREDENTIAL_EXPIRED,PracticeErrorCodes.CREDENTIAL,PracticeErrorAction.PAIR)
    fun deletionFailed()=PracticeScreenState.Error(PracticeContractCopy.DELETE_FAILURE,PracticeErrorCodes.DELETE,PracticeErrorAction.RETRY,PracticeErrorAction.NONE)
}

class PracticeViewModel(
    private val configuredGateway: SessionGateway? = null,
    private val repository: EncryptedHistoryRepository? = null,
    private val recorderFactory: ((PracticeChannel, CoroutineScope) -> RecordingTurnCoordinator)? = null,
    private val favorites: EncryptedFavoriteAudioStore? = null,
    private val deletion: HistoryDeletionCoordinator? = null,
    private val localQaTts: LocalQaTtsPort? = null,
    private val localQaEnabled: Boolean = false,
    /** Prod is fail-closed until a device-native AudioTrack TTL run has been accepted. */
    private val rawSelfPlaybackEnabled: Boolean = localQaEnabled && BuildConfig.RAW_SELF_PLAYBACK_ENABLED,
    private val onboardingStore: OnboardingStore? = null,
    private val configuredSessionStarter: (suspend (Boolean,PracticeTopicV1)->SessionStartResult)? = null,
    private val configuredBudgetRefresher: (suspend ()->BudgetRefreshState)? = null,
    private val elapsedRealtime:()->Long = { runCatching{SystemClock.elapsedRealtime()}.getOrDefault(0L) },
) : ViewModel() {
    private val mutableState = MutableStateFlow<PracticeScreenState>(PracticeScreenState.PairingRequired)
    val state: StateFlow<PracticeScreenState> = mutableState.asStateFlow()
    private val mutableAudioState=MutableStateFlow<HalfDuplexState>(HalfDuplexState.Idle)
    val audioState:StateFlow<HalfDuplexState> = mutableAudioState.asStateFlow()
    private val mutableActiveFavoriteId=MutableStateFlow<String?>(null)
    val activeFavoriteId:StateFlow<String?> = mutableActiveFavoriteId.asStateFlow()
    private val mutableRawAudio=MutableStateFlow(RawAudioUi())
    val rawAudio:StateFlow<RawAudioUi> = mutableRawAudio.asStateFlow()
    private val mutableRetryBusy=MutableStateFlow(false); val retryBusy:StateFlow<Boolean> = mutableRetryBusy.asStateFlow()
    private val mutableOnboarding=MutableStateFlow<OnboardingUiState>(if(onboardingStore?.isCompleted()==true)OnboardingUiState.Completed else OnboardingUiState.Required);val onboarding:StateFlow<OnboardingUiState> = mutableOnboarding.asStateFlow()
    private val mutablePairingExpired=MutableStateFlow(false);val pairingExpired:StateFlow<Boolean> = mutablePairingExpired.asStateFlow()
    private val mutableTopic=MutableStateFlow(HomeTopicUiState());val topic:StateFlow<HomeTopicUiState> = mutableTopic.asStateFlow()
    private val mutableBudget=MutableStateFlow(BudgetUiState());val budget:StateFlow<BudgetUiState> = mutableBudget.asStateFlow()
    private val mutableFinishedSummary=MutableStateFlow<FinishedPracticeUi?>(null);val finishedSummary:StateFlow<FinishedPracticeUi?> = mutableFinishedSummary.asStateFlow()
    val historySummaries: Flow<List<HistoryRead<HistorySummary>>> = repository?.summaries() ?: flowOf(emptyList())
    fun historyTurns(id:String) = repository?.turns(id) ?: flowOf(emptyList())
    fun historyFavorites(id:String) = repository?.favorites(id) ?: flowOf(emptyList())
    fun deleteHistorySession(id:String)=viewModelScope.launch { if(deletion?.deleteSession(id)!=true) setState(PracticeReducer.deletionFailed()) }
    fun deleteAllHistory()=viewModelScope.launch { if(deletion?.deleteEverything()!=true) setState(PracticeReducer.deletionFailed()) }
    fun deleteHistoryFavorite(id:String)=viewModelScope.launch { if(deletion?.deleteFavorite(id)!=true) setState(PracticeReducer.deletionFailed()) }
    private val timer = ActivePracticeTimer(); val clock = MutableStateFlow(timer.ui())
    private val progress=PracticeSessionProgressTracker();private var frozenPermissionTopic:PracticeTopicV1?=null
    private var ready: SessionStartResult.Ready? = null; private var recorder: RecordingTurnCoordinator? = null; private var sync: PracticeSyncCoordinator? = null
    private var receiveJob: Job? = null; private var recorderStateJob: Job? = null; private var tickerJob: Job? = null; private var feedbackDelay: Job? = null
    private var sessionJob: Job? = null; private var lastTranscript: String? = null; private var finished = false; private var localSessionId: String? = null
    private var retryCard: RetryCard? = null; private val retryCards=RetryCardReducer()
    private var pendingTurn:PendingTurn?=null; private var activeScriptedAttempt:PendingTurn?=null
    private val turnTranscripts=mutableMapOf<String,String>()
    private val handledResultSequences=mutableSetOf<Long>()
    internal var assistantSinkStartsForTest=0; private set
    private var pendingPresentation:PresentationToken?=null
    private val outputReplyTokens=mutableMapOf<Long,Long>()
    private var pausedFeedback:PracticeScreenState.Feedback?=null
    private val scriptedBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val favoriteInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val turnActorGate=Any(); private var turnActorEpoch=0L
    private val pcmPlayer = PcmPlayer(::AndroidAudioTrackSink)
    private data class SelfOutput(val owner:RecordingTurnCoordinator,val recorderEpoch:Long,val clip:EphemeralAudioVault.ClipHandle,val token:Long,val control:PlaybackControl)
    private data class FavoriteOutput(val id:String,val token:Long,val control:PlaybackControl)
    private val selfOutputGate=Any()
    private var selfOutput:SelfOutput?=null
    private var favoriteOutput:FavoriteOutput?=null
    private val assistantAudio = AssistantAudioAssembler()
    @Volatile private var assistantAudioWasAudible=false
    private val duplex = HalfDuplexAudioCoordinator(
        stopCapture = { recorder?.emergencyStopNow() }, stopPlayback = { pcmPlayer.stop() }, stopTts = { localQaTts?.stop() },
    )
    @Volatile private var audioFocus: AudioFocusPort? = null
    @Volatile private var captureFocusLease:AudioFocusLease?=null
    @Volatile private var playbackFocusLease:AudioFocusLease?=null
    @Volatile private var outputFocusToken: Long? = null
    private val outputFocusGate=Any(); private var outputFocusEpoch=0L
    private val recordingGate=Any(); private var recorderEpoch=0L; private var activeRecorder:RecordingTurnCoordinator?=null; private var activeHandle:RecordingHandle?=null; private var stopInFlight:ManualStopClaim?=null
    private val handledRecordingTerminals=HashSet<Pair<Long,Long>>()
    private val practiceSessionGate=Any();private var practiceSessionEpoch=0L;private var captureLaunchSerial=0L;private var activeCaptureLaunch:CaptureLaunchFence?=null
    fun setAudioFocusPort(port: AudioFocusPort) { audioFocus = port }
    private fun publishAudioState(){ mutableAudioState.value=duplex.state() }
    /** A focus implementation may block in framework IPC; lifecycle callers must never wait for it. */
    private val focusCleanupScope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
    private fun releaseFocusAsync(port:AudioFocusPort?, lease:AudioFocusLease?) { if(port!=null && lease!=null) focusCleanupScope.launch { port.abandon(lease) } }
    private fun takeCaptureLease():AudioFocusLease?=captureFocusLease.also { captureFocusLease=null }
    private fun invalidateOutputFocus():AudioFocusLease? = synchronized(outputFocusGate) { outputFocusEpoch++; outputFocusToken=null; playbackFocusLease.also { playbackFocusLease=null } }
    private fun sessionScope(): CoroutineScope {
        sessionJob?.cancel(); return CoroutineScope(SupervisorJob(viewModelScope.coroutineContext[Job]) + Dispatchers.Default).also { sessionJob = it.coroutineContext[Job] }
    }
    private fun setState(value: PracticeScreenState) {
        val before=mutableState.value
        if(before.isTimerActive()!=value.isTimerActive()) {
            val now=elapsedRealtime()
            clock.value=timer.advance(now,before.isTimerActive())
            clock.value=timer.advance(now,value.isTimerActive())
        }
        mutableState.value = value
    }
    private fun transitionTimer(active:Boolean){val now=elapsedRealtime();clock.value=timer.advance(now,mutableState.value.isTimerActive());clock.value=timer.advance(now,active)}
    fun dispatch(action: PracticeAction) {
        feedbackDelay?.cancel()
        if(action==PracticeAction.Resume && mutableState.value==PracticeScreenState.Paused) {
            transitionTimer(true);duplex.resumeManually(); publishAudioState()
        }
        if(action==PracticeAction.Pause&&mutableState.value.isTimerActive())transitionTimer(false)
        setState(PracticeReducer.reduce(mutableState.value, action))
    }
    fun onStartResult(result: SessionStartResult) { if(result is SessionStartResult.Ready)mutableBudget.value=BudgetUiState.from(result.budget);setState(PracticeReducer.fromStart(result)) }
    init { if(mutableOnboarding.value is OnboardingUiState.Completed)loadHomeGate() }
    private fun loadHomeGate(){configuredGateway?.let { gateway -> viewModelScope.launch { val paired=gateway.hasValidCredential();setState(if(paired) PracticeScreenState.HomeReady else PracticeScreenState.PairingRequired);if(paired)refreshBudgetNow(gateway) } }}
    fun completeOnboarding() {
        val store=onboardingStore ?: run { mutableOnboarding.value=OnboardingUiState.CommitFailed();return }
        mutableOnboarding.value=if(store.markCompleted())OnboardingUiState.Completed.also{loadHomeGate()} else OnboardingUiState.CommitFailed()
    }
    fun selectDailyTopic(topicId:String){if(PracticeTopicPolicyV1.dailyCatalog.any{it.topicId==topicId})mutableTopic.value=mutableTopic.value.copy(dailyTopicId=topicId,customSelected=false,errorCode=null)}
    fun editCustomTopic(text:String){mutableTopic.value=mutableTopic.value.copy(customText=text,errorCode=null)}
    fun selectCustomTopic(){mutableTopic.value=mutableTopic.value.copy(customSelected=true,errorCode=null)}
    /** Freezes the exact in-memory topic before Android's permission UI can suspend the app. */
    fun preparePracticeStart():Boolean {
        val frozen=runCatching{mutableTopic.value.freeze()}.getOrNull() ?: run { mutableTopic.value=mutableTopic.value.copy(errorCode=PracticeErrorCodes.TOPIC);return false }
        frozenPermissionTopic=frozen;return true
    }
    fun refreshBudget() { if(mutableOnboarding.value !is OnboardingUiState.Completed)return;viewModelScope.launch { refreshBudgetNow() } }
    fun returnToPairing(){mutablePairingExpired.value=false;setState(PracticeScreenState.PairingRequired)}
    private suspend fun refreshBudgetNow(gateway:SessionGateway?=configuredGateway){
        val refresh=configuredBudgetRefresher?.invoke() ?: gateway?.refreshBudget() ?: BudgetRefreshState.Unavailable
        mutableBudget.value=BudgetUiState.from(refresh)
        if(refresh==BudgetRefreshState.Unpaired && mutableState.value==PracticeScreenState.HomeReady) {
            mutablePairingExpired.value=true
            setState(PracticeScreenState.PairingRequired)
        }
    }
    fun onSyncResult(result: PracticeSyncState, evidence: String? = null) { setState(if (result == PracticeSyncState.Active && evidence == "ABSTAINED") PracticeScreenState.Feedback("ABSTAINED",lastTranscript,PracticeContractCopy.UNSCORED) else PracticeReducer.fromSync(result)) }
    fun onLifecyclePause() { emergencyStopNow() }
    fun emergencyStopNow() {
        // This is a synchronous privacy boundary, deliberately before any socket/focus work.
        stopSelfRecording(); recorder?.discardLocalNow(); mutableRawAudio.value=RawAudioUi()
        synchronized(turnActorGate) {
            val visible=mutableState.value as? PracticeScreenState.Feedback
            if(visible!=null)pausedFeedback=visible else activeScriptedAttempt?.origin?.let{pausedFeedback=it}
        }
        val before=duplex.state()
        val active=before is HalfDuplexState.Capturing || before is HalfDuplexState.AwaitingReply || before is HalfDuplexState.Playing
        val presentable=mutableState.value is PracticeScreenState.Feedback || mutableState.value==PracticeScreenState.ReadyToSpeak
        if(!active && !presentable) return
        feedbackDelay?.cancel()
        recorder?.discardAwaitingNow()?.let { handleRecordingTerminal(recorder!!,synchronized(recordingGate){recorderEpoch},it) }
        val lease=if(before is HalfDuplexState.Playing) invalidateOutputFocus() else takeCaptureLease()
        duplex.emergencyStop(); releaseFocusAsync(audioFocus,lease); mutableActiveFavoriteId.value=null
        publishAudioState(); feedbackDelay?.cancel(); dispatch(PracticeAction.Pause)
    }
    suspend fun pairFromUser(gateway: SessionGateway, deviceName: String, pairingCode: String): Boolean { setState(PracticeScreenState.Pairing); val paired = gateway.pairFromUser(deviceName, pairingCode); if(paired)mutablePairingExpired.value=false;setState(if (paired) PracticeScreenState.HomeReady else PracticeReducer.credentialExpired());if(paired)refreshBudgetNow(gateway); return paired }
    suspend fun startSession(gateway: SessionGateway, permissionGranted: Boolean, practiceTopic:PracticeTopicV1=PracticeTopicPolicyV1.defaultDaily): SessionStartResult { setState(PracticeScreenState.Connecting); return gateway.start(permissionGranted,practiceTopic=practiceTopic).also { onStartResult(it); if (it is SessionStartResult.Ready) { localSessionId = repository?.openPracticeSession(); attachReady(it) } } }
    fun beginConfiguredSession(permissionGranted: Boolean) = viewModelScope.launch {
        val frozen=frozenPermissionTopic ?: runCatching{mutableTopic.value.freeze()}.getOrElse{mutableTopic.value=mutableTopic.value.copy(errorCode=PracticeErrorCodes.TOPIC);return@launch}
        val result=configuredSessionStarter?.invoke(permissionGranted,frozen) ?: configuredGateway?.let { startSession(it,permissionGranted,frozen) } ?: return@launch
        if(configuredSessionStarter!=null)onStartResult(result)
        if(permissionGranted&&result !is SessionStartResult.PermissionRequired)frozenPermissionTopic=null
    }
    fun pairConfigured(deviceName: String, pairingCode: String) = viewModelScope.launch { configuredGateway?.let { pairFromUser(it, deviceName, pairingCode) } }

    /** Call-site rechecks all physical foreground gates immediately before the user gesture starts capture. */
    fun startRecording(permission: Boolean, foreground: Boolean, focused: Boolean, focusGranted: Boolean, onNotStarted: () -> Unit = {}) = startCapture(permission, foreground, focused, focusGranted, null, onNotStarted)
    /** Claims synchronously before launch so a double tap emits at most one audio.turn.start. */
    fun startScriptedRetry(permission:Boolean, foreground:Boolean, focused:Boolean, focusGranted:Boolean, onNotStarted:()->Unit={}) {
        val launch=synchronized(turnActorGate) {
            val card=retryCard; val origin=mutableState.value as? PracticeScreenState.Feedback
            if(card==null || origin==null || !card.policy.canRetry || card.policy.remaining<=0 || !scriptedBusy.compareAndSet(false,true)) null
            else ScriptedLaunch(card,origin)
        }
        if(launch==null) { onNotStarted(); return }
        mutableRetryBusy.value=true
        feedbackDelay?.cancel()
        startCapture(permission,foreground,focused,focusGranted,launch) { scriptedBusy.set(false);mutableRetryBusy.value=false;onNotStarted() }
    }
    private fun captureStatePermitted(scripted:Boolean):Boolean=if(scripted)mutableState.value is PracticeScreenState.Feedback else mutableState.value==PracticeScreenState.ReadyToSpeak
    private fun claimCaptureLaunch(scripted:Boolean):CaptureLaunchFence?=synchronized(practiceSessionGate) {
        if(finished || activeCaptureLaunch!=null || !captureStatePermitted(scripted))null
        else CaptureLaunchFence(practiceSessionEpoch,++captureLaunchSerial,scripted).also { activeCaptureLaunch=it }
    }
    private fun captureLaunchCurrent(fence:CaptureLaunchFence,requireOrigin:Boolean=true):Boolean=synchronized(practiceSessionGate) {
        !finished && practiceSessionEpoch==fence.sessionEpoch && activeCaptureLaunch==fence && (!requireOrigin || captureStatePermitted(fence.scripted))
    }
    private fun startCapture(permission: Boolean, foreground: Boolean, focused: Boolean, focusGranted: Boolean, scripted: ScriptedLaunch?, onNotStarted: () -> Unit = {}):Job {
        val fence=claimCaptureLaunch(scripted!=null) ?: return viewModelScope.launch(Dispatchers.Main.immediate){onNotStarted()}
        return viewModelScope.launch(Dispatchers.Main.immediate) {
        val focus=audioFocus
        var lease:AudioFocusLease?=null
        fun refused() {
            val owned=synchronized(practiceSessionGate){
                val current=!finished&&practiceSessionEpoch==fence.sessionEpoch&&activeCaptureLaunch==fence
                if(activeCaptureLaunch==fence)activeCaptureLaunch=null
                current
            }
            releaseFocusAsync(focus,lease)
            if(owned) {
                if(scripted!=null) { scriptedBusy.set(false); mutableRetryBusy.value=false }
                duplex.captureAborted();publishAudioState();onNotStarted()
            }
        }
        if (!captureLaunchCurrent(fence) || !permission || !foreground || !focused || !focusGranted || focus==null) { refused(); return@launch }
        lease=focus.request(AudioFocusOwner.CAPTURE) ?: run { refused(); return@launch }
        if(!captureLaunchCurrent(fence)){refused();return@launch}
        if(!duplex.beginCapture()) { refused(); return@launch }
        if(!captureLaunchCurrent(fence)){refused();return@launch}
        val recorderClaim=synchronized(recordingGate){val owner=recorder;owner?.let{Triple(it,recorderEpoch,activeRecorder===it)}}
        val active=recorderClaim?.first?.takeIf{recorderClaim.third} ?: run { refused(); return@launch }
        val expectedRecorderEpoch=recorderClaim.second
        val kind=if(scripted==null)AudioTurnKind.CONVERSATION else AudioTurnKind.SCRIPTED
        // Coordinator synchronously clears any retained clip before accepting a new turn.
        mutableRawAudio.value=RawAudioUi()
        var ownHandle:RecordingHandle?=null
        val started=active.start(permission,true,foreground,focused,kind,scripted?.card?.referenceText,scripted?.let{ScriptedRetryContext(it.card.cardId)}) { handle ->
            val accepted=synchronized(practiceSessionGate) {
                if(!captureLaunchCurrent(fence))false else {
                    val recorderCurrent=synchronized(recordingGate){
                        val current=active===activeRecorder&&recorderEpoch==expectedRecorderEpoch
                        if(current)activeHandle=handle
                        current
                    }
                    if(!recorderCurrent)false else {
                        val tracked=PendingTurn(handle.turnId,kind,scripted?.card?.cardId,scripted?.card?.referenceText,scripted?.origin)
                        synchronized(turnActorGate){turnActorEpoch++;pendingTurn=tracked;if(scripted!=null)activeScriptedAttempt=tracked}
                        captureFocusLease=lease;ownHandle=handle;publishAudioState();setState(PracticeScreenState.Recording);true
                    }
                }
            }
            if(!accepted)throw CancellationException("stale practice capture")
        }
        if(!started){refused();return@launch}
        val stillCurrent=synchronized(practiceSessionGate){!finished&&practiceSessionEpoch==fence.sessionEpoch&&activeCaptureLaunch==fence&&synchronized(turnActorGate){pendingTurn?.turnId==ownHandle?.turnId}}
        synchronized(practiceSessionGate){if(activeCaptureLaunch==fence)activeCaptureLaunch=null}
        if(!stillCurrent){ownHandle?.let(active::discardLocalNow);releaseFocusAsync(focus,lease)}
        }
    }
    private fun captureStoppedAwaiting(turnId:String,durationMs:Long) {
        // This is deliberately idempotent: automatic 120-frame completion and a user stop can race.
        releaseFocusAsync(audioFocus,takeCaptureLease())
        val transitioned=duplex.captureStoppedAwaiting()
        if(transitioned!=null) synchronized(turnActorGate) { pendingTurn?.takeIf { it.turnId==turnId }?.let { updated -> pendingTurn=updated.copy(replyToken=transitioned,recordingDurationMs=durationMs); if(activeScriptedAttempt?.turnId==turnId)activeScriptedAttempt=pendingTurn } }
        publishAudioState()
        if(transitioned!=null && mutableState.value==PracticeScreenState.Recording) setState(PracticeScreenState.Awaiting)
    }
    private fun captureAborted() { releaseFocusAsync(audioFocus,takeCaptureLease()); duplex.captureAborted(); publishAudioState() }
    private fun handleRecordingTerminal(owner:RecordingTurnCoordinator, epoch:Long, event:RecordingTerminal, expectedSessionEpoch:Long?=null) {
        synchronized(practiceSessionGate) {
            if(finished || (expectedSessionEpoch!=null && practiceSessionEpoch!=expectedSessionEpoch))return
            val accepted=synchronized(recordingGate) {
                val handle=activeHandle
                val identity=handle==null || (handle.generation==event.generation && handle.turnId==event.turnId)
                if(owner===activeRecorder && epoch==recorderEpoch && identity && handledRecordingTerminals.add(epoch to event.generation)) {
                    if(handle==null) activeHandle=RecordingHandle(event.generation,event.turnId)
                    true
                } else false
            }
            if(!accepted) return
            when(event) {
                is RecordingTerminal.Awaiting -> captureStoppedAwaiting(event.turnId,event.durationMs)
                is RecordingTerminal.Aborted, is RecordingTerminal.Failed -> {
                    val attempt=synchronized(turnActorGate) {
                        pendingTurn?.takeIf { it.turnId==event.turnId }?.also {
                            turnActorEpoch++;pendingTurn=null
                            if(activeScriptedAttempt?.turnId==event.turnId)activeScriptedAttempt=null
                        }
                    } ?: return
                    val scripted=attempt.takeIf { it.kind==AudioTurnKind.SCRIPTED }
                    scriptedBusy.set(false); mutableRetryBusy.value=false
                    captureAborted()
                    restoreAfterAbort(scripted)
                }
            }
        }
    }
    private fun restoreAfterAbort(scripted:PendingTurn?) { if(mutableState.value==PracticeScreenState.Paused && scripted?.origin!=null)pausedFeedback=scripted.origin else if(mutableState.value==PracticeScreenState.Recording||mutableState.value==PracticeScreenState.Awaiting)setState(scripted?.origin?:PracticeScreenState.ReadyToSpeak) }
    private suspend fun reconcileCurrentTerminal() {
        val pair=synchronized(recordingGate) { activeRecorder to recorderEpoch }
        pair.first?.latestOutcome()?.let { handleRecordingTerminal(pair.first!!,pair.second,it) }
    }
    fun stopRecording() = viewModelScope.launch {
        val claim=synchronized(practiceSessionGate) {
            if(finished)null else synchronized(recordingGate) {
                if(stopInFlight!=null)null else activeRecorder?.let { owner ->
                    ManualStopClaim(practiceSessionEpoch,owner,recorderEpoch,takeCaptureLease()).also { stopInFlight=it }
                }
            }
        } ?: return@launch
        try {
            claim.recorder.stop()
            claim.recorder.latestOutcome()?.let { outcome -> handleRecordingTerminal(claim.recorder,claim.recorderEpoch,outcome,claim.sessionEpoch) }
        } catch(_:Throwable) {
            // Stop failure belongs to the claimed recorder generation. Never tear
            // down a replacement recorder that may have been installed meanwhile.
            claim.recorder.discardLocalNow()?.let { handleRecordingTerminal(claim.recorder,claim.recorderEpoch,it,claim.sessionEpoch) }
            synchronized(practiceSessionGate) {
                val stillCurrent=!finished && practiceSessionEpoch==claim.sessionEpoch && synchronized(recordingGate) {
                    activeRecorder===claim.recorder && recorderEpoch==claim.recorderEpoch && stopInFlight===claim
                }
                if(stillCurrent) { captureAborted();setState(PracticeReducer.serviceFailure()) }
            }
        }
        finally {
            releaseFocusAsync(audioFocus,claim.takeLease())
            synchronized(recordingGate) { if(stopInFlight===claim)stopInFlight=null }
        }
    }
    private fun beginOutput(source:HalfDuplexState.Source, replyToken:Long?=null):Long? {
        val token=duplex.beginPlayback(source,replyToken) ?: return null
        val focus=audioFocus ?: run { duplex.completePlayback(token); publishAudioState(); return null }
        val epoch=synchronized(outputFocusGate) { outputFocusEpoch }
        val lease=focus.request(AudioFocusOwner.PLAYBACK) ?: run { duplex.completePlayback(token); publishAudioState(); return null }
        val accepted=synchronized(outputFocusGate) { outputFocusEpoch==epoch && duplex.startPlaybackIfCurrent(token) { outputFocusToken=token; playbackFocusLease=lease } }
        if(!accepted) { releaseFocusAsync(focus,lease); return null }
        synchronized(turnActorGate){ if(replyToken!=null)outputReplyTokens[token]=replyToken }; publishAudioState(); return token
    }
    private fun completeOutput(token:Long) {
        viewModelScope.launch(Dispatchers.Main.immediate) { completeOutputOnActor(token) }
    }
    private fun completeOutputOnActor(token:Long) {
        val completedReply=synchronized(turnActorGate){outputReplyTokens.remove(token)}
        val release=synchronized(outputFocusGate) { if(outputFocusToken==token) { outputFocusToken=null; playbackFocusLease.also { playbackFocusLease=null } } else null }
        releaseFocusAsync(audioFocus,release)
        duplex.completePlayback(token); publishAudioState(); synchronized(turnActorGate){pendingPresentation}?.takeIf { it.replyToken==completedReply }?.let(::schedulePresentationIfIdle)
    }
    private fun schedulePresentationIfIdle(token:PresentationToken) {
        if(synchronized(turnActorGate){pendingPresentation}!=token || duplex.state() !is HalfDuplexState.Idle) return
        feedbackDelay?.cancel(); feedbackDelay=viewModelScope.launch { delay(3_000); if(synchronized(turnActorGate){pendingPresentation}==token && mutableState.value is PracticeScreenState.Feedback) { stopSelfRecording(); recorder?.discardFeedbackNow(); mutableRawAudio.value=RawAudioUi(); synchronized(turnActorGate){pendingPresentation=null}; setState(PracticeScreenState.ReadyToSpeak) } }
    }
    /** Favorite playback is offline-only and authenticates the entire GCM envelope before AudioTrack starts. */
    fun playFavorite(id:String) = viewModelScope.launch(Dispatchers.Default) {
        val store=favorites ?: return@launch
        val token=beginOutput(HalfDuplexState.Source.FAVORITE) ?: return@launch
        mutableActiveFavoriteId.value=id
        try { store.openAuthenticated(id).use { pcmPlayer.play(it,16_000,
            startWithPermit={ sink -> duplex.startPlaybackIfCurrent(token) { sink.start() } },
            onRunStarted={ control -> synchronized(selfOutputGate) { favoriteOutput=FavoriteOutput(id,token,control) } },
        ) } }
        catch (_:Throwable) { repository?.markFavoriteUnavailable(id) }
        finally { synchronized(selfOutputGate) { if(favoriteOutput?.token==token)favoriteOutput=null }; if(mutableActiveFavoriteId.value==id) mutableActiveFavoriteId.value=null; completeOutput(token) }
    }
    /** The row id is a capability: a delayed stop from an old row cannot stop a new output. */
    fun stopPlayingFavorite(id:String) {
        val output=synchronized(selfOutputGate) { favoriteOutput?.takeIf { it.id==id }?.also { favoriteOutput=null } } ?: return
        output.control.stop(); duplex.abortPlayback(output.token); completeOutput(output.token)
        if(mutableActiveFavoriteId.value==id)mutableActiveFavoriteId.value=null
    }
    /** Single-flight, session-fenced persistence. No asynchronous step re-reads recorder/session globals. */
    fun saveFavorite() {
        if(!favoriteInFlight.compareAndSet(false,true)) return
        val claim=synchronized(practiceSessionGate) {
            if(finished) null else {
                val session=localSessionId
                val pair=synchronized(recordingGate) { activeRecorder?.let { Triple(it,recorderEpoch,activeRecorder===it) } }
                val snapshot=pair?.takeIf { it.third }?.first?.favorite()
                if(session==null || pair==null || snapshot==null) null else FavoriteSaveClaim(practiceSessionEpoch,synchronized(turnActorGate){turnActorEpoch},session,pair.first,pair.second,snapshot.clip,snapshot.turnId,snapshot.durationMs,java.util.UUID.randomUUID().toString())
            }
        }
        if(claim==null) { favoriteInFlight.set(false); return }
        viewModelScope.launch {
            val store=favorites; val repo=repository
            try {
                if(store==null || repo==null) return@launch
                repo.createFavorite(claim.favoriteId,claim.sessionId,claim.turnId,claim.durationMs)
                val saved=claim.owner.saveFavorite(store,claim.favoriteId,claim.clip)
                val current=synchronized(practiceSessionGate) { !finished && practiceSessionEpoch==claim.practiceSessionEpoch && localSessionId==claim.sessionId && synchronized(recordingGate){activeRecorder===claim.owner&&recorderEpoch==claim.recorderEpoch} && synchronized(turnActorGate){turnActorEpoch==claim.turnActorEpoch} }
                if(saved==null) { repo.setFavorite(claim.favoriteId,HistoryState.FAVORITE_FAILED,"${PracticeErrorCodes.LOCAL_SAVE} ${PracticeContractCopy.SAFE_SAVE_FAILURE}");if(current)setState(PracticeReducer.safeSaveFailure()) }
                else repo.setFavorite(claim.favoriteId,HistoryState.FAVORITE_READY)
            } catch(_:Exception) {
                runCatching { repo?.setFavorite(claim.favoriteId,HistoryState.FAVORITE_FAILED,"${PracticeErrorCodes.LOCAL_SAVE} ${PracticeContractCopy.SAFE_SAVE_FAILURE}") }
                val current=synchronized(practiceSessionGate) { !finished && practiceSessionEpoch==claim.practiceSessionEpoch && localSessionId==claim.sessionId && synchronized(turnActorGate){turnActorEpoch==claim.turnActorEpoch} }
                if(current)setState(PracticeReducer.safeSaveFailure())
            } finally { favoriteInFlight.compareAndSet(true,false) }
        }
    }
    fun advanceTimer(nowElapsedMs: Long) { val value = timer.advance(nowElapsedMs, mutableState.value.isTimerActive()); clock.value = value; if (value.gate == PracticeGate.FINISHED) finishSession() }
    /** Discard plaintext before changing the card state; skip/continue never extend the TTL. */
    fun continueAfterFeedback() { stopSelfRecording(); recorder?.discardFeedbackNow(); mutableRawAudio.value=RawAudioUi(); feedbackDelay?.cancel(); dispatch(PracticeAction.Resume) }
    fun skipFeedback(){val feedback=mutableState.value as? PracticeScreenState.Feedback?:return;val key=feedback.resultSequence?.toString()?:feedback.retryCard?.cardId?:return;progress.skip(key);continueAfterFeedback()}
    fun playRawRecording() { if(!rawSelfPlaybackEnabled) return; viewModelScope.launch(Dispatchers.Default) {
        val owner=recorder ?: return@launch; val snapshot=owner.borrowFeedbackAudio() ?: run { mutableRawAudio.value=RawAudioUi.expired(); return@launch }
        try {
            // 1s guard is intentionally conservative in Local QA. Release stays disabled
            // until OEM AudioTrack tail latency is measured on target devices.
            val deadline=elapsedRealtime()+owner.feedbackAudioRemainingMs()
            if(!snapshot.isUsable() || owner.feedbackAudioRemainingMs() <= snapshot.durationMs + 1_000L) { mutableRawAudio.value=RawAudioUi.expired(); return@launch }
            val token=beginOutput(HalfDuplexState.Source.SELF_RECORDING) ?: return@launch
            mutableRawAudio.value=RawAudioUi(available=true,remainingMs=owner.feedbackAudioRemainingMs(),playing=true)
            try {
                pcmPlayer.playBorrowed(snapshot,16_000,deadline,
                    startWithPermit={ sink -> duplex.startPlaybackIfCurrent(token) { sink.start() } },
                    onRunStarted={ control -> synchronized(selfOutputGate){
                        val epoch=synchronized(recordingGate){recorderEpoch}
                        selfOutput=SelfOutput(owner,epoch,snapshot.clip,token,control)
                    } })
            } finally { synchronized(selfOutputGate){if(selfOutput?.token==token)selfOutput=null}; completeOutput(token); mutableRawAudio.value=if(owner.feedbackAudioAvailable()) RawAudioUi(true,owner.feedbackAudioRemainingMs()) else RawAudioUi.expired() }
        } finally { snapshot.close() }
    } }
    fun stopSelfRecording(){ val output=synchronized(selfOutputGate){selfOutput.also{selfOutput=null}}; output?.control?.stop(); output?.let{completeOutput(it.token)}; val owner=recorder; mutableRawAudio.value=if(owner?.feedbackAudioAvailable()==true)RawAudioUi(true,owner.feedbackAudioRemainingMs()) else RawAudioUi.expired() }
    /** Deliberately does nothing: capture remains the same turn and emits no wire message. */
    fun continueSpeaking()=Unit
    fun pausePractice()=emergencyStopNow()
    /** A lifecycle pause never restarts media; only this user gesture opens the capture gate again. */
    fun resumeAfterPause() { dispatch(PracticeAction.Resume); pausedFeedback?.let { pausedFeedback=null; setState(it) }; pendingPresentation?.let(::schedulePresentationIfIdle) }
    fun finishSession() {
        val finishClaim=synchronized(practiceSessionGate) {
            if(finished)return
            // Invalidate every suspended start before publishing the terminal UI.
            practiceSessionEpoch++;finished=true;activeCaptureLaunch=null
            setState(PracticeScreenState.Finished)
            scriptedBusy.set(false);mutableRetryBusy.value=false
            val summary=progress.summary(clock.value);mutableFinishedSummary.value=FinishedPracticeUi(summary,null)
            val recording=synchronized(recordingGate){activeRecorder to stopInFlight?.takeLease()}
            Triple(summary,recording.first,recording.second)
        }
        val summary=finishClaim.first
        // Session-wide teardown deliberately ignores a possibly stale activeHandle.
        stopSelfRecording(); finishClaim.second?.discardLocalNow(); mutableRawAudio.value=RawAudioUi()
        duplex.close(); releaseFocusAsync(audioFocus,invalidateOutputFocus()); releaseFocusAsync(audioFocus,finishClaim.third); releaseFocusAsync(audioFocus,takeCaptureLease()); mutableActiveFavoriteId.value=null; publishAudioState(); receiveJob?.cancel(); recorderStateJob?.cancel(); tickerJob?.cancel()
        ready?.let { current -> SessionCleanup(viewModelScope, { configuredGateway?.close(current.session) }, { current.channel.close() }).launch() }
        sessionJob?.cancel()
        localSessionId?.let { id -> viewModelScope.launch { val saved=runCatching{repository?.finalizePracticeSession(id,summary)==true}.getOrDefault(false);if(mutableFinishedSummary.value?.summary==summary)mutableFinishedSummary.value=FinishedPracticeUi(summary,saved) } }
    }
    private fun attachReady(result: SessionStartResult.Ready) {
        val sessionEpoch=synchronized(practiceSessionGate){practiceSessionEpoch++;activeCaptureLaunch=null;ready=result;finished=false;practiceSessionEpoch}
        resetTurnActor()
        timer.reset();timer.advance(elapsedRealtime(),true);clock.value=timer.ui();progress.reset();mutableFinishedSummary.value=null; val scope = sessionScope(); recorder = recorderFactory?.invoke(result.channel, scope)
        val owner=recorder; var replacedStopLease:AudioFocusLease?=null
        val epoch=synchronized(recordingGate) { replacedStopLease=stopInFlight?.takeLease();stopInFlight=null;recorderEpoch++; activeRecorder=owner; activeHandle=null; handledRecordingTerminals.clear(); recorderEpoch }
        releaseFocusAsync(audioFocus,replacedStopLease)
        owner?.setFeedbackExpiryListener { clip ->
            // Clip generations are local to a vault. A replacement session can
            // legitimately begin again at generation 1, therefore the owner
            // identity is part of the revocation capability.
            if (synchronized(recordingGate) { activeRecorder !== owner }) return@setFeedbackExpiryListener
            // The vault invokes this for its exact clip only. Never call the
            // global player stop: a newer assistant/favourite output is unrelated.
            val output=synchronized(selfOutputGate) { selfOutput?.takeIf { it.owner===owner && it.recorderEpoch==epoch && it.clip==clip }?.also { selfOutput=null } }
            output?.control?.stop()
            mutableRawAudio.value=RawAudioUi.expired()
            output?.let { completeOutput(it.token) }
        }
        recorderStateJob?.cancel(); recorderStateJob = viewModelScope.launch { owner?.terminals?.collect { handleRecordingTerminal(owner,epoch,it,sessionEpoch) } }
        val repo = repository ?: return; val local = localSessionId ?: return; sync = PracticeSyncCoordinator(HistoryAckPersistence(repo, local), result.channel, initialAckedSequence = result.session.recovery.lastAckedSeq ?: 0)
        receiveJob?.cancel(); receiveJob = scope.launch(Dispatchers.Main.immediate) {
            while (isActive) { val message = result.channel.receive() ?: continue
                if (message is AudioTurnReady) { recorder?.acceptTurnReady(message); continue }
                if (message is com.fireprogram.speakloop.contract.v1.AsrFinal) turnTranscripts[message.turnId] = message.transcript
                if (message is AssistantAudioChunk) {
                    handleAssistantAudioChunk(message); continue
                }
                val outcome = sync?.onServerMessage(message) ?: PracticeSyncState.Active
                if (message is TurnResult && outcome == PracticeSyncState.Active) {
                    handleTurnResult(message)
                } else if (message is DialogueError) {
                    handleDialogueError(message)
                } else if (outcome !is PracticeSyncState.Active) setState(PracticeReducer.fromSync(outcome))
            }
        }
        tickerJob?.cancel(); tickerJob = viewModelScope.launch { while (isActive && !finished) { advanceTimer(elapsedRealtime()); delay(250) } }
    }
    private fun resetTurnActor(){synchronized(turnActorGate){turnActorEpoch++;handledResultSequences.clear();retryCards.reset();retryCard=null;pendingTurn=null;activeScriptedAttempt=null;turnTranscripts.clear();pendingPresentation=null;pausedFeedback=null;assistantAudioWasAudible=false;outputReplyTokens.clear()};assistantAudio.clear();feedbackDelay?.cancel();scriptedBusy.set(false);mutableRetryBusy.value=false}
    private suspend fun handleAssistantAudioChunk(message:AssistantAudioChunk) {
        reconcileCurrentTerminal()
        val audioTurn=synchronized(turnActorGate){pendingTurn?.takeIf{it.turnId==message.turnId&&it.replyToken!=null}}
        if(audioTurn==null){assistantAudio.discardTurn(message.turnId);return}
        val offered=runCatching{assistantAudio.offer(message)}
        if(offered.isFailure){setState(PracticeReducer.partialFeedbackFailure());return}
        val readyPcm=offered.getOrNull()?:return;val audible=readyPcm.second.bytes.any{it!=0.toByte()};synchronized(turnActorGate){assistantAudioWasAudible=assistantAudioWasAudible||audible}
        if(!audible){readyPcm.second.close();return}
        val replyToken=checkNotNull(audioTurn.replyToken)
        viewModelScope.launch(start=CoroutineStart.UNDISPATCHED){var token:Long?=null;try{val startedToken=beginOutput(HalfDuplexState.Source.ASSISTANT_PCM,replyToken)?:return@launch;token=startedToken;withContext(Dispatchers.Default){readyPcm.second.use{pcmPlayer.play(it,readyPcm.first,startWithPermit={sink->duplex.startPlaybackIfCurrent(startedToken){assistantSinkStartsForTest++;sink.start()}})}}}finally{val completedToken=token;if(completedToken!=null)completeOutput(completedToken)else{duplex.replyCompleted(replyToken);publishAudioState();synchronized(turnActorGate){pendingPresentation}?.let(::schedulePresentationIfIdle)};readyPcm.second.close()}}
    }
    private suspend fun handleTurnResult(message:TurnResult) {
        reconcileCurrentTerminal(); val turnId=message.envelope.turnId
        val tracked=synchronized(turnActorGate) { if(message.sequence in handledResultSequences)null else pendingTurn?.takeIf { it.turnId==turnId }?.also{handledResultSequences+=message.sequence} }
        if(tracked==null) { turnId?.let(turnTranscripts::remove); return }
        if(turnId!=null) retryCard=retryCards.apply(tracked.kind,turnId,tracked.cardId,message.sequence,message.feedback.suggestedPractice?.referenceText,message.scriptedRetryPolicy)
        recorder?.onResultCompleted(turnId); recorder?.let { mutableRawAudio.value=if(it.feedbackAudioAvailable()) RawAudioUi(true,it.feedbackAudioRemainingMs()) else RawAudioUi.expired() }; synchronized(turnActorGate){pendingTurn=null;if(activeScriptedAttempt?.turnId==turnId)activeScriptedAttempt=null};scriptedBusy.set(false);mutableRetryBusy.value=false
        val evidence=message.feedback.pronunciationEvidence
        val e2=E2EvidenceGate.evaluate(tracked.kind,tracked.frozenReference,tracked.recordingDurationMs,message.feedback)
        val status=when {
            tracked.kind!=AudioTurnKind.SCRIPTED && evidence?.status==PronunciationEvidenceStatus.ABSTAINED -> PronunciationEvidenceStatus.ABSTAINED
            tracked.kind!=AudioTurnKind.SCRIPTED -> PronunciationEvidenceStatus.NOT_REQUESTED
            e2!=null -> PronunciationEvidenceStatus.CONFIRMED
            else -> PronunciationEvidenceStatus.ABSTAINED
        }
        progress.result(message.sequence,status,e2!=null)
        val explanation=if(status==PronunciationEvidenceStatus.ABSTAINED)PracticeContractCopy.UNSCORED else message.feedback.explanationZh?:"本轮已完成声学评测。"
        val feedback=PracticeScreenState.Feedback(status.name,turnId?.let(turnTranscripts::remove),explanation,retryCard,e2?.referenceText,e2?.words.orEmpty(),e2?.actionZh,message.sequence)
        if(mutableState.value==PracticeScreenState.Paused)pausedFeedback=feedback else setState(feedback)
        val reply=requireNotNull(tracked.replyToken);val presentation=PresentationToken(retryCard?.cardId?:(turnId?:"sequence"),message.sequence,reply);synchronized(turnActorGate){pendingPresentation=presentation}
        val audible=synchronized(turnActorGate){assistantAudioWasAudible}
        if(localQaEnabled&&!audible)speakLocalQa(message.feedback.assistantReplyEn,reply) else if(!audible){duplex.replyCompleted(reply);publishAudioState()}
        schedulePresentationIfIdle(presentation);synchronized(turnActorGate){assistantAudioWasAudible=false}
    }
    private suspend fun handleDialogueError(message:DialogueError) {
        // Detach the exact attempt before the first suspension. Everything in the
        // claim belongs to this turn and can be cleaned without consulting globals.
        val claim=synchronized(turnActorGate) {
            val attempt=pendingTurn?.takeIf { it.turnId==message.turnId } ?: return@synchronized null
            val recorderClaim=synchronized(recordingGate) {
                val owner=activeRecorder
                val handle=activeHandle?.takeIf { it.turnId==attempt.turnId } ?: owner?.activeHandle()?.takeIf { it.turnId==attempt.turnId }
                if(owner!=null && handle!=null && activeHandle==null)activeHandle=handle
                Triple(owner?.takeIf { handle!=null },recorderEpoch,handle)
            }
            turnActorEpoch++
            pendingTurn=null
            if(activeScriptedAttempt?.turnId==attempt.turnId)activeScriptedAttempt=null
            assistantAudioWasAudible=false
            val outputToken=attempt.replyToken?.let { reply -> outputReplyTokens.entries.firstOrNull { it.value==reply }?.key?.also(outputReplyTokens::remove) }
            ErrorCleanupClaim(attempt,turnActorEpoch,recorderClaim.first,recorderClaim.second,recorderClaim.third,takeCaptureLease(),invalidateOutputFocus(),outputToken,turnTranscripts.remove(attempt.turnId))
        } ?: return

        assistantAudio.discardTurn(claim.attempt.turnId)
        when {
            claim.outputToken!=null -> duplex.abortPlayback(claim.outputToken)
            claim.attempt.replyToken!=null -> duplex.replyCompleted(claim.attempt.replyToken)
            else -> duplex.captureAborted()
        }
        releaseFocusAsync(audioFocus,claim.captureLease);releaseFocusAsync(audioFocus,claim.outputLease)
        claim.recorder?.let { owner ->
            val handle=requireNotNull(claim.handle)
            if(owner.discardAwaitingNow(handle)==null)owner.cancel(handle)
        }

        // A session reset or a replacement turn invalidates this completion. The
        // old handler may finish old media cleanup, but must not touch new state.
        synchronized(turnActorGate) {
            val actorCurrent=turnActorEpoch==claim.actorEpoch && pendingTurn==null
            val recorderCurrent=synchronized(recordingGate) {
                claim.recorder==null || (recorderEpoch==claim.recorderEpoch && activeRecorder===claim.recorder && activeHandle==claim.handle)
            }
            if(!actorCurrent || !recorderCurrent)return
            scriptedBusy.set(false);mutableRetryBusy.value=false
            progress.error(claim.attempt.turnId,message.code)
            val known=message.code in setOf("SCRIPTED_CARD_INVALID","SCRIPTED_ATTEMPT_LIMIT","SCRIPTED_ATTEMPT_CONFLICT","SCRIPTED_ATTEMPT_IN_FLIGHT","PROVIDER_TURN_FAILED","TURN_CHARGE_FAILED","DUPLICATE_RESULT_UNAVAILABLE")
            val restored=if(known) {
                message.scriptedRetryPolicy?.let{retryCard=retryCards.updatePolicy(it)}
                claim.attempt.origin?.let { origin ->
                    val p=message.scriptedRetryPolicy
                    origin.copy(retryCard=if(p!=null&&origin.retryCard?.cardId==p.cardId)origin.retryCard.copy(policy=p) else origin.retryCard)
                } ?: PracticeScreenState.Feedback("ABSTAINED",claim.transcript,"没听清，这一轮没有评分。",retryCard=retryCard)
            } else claim.attempt.origin ?: PracticeReducer.serviceFailure()
            if(mutableState.value==PracticeScreenState.Paused && restored is PracticeScreenState.Feedback)pausedFeedback=restored else setState(restored)
            publishAudioState()
        }
    }
    /** JVM integration seam: drives the same turn actor used by the receive loop. */
    internal fun installPendingForTest(turnId:String,kind:AudioTurnKind,awaiting:Boolean,origin:PracticeScreenState.Feedback?=null,cardId:String?=null,reference:String?=null,durationMs:Long?=if(awaiting)1_000L else null):Long? {
        duplex.close(); check(duplex.beginCapture()); val reply=if(awaiting)duplex.captureStoppedAwaiting() else null
        val p=PendingTurn(turnId,kind,cardId,reference,origin,reply,durationMs);synchronized(turnActorGate){turnActorEpoch++;pendingTurn=p;activeScriptedAttempt=if(kind==AudioTurnKind.SCRIPTED)p else null}
        val busy=kind==AudioTurnKind.SCRIPTED;scriptedBusy.set(busy);mutableRetryBusy.value=busy
        setState(if(awaiting)PracticeScreenState.Awaiting else PracticeScreenState.Recording);publishAudioState();return reply
    }
    internal fun seedRetryCardForTest(cardId:String="card",sequence:Long=1,policy:ScriptedRetryPolicy):RetryCard? { retryCard=retryCards.apply(AudioTurnKind.CONVERSATION,cardId,null,sequence,"I enjoy visiting the park",policy);return retryCard }
    internal suspend fun injectForTest(message:com.fireprogram.speakloop.contract.v1.ServerDialogueMessage) { when(message){is TurnResult->handleTurnResult(message);is DialogueError->handleDialogueError(message);is AssistantAudioChunk->handleAssistantAudioChunk(message);else->Unit} }
    internal fun abortPendingForTest(){val p=synchronized(turnActorGate){pendingTurn}?:return;synchronized(turnActorGate){turnActorEpoch++;pendingTurn=null;activeScriptedAttempt=null};scriptedBusy.set(false);mutableRetryBusy.value=false;restoreAfterAbort(p)}
    internal fun outputStartedForTest(replyToken:Long):Long?=duplex.beginPlayback(HalfDuplexState.Source.ASSISTANT_PCM,replyToken).also{token->if(token!=null)synchronized(turnActorGate){outputReplyTokens[token]=replyToken};publishAudioState()}
    internal fun outputCompletedForTest(token:Long)=completeOutput(token)
    internal fun resetSessionForTest(){
        synchronized(practiceSessionGate){practiceSessionEpoch++;finished=false;activeCaptureLaunch=null}
        val staleStopLease=synchronized(recordingGate){stopInFlight?.takeLease().also{stopInFlight=null}}
        releaseFocusAsync(audioFocus,staleStopLease)
        resetTurnActor()
    }
    /** Test-only session identity seam for persistence-race integration tests. */
    internal fun installLocalSessionForTest(id:String){
        synchronized(practiceSessionGate){practiceSessionEpoch++;finished=false;activeCaptureLaunch=null;localSessionId=id}
    }
    internal fun assemblerTurnForTest()=assistantAudio.activeTurnIdForTest()
    internal fun installRecorderForTest(value:RecordingTurnCoordinator){recorder=value;val handle=value.activeHandle();synchronized(recordingGate){recorderEpoch++;activeRecorder=value;activeHandle=handle;handledRecordingTerminals.clear()}}
    internal fun overrideActiveHandleForTest(value:RecordingHandle?){synchronized(recordingGate){activeHandle=value}}
    internal fun pendingTurnIdForTest()=synchronized(turnActorGate){pendingTurn?.turnId}
    internal fun frozenTopicForTest()=frozenPermissionTopic
    internal fun setScreenForProductTest(value:PracticeScreenState){setState(value)}
    fun playLocalReferenceDemo(){
        if(!localQaEnabled)return
        val text=(mutableState.value as? PracticeScreenState.Feedback)?.referenceText?:return
        val tts=localQaTts?:return
        val token=beginOutput(HalfDuplexState.Source.FAVORITE)?:return
        var result:LocalQaTtsResult=LocalQaTtsResult.Unavailable
        val permitted=duplex.startPlaybackIfCurrent(token){result=tts.speak(text,token){completeOutput(token)}}
        if(!permitted||result!=LocalQaTtsResult.Started)completeOutput(token)
    }
    private fun speakLocalQa(text:String,replyToken:Long) {
        val token=beginOutput(HalfDuplexState.Source.DEVICE_TTS,replyToken) ?: return
        val tts=localQaTts ?: run { completeOutput(token); return }
        var result:LocalQaTtsResult=LocalQaTtsResult.Unavailable
        val permitted=duplex.startPlaybackIfCurrent(token) { result=tts.speak(text,token) { completeOutput(token) } }
        if(!permitted || result!=LocalQaTtsResult.Started) completeOutput(token)
    }
    override fun onCleared() {
        // Physical release is synchronous; protocol cleanup is bounded and detached from the cancelled session child.
        stopSelfRecording(); recorder?.discardLocalNow(); mutableRawAudio.value=RawAudioUi()
        val stopLease=synchronized(recordingGate){stopInFlight?.takeLease()}
        duplex.close(); releaseFocusAsync(audioFocus,invalidateOutputFocus()); releaseFocusAsync(audioFocus,stopLease); releaseFocusAsync(audioFocus,takeCaptureLease()); audioFocus?.let { port -> focusCleanupScope.launch { port.abandonAll() } }; mutableActiveFavoriteId.value=null; publishAudioState(); assistantAudio.clear()
        val closing = ready
        closing?.let { current -> SessionCleanup(CoroutineScope(SupervisorJob() + Dispatchers.IO), { configuredGateway?.close(current.session) }, { current.channel.close() }).launch() }
        receiveJob?.cancel(); recorderStateJob?.cancel(); tickerJob?.cancel(); sessionJob?.cancel(); super.onCleared()
    }
}

/** Cleanup deliberately isolates server close from socket close: a hung HTTP close cannot retain media. */
internal class SessionCleanup(
    private val scope: CoroutineScope,
    private val closeServer: suspend () -> Unit,
    private val closeChannel: suspend () -> Unit,
    private val timeoutMs: Long = 2_000,
) {
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)
    fun launch(): Job? {
        if (!started.compareAndSet(false, true)) return null
        return scope.launch {
            try { withTimeoutOrNull(timeoutMs) { runCatching { closeServer() } } }
            finally { withTimeoutOrNull(timeoutMs) { runCatching { closeChannel() } } }
        }
    }
}
private fun PracticeScreenState.isTimerActive() = this == PracticeScreenState.ReadyToSpeak || this == PracticeScreenState.Recording || this is PracticeScreenState.Feedback
internal class RetryCardReducer {
    private var latestConversationSequence=Long.MIN_VALUE
    var card:RetryCard?=null; private set
    fun apply(kind:AudioTurnKind,turnId:String,sourceCardId:String?,sequence:Long,suggested:String?,policy:ScriptedRetryPolicy?):RetryCard? {
        when(kind) {
            AudioTurnKind.CONVERSATION -> if(sequence>latestConversationSequence && suggested.isPracticeReference() && policy?.cardId==turnId) {
                latestConversationSequence=sequence; card=RetryCard(turnId,suggested!!,sequence,sequence,policy)
            }
            AudioTurnKind.SCRIPTED -> { val current=card; if(current!=null && sourceCardId==current.cardId && policy?.cardId==current.cardId && sequence>current.lastPolicySequence) card=current.copy(lastPolicySequence=sequence,policy=policy) }
            else -> Unit
        }
        return card
    }
    fun updatePolicy(policy:ScriptedRetryPolicy):RetryCard? { val current=card; if(current!=null && current.cardId==policy.cardId) card=current.copy(policy=policy); return card }
    fun reset(){latestConversationSequence=Long.MIN_VALUE;card=null}
}
