package com.fireprogram.speakloop.audio

import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.network.PracticeChannel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

enum class RecordingState { IDLE, STARTING, CAPTURING, COMMIT_STOPPING, AWAITING_RESULT, FEEDBACK_RETAINED, EXPIRED }
data class RecordingSnapshot(val turnId: String, val durationMs: Long, val clip: EphemeralAudioVault.ClipHandle)
data class RecordingHandle(val generation:Long, val turnId:String)
/** Lossless terminal stream: callers must not infer a terminal transition from a conflated state. */
sealed interface RecordingTerminal {
    val generation:Long; val turnId:String
    data class Awaiting(override val generation:Long, override val turnId:String, val manual:Boolean,val durationMs:Long):RecordingTerminal
    data class Aborted(override val generation:Long, override val turnId:String, val zeroFrames:Boolean):RecordingTerminal
    data class Failed(override val generation:Long, override val turnId:String):RecordingTerminal
}

/**
 * Single-turn actor. [frameGate] serializes an in-flight audio send with terminal decisions;
 * [physicalGate] is the small synchronous lifecycle/microphone gate and never covers network.
 */
class RecordingTurnCoordinator(private val channel: PracticeChannel, private val source: AudioSource, private val scope: CoroutineScope, private val clock: Clock, vault: EphemeralAudioVault? = null, private val captureDispatcher: CoroutineDispatcher = Dispatchers.IO, private val favoriteWorkDispatcher: CoroutineDispatcher = Dispatchers.Default, private val requireTurnReady:Boolean = false) {
    private val stateGate = Any(); private val frameGate = Mutex(); private val physicalGate = Any()
    private val activeGeneration = AtomicLong(NO_GENERATION)
    private var micStarted = false; private var state = RecordingState.IDLE; private var generation = 0L; private var id: String? = null; private var capture: Job? = null
    private var frames = 0; private var digest: MessageDigest? = null; private var terminal: Terminal? = null
    private var committedSha:String?=null
    @Volatile private var feedbackExpiryListener:((EphemeralAudioVault.ClipHandle)->Unit)?=null
    private val vault = vault ?: EphemeralAudioVault(clock, onExpired = { handle -> expireFeedbackClip(handle) })
    private val _states = MutableStateFlow(RecordingState.IDLE); val states: StateFlow<RecordingState> = _states
    private val terminalChannel=Channel<RecordingTerminal>(Channel.UNLIMITED)
    val terminals:Flow<RecordingTerminal> = terminalChannel.receiveAsFlow()
    private var latestTerminal:RecordingTerminal?=null
    private val readyRegistry=TurnReadyRegistry()
    private fun terminal(event:RecordingTerminal) { latestTerminal=event; check(terminalChannel.trySend(event).isSuccess) }
    suspend fun latestOutcome():RecordingTerminal?=synchronized(stateGate) { latestTerminal }
    fun activeHandle():RecordingHandle?=synchronized(stateGate) { id?.let { RecordingHandle(generation,it) } }

    suspend fun start(permission: Boolean, userGesture: Boolean, foreground: Boolean, focused: Boolean, kind: AudioTurnKind, reference: String? = null, scriptedRetry: ScriptedRetryContext? = null, onStarted:(RecordingHandle)->Unit = {}): Boolean {
        if (!permission || !userGesture || !foreground || !focused) return false
        val ticket = synchronized(stateGate) {
            if (state == RecordingState.FEEDBACK_RETAINED || state == RecordingState.EXPIRED) { vault.clear(); resetLocked() }
            if (state != RecordingState.IDLE) null else Ticket(++generation, UUID.randomUUID().toString()).also { t ->
                state = RecordingState.STARTING; _states.value = state; id = t.id; frames = 0; committedSha=null; digest = MessageDigest.getInstance("SHA-256"); terminal = null; latestTerminal=null; activeGeneration.set(t.generation)
            }
        } ?: return false
        val waiter=if(requireTurnReady) readyRegistry.register(ticket.id,ticket.generation) else null
        try { channel.send(AudioTurnStart(turnId = ticket.id, captureGeneration=ticket.generation, kind = kind, referenceText = reference, scriptedRetry = scriptedRetry)) } catch (_: Throwable) { waiter?.cancel(); resetIfCurrent(ticket, failed=true); return false }
        if(waiter!=null) {
            val ready=withTimeoutOrNull(TIMEOUT_MS){waiter.await()}
            // captureDeadlineEpochMs is server wall-clock time. Android uses a
            // monotonic clock, so only the relative lease may cross this boundary.
            if(ready==null || ready.captureLeaseMs<=0L || !isCurrent(ticket,RecordingState.STARTING)) { readyRegistry.cancel(ticket.id,ticket.generation); cancelAndReset(ticket,false); return false }
        }
        if (!startMicIfStillActive(ticket)) { cancelAndReset(ticket, false); return false }
        val launched = synchronized(stateGate) { if (currentLocked(ticket, RecordingState.STARTING)) { state = RecordingState.CAPTURING; _states.value = state; true } else false }
        if (!launched) { stopMicNow(); cancelAndReset(ticket, false); return false }
        try { onStarted(RecordingHandle(ticket.generation,ticket.id)) }
        catch(_:Throwable) { stopMicNow(); cancelAndReset(ticket,false); return false }
        val job = try { scope.launch(captureDispatcher) { captureLoop(ticket) } } catch(_:Throwable) { cancelAndReset(ticket,false); return false }
        synchronized(stateGate) { if (currentLocked(ticket, RecordingState.CAPTURING)) capture = job else job.cancel() }
        if(job.isCancelled) { cancelAndReset(ticket,false); return false }
        return true
    }
    /** Called only by the session's single websocket receive actor. */
    fun acceptTurnReady(message:AudioTurnReady):Boolean=readyRegistry.complete(message)

    private fun startMicIfStillActive(ticket: Ticket): Boolean = synchronized(physicalGate) {
        if (activeGeneration.get() != ticket.generation) return@synchronized false
        try {
            source.start(); micStarted = true
            if (activeGeneration.get() != ticket.generation) { source.stopAndRelease(); micStarted = false; false } else true
        } catch (_: Throwable) { micStarted = false; false }
    }
    private fun stopMicNow() = synchronized(physicalGate) { if (micStarted) { micStarted = false; runCatching { source.stopAndRelease() } } }

    private suspend fun captureLoop(ticket: Ticket) {
        try {
            while (isCurrent(ticket, RecordingState.CAPTURING) && activeGeneration.get() == ticket.generation) {
                // Take the conservative timestamp *before* a blocking AudioRecord read.
                // That makes every byte read during the call subject to this exact deadline.
                val capturedAtMs = clock.nowMs()
                val frame = source.readFrame()
                val auto = try { frameGate.withLock {
                    if (!isCurrent(ticket, RecordingState.CAPTURING) || activeGeneration.get() != ticket.generation) return@withLock false
                    // Register and arm TTL before the first network suspension. The vault owns
                    // its own zeroizable copy; the source buffer is wiped in finally below.
                    vault.append(frame, capturedAtMs)
                    // This is an *absolute* raw-audio lease, anchored before the
                    // potentially blocking read.  Do not accidentally grant a new
                    // 20s window after read/append has already consumed part of it.
                    val remainingBeforeSend = (capturedAtMs + EphemeralAudioVault.TTL_MS - clock.nowMs())
                    if (remainingBeforeSend <= 0L) throw IllegalStateException("PCM TTL expired before send")
                    withTimeout(remainingBeforeSend) { channel.sendAudioFrame(frame) }
                    // A normal stop cannot interleave this send; a lifecycle loss invalidates and will cancel it.
                    if (activeGeneration.get() != ticket.generation) return@withLock false
                    synchronized(stateGate) {
                        if (!currentLocked(ticket, RecordingState.CAPTURING)) false else {
                            if(clock.nowMs() >= capturedAtMs + EphemeralAudioVault.TTL_MS) throw IllegalStateException("PCM TTL expired during send") else { requireNotNull(digest).update(frame); frames++
                            if (frames == MAX_FRAMES) { state = RecordingState.COMMIT_STOPPING; _states.value = state; true } else false }
                        }
                    }
                } } finally { frame.fill(0) }
                if (auto) { stopMicNow(); commit(ticket, manual=false); return }
            }
        } catch (_: CancellationException) {
            // A bounded frame send has its own timeout.  It is not an Activity
            // cancellation, and must still send the ordinary terminal cancel and
            // wipe the vault.  External lifecycle cancellation has already fenced
            // this ticket, so this branch is inert in that case.
            if (isCurrent(ticket, RecordingState.CAPTURING)) cancelAndReset(ticket, false)
        }
        catch (_: Throwable) { cancelAndReset(ticket, false) }
    }

    suspend fun stop(commit: Boolean = true): Boolean {
        val ticket = frameGate.withLock { synchronized(stateGate) { if (state == RecordingState.CAPTURING) Ticket(generation, requireNotNull(id)).also { state = RecordingState.COMMIT_STOPPING; _states.value = state } else null } } ?: return false
        stopMicNow(); awaitCapture(ticket)
        return if (commit) commit(ticket, manual=true) else { cancelAndReset(ticket, false); false }
    }
    private suspend fun commit(ticket: Ticket, manual:Boolean): Boolean {
        val plan = synchronized(stateGate) {
            if (!currentLocked(ticket, RecordingState.COMMIT_STOPPING) || terminal != null || frames == 0 || activeGeneration.get() != ticket.generation) null
            else Commit(ticket.id, frames * 100L, requireNotNull(digest).digest().toHex()).also { terminal = Terminal.COMMIT_SENT }
        } ?: run { cancelAndReset(ticket, false); return false }
        val snapshot = runCatching { vault.complete(plan.duration, plan.sha) }.getOrElse { resetIfCurrent(ticket, failed=true); return false }
        return try {
            channel.send(AudioTurnCommit(turnId = plan.id, sha256 = plan.sha, durationMs = plan.duration))
            synchronized(stateGate) { if (currentLocked(ticket, RecordingState.COMMIT_STOPPING) && terminal == Terminal.COMMIT_SENT) { committedSha=plan.sha; state = RecordingState.AWAITING_RESULT; _states.value = state; capture = null; terminal(RecordingTerminal.Awaiting(ticket.generation,ticket.id,manual,plan.duration)) } }
            true
        } catch (_: Throwable) { resetIfCurrent(ticket, failed=true); false } finally { snapshot.close() }
    }

    suspend fun cancel() { val ticket = synchronized(stateGate) { id?.let { Ticket(generation, it) } }; if (ticket != null) cancelAndReset(ticket, true) }
    /** Exact cancellation used by a higher-level actor after it detached this handle. */
    suspend fun cancel(handle:RecordingHandle) = cancelAndReset(Ticket(handle.generation,handle.turnId), true)
    suspend fun onPauseOrFocusLoss() { discardLocalNow() ?: cancel() }; suspend fun onPermissionRevoked() { discardLocalNow() ?: cancel() }
    /** May be called from Activity callbacks. It invalidates pending STARTING before returning. */
    fun emergencyStopNow() {
        activeGeneration.set(NO_GENERATION)
        stopMicNow()
        // Qualify the receiver: an unqualified cancel() inside a launch block would
        // cancel that cleanup coroutine itself instead of cancelling this turn.
        scope.launch(start = CoroutineStart.UNDISPATCHED) { this@RecordingTurnCoordinator.cancel() }
    }
    /** A committed turn needs no protocol cancel; lifecycle loss only discards its local plaintext. */
    fun discardAwaitingNow(handle:RecordingHandle?=null): RecordingTerminal.Aborted? = synchronized(stateGate) {
        if(handle!=null && (generation!=handle.generation || id!=handle.turnId)) return@synchronized null
        if (state != RecordingState.AWAITING_RESULT && !(state==RecordingState.COMMIT_STOPPING && terminal==Terminal.COMMIT_SENT)) return@synchronized null
        val event=RecordingTerminal.Aborted(generation,requireNotNull(id),zeroFrames=false)
        activeGeneration.set(NO_GENERATION); vault.clear(); terminal(event); resetLocked(); event
    }
    /**
     * Synchronous, local-only teardown used when the enclosing session is ending.
     * The generation fence and state reset happen atomically before the microphone
     * is released, so an old capture can neither append nor cancel a replacement.
     * No CancelAudioTurn is sent because the channel is closed immediately after.
     */
    fun discardLocalNow(handle:RecordingHandle?=null):RecordingTerminal.Aborted? {
        val claim=synchronized(stateGate) {
            val currentId=id ?: return@synchronized null
            if(handle!=null && (generation!=handle.generation || currentId!=handle.turnId))return@synchronized null
            if(state==RecordingState.IDLE || terminal==Terminal.LOCAL_DISCARDED)return@synchronized null
            val event=RecordingTerminal.Aborted(generation,currentId,frames==0)
            activeGeneration.compareAndSet(generation,NO_GENERATION)
            terminal=Terminal.LOCAL_DISCARDED
            val captureJob=capture
            vault.clear()
            terminal(event)
            resetLocked()
            LocalDiscard(captureJob,event)
        } ?: return null
        stopMicNow()
        claim.capture?.cancel()
        return claim.event
    }
    suspend fun onResultCompleted(turnId: String?) { if (turnId == null) return; synchronized(stateGate) { if (state == RecordingState.AWAITING_RESULT && id == turnId) { state=RecordingState.FEEDBACK_RETAINED; _states.value=state } } }
    fun favorite(): RecordingSnapshot? = synchronized(stateGate) { if (state != RecordingState.AWAITING_RESULT && state != RecordingState.FEEDBACK_RETAINED) null else vault.snapshot()?.use { RecordingSnapshot(requireNotNull(id), it.durationMs, it.clip) } }
    suspend fun saveFavorite(store: EncryptedFavoriteAudioStore, favoriteId: String, expectedClip: EphemeralAudioVault.ClipHandle?=null): File? {
        val snapshot = synchronized(stateGate) { if (state == RecordingState.AWAITING_RESULT || state == RecordingState.FEEDBACK_RETAINED) vault.snapshot() else null } ?: return null
        if(expectedClip!=null && snapshot.clip!=expectedClip) { snapshot.close(); return null }
        val sha=synchronized(stateGate) { committedSha } ?: return null
        return try {
            // Raw PCM is read only into an authenticated in-memory candidate.  The
            // vault claim is the sole point at which plaintext may be discarded and
            // ciphertext may be allowed to reach disk.
            val candidate=withContext(favoriteWorkDispatcher) { store.prepareCandidate(favoriteId,snapshot,sha) }
            try { if(!vault.claimFavorite(snapshot,sha)) null else withContext(favoriteWorkDispatcher) { store.commitCandidate(favoriteId,candidate) } }
            finally { candidate.fill(0) }
        } catch (_: Throwable) { null } finally { snapshot.close() }
    }
    fun feedbackAudioAvailable():Boolean = vault.isAvailable()
    fun feedbackAudioRemainingMs():Long = vault.remainingMs()
    fun borrowFeedbackAudio():EphemeralAudioVault.Snapshot? = synchronized(stateGate) { if(state==RecordingState.FEEDBACK_RETAINED || state==RecordingState.AWAITING_RESULT) vault.snapshot() else null }
    /** Synchronous local deletion used by skip/continue/lifecycle before UI changes. */
    fun discardFeedbackNow():Boolean = synchronized(stateGate) { if(state==RecordingState.FEEDBACK_RETAINED || state==RecordingState.EXPIRED) { vault.clear(); resetLocked(); true } else false }
    fun setFeedbackExpiryListener(listener:((EphemeralAudioVault.ClipHandle)->Unit)?) { feedbackExpiryListener=listener }
    private fun expireFeedbackClip(handle:EphemeralAudioVault.ClipHandle) { val changed=synchronized(stateGate) { if(state==RecordingState.FEEDBACK_RETAINED || state==RecordingState.AWAITING_RESULT) { state=RecordingState.EXPIRED; _states.value=state; true } else false }; if(changed) feedbackExpiryListener?.invoke(handle) }
    suspend fun currentState(): RecordingState = synchronized(stateGate) { state }

    private suspend fun cancelAndReset(ticket: Ticket, waitCapture: Boolean) {
        readyRegistry.cancel(ticket.id,ticket.generation)
        // zeroFrames is part of the same terminal claim as CANCEL_SENT. An append
        // either wins this lock first and is counted, or loses and is discarded.
        val claimedZeroFrames = synchronized(stateGate) {
            if (!sameLocked(ticket) || terminal != null) null else (frames==0).also {
                terminal = Terminal.CANCEL_SENT; activeGeneration.compareAndSet(ticket.generation, NO_GENERATION); state = RecordingState.COMMIT_STOPPING; _states.value = state
            }
        } ?: return
        stopMicNow()
        val captureToJoin = if (waitCapture) cancelCapture(ticket) else null
        // Do not make the protocol cancel wait for join: a capture may be suspended in
        // back-pressure. Cancellation is requested first, then the control cancel is sent.
        withTimeoutOrNull(TIMEOUT_MS) { runCatching { channel.send(CancelAudioTurn(turnId = ticket.id)) } }
        synchronized(stateGate) { if (sameLocked(ticket) && terminal == Terminal.CANCEL_SENT) { vault.clear(); terminal(RecordingTerminal.Aborted(ticket.generation,ticket.id,claimedZeroFrames)); resetLocked() } }
        captureToJoin?.let { job -> if (job != currentCoroutineContext()[Job]) withTimeoutOrNull(TIMEOUT_MS) { job.join() } }
    }
    private suspend fun cancelCapture(ticket: Ticket): Job? = synchronized(stateGate) { if (sameLocked(ticket)) capture else null }?.also { it.cancel() }
    private suspend fun awaitCapture(ticket: Ticket) { val job = cancelCapture(ticket) ?: return; if (job != currentCoroutineContext()[Job]) withTimeoutOrNull(TIMEOUT_MS) { job.join() } }
    private suspend fun resetIfCurrent(ticket: Ticket, failed:Boolean=false) { readyRegistry.cancel(ticket.id,ticket.generation); synchronized(stateGate) { if (sameLocked(ticket)) { activeGeneration.compareAndSet(ticket.generation, NO_GENERATION); vault.clear(); if(failed) terminal(RecordingTerminal.Failed(ticket.generation,ticket.id)); resetLocked() } } }
    private suspend fun isCurrent(ticket: Ticket, expected: RecordingState) = synchronized(stateGate) { currentLocked(ticket, expected) }
    private fun sameLocked(ticket: Ticket) = generation == ticket.generation && id == ticket.id
    private fun currentLocked(ticket: Ticket, expected: RecordingState) = sameLocked(ticket) && state == expected
    private fun resetLocked() { state = RecordingState.IDLE; _states.value = state; id = null; capture = null; frames = 0; committedSha=null; digest = null; terminal = null }
    private data class Ticket(val generation: Long, val id: String); private data class Commit(val id: String, val duration: Long, val sha: String);private data class LocalDiscard(val capture:Job?,val event:RecordingTerminal.Aborted); private enum class Terminal { COMMIT_SENT, CANCEL_SENT, LOCAL_DISCARDED }
    private companion object { const val MAX_FRAMES = 120; const val TIMEOUT_MS = 2_000L; const val NO_GENERATION = Long.MIN_VALUE }
}
private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
