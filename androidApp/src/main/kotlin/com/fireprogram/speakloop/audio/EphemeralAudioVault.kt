package com.fireprogram.speakloop.audio

import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

fun interface CancelableExpiry { fun cancel() }
fun interface ExpiryScheduler { fun schedule(delayMs: Long, action: () -> Unit): CancelableExpiry }

/** Memory-only PCM vault. Every borrowed snapshot is also zeroized at the original first-byte TTL. */
class EphemeralAudioVault(
    private val clock: Clock,
    private val expiryScheduler: ExpiryScheduler = daemonExpiryScheduler,
    /** Called after (never while holding) the vault lock. */
    private val onExpired: ((ClipHandle) -> Unit)? = null,
) {
    private val lock = Any(); private val frames = mutableListOf<Frame>(); private val borrowed = mutableSetOf<Snapshot>()
    private var completed = false; private var lastCapturedAtMs = Long.MIN_VALUE; private var expiry: CancelableExpiry? = null; private var committedSha:String?=null
    private var clipGeneration = 0L
    /** Identity is deliberately separate from a turn id: an old TTL callback can only revoke this clip. */
    @ConsistentCopyVisibility
    data class ClipHandle internal constructor(val generation: Long)
    fun append(pcm: ByteArray, capturedAtMs: Long = clock.nowMs()) = synchronized(lock) {
        purgeLocked(); check(!completed) { "Capture is complete" }; require(pcm.size == FRAME_BYTES); require(capturedAtMs >= lastCapturedAtMs); require(frames.size < MAX_FRAMES)
        frames += Frame(pcm.copyOf(), capturedAtMs); lastCapturedAtMs = capturedAtMs
        if (frames.size == 1) {
            val clip = ++clipGeneration
            val delay=(capturedAtMs + TTL_MS - clock.nowMs()).coerceAtLeast(0)
            expiry = expiryScheduler.schedule(delay) {
                val expired = synchronized(lock) { if (clip == clipGeneration && frames.isNotEmpty()) { clearLocked(); ClipHandle(clip) } else null }
                expired?.let { onExpired?.invoke(it) }
            }
        }
    }
    fun complete(durationMs: Long, sha256:String?=null): Snapshot { var expired:ClipHandle?=null; val result=synchronized(lock) { expired=purgeLocked(); require(!completed); require(frames.isNotEmpty() && durationMs == frames.size * FRAME_DURATION_MS); completed = true; committedSha=sha256; borrowLocked(durationMs) }; expired?.let { onExpired?.invoke(it) };return result }
    fun snapshot(): Snapshot? { var expired:ClipHandle?=null; val result=synchronized(lock) { expired=purgeLocked(); if (completed && frames.isNotEmpty()) borrowLocked(frames.size * FRAME_DURATION_MS) else null };expired?.let { onExpired?.invoke(it) };return result }
    fun poll(): Snapshot? = snapshot()
    fun isAvailable(): Boolean { var expired:ClipHandle?=null;val result=synchronized(lock){expired=purgeLocked();completed&&frames.isNotEmpty()};expired?.let { onExpired?.invoke(it) };return result }
    fun remainingMs(): Long { var expired:ClipHandle?=null;val result=synchronized(lock){expired=purgeLocked();frames.firstOrNull()?.let { (it.capturedAtMs + TTL_MS - clock.nowMs()).coerceAtLeast(0) } ?: 0L};expired?.let { onExpired?.invoke(it) };return result }
    fun clear() = synchronized(lock) { clearLocked() }; fun cancel() = clear(); fun finish() = clear()
    /** Linearization point for favourite persistence: after this wins raw PCM is gone. */
    fun claimFavorite(snapshot:Snapshot, expectedSha:String):Boolean { var expired:ClipHandle?=null;val claimed=synchronized(lock) { expired=purgeLocked(); if(!snapshot.isUsable() || committedSha != expectedSha) false else { clearLocked(); true } };expired?.let { onExpired?.invoke(it) };return claimed }
    private fun borrowLocked(duration: Long): Snapshot {
        val generationAtBorrow = clipGeneration
        val snapshot = Snapshot(ClipHandle(generationAtBorrow), frames.map { it.pcm.copyOf() }, duration,
            isCurrent = { synchronized(lock) { generationAtBorrow == clipGeneration && frames.isNotEmpty() && clock.nowMs() < frames.first().capturedAtMs + TTL_MS } },
            release = { released -> synchronized(lock) { borrowed.remove(released) } })
        borrowed += snapshot; return snapshot
    }
    private fun purgeLocked():ClipHandle? { return if (frames.any { clock.nowMs() >= it.capturedAtMs + TTL_MS }) { val handle=ClipHandle(clipGeneration); clearLocked(); handle } else null }
    private fun clearLocked() {
        expiry?.cancel(); expiry = null; frames.forEach { it.pcm.fill(0) }; frames.clear()
        borrowed.toList().forEach { it.zeroizeFromOwner() }; borrowed.clear(); completed = false; committedSha=null; lastCapturedAtMs = Long.MIN_VALUE
    }
    internal fun borrowedCountForTest(): Int = synchronized(lock) { borrowed.size }
    class Snapshot internal constructor(
        val clip: ClipHandle,
        internal val frames: List<ByteArray>, val durationMs: Long,
        private val isCurrent: () -> Boolean,
        private val release: (Snapshot) -> Unit,
    ) : AutoCloseable {
        @Volatile private var closed = false
        override fun close() { if (!closed) { closed = true; frames.forEach { it.fill(0) }; release(this) } }
        internal fun zeroizeFromOwner() { if (!closed) { closed = true; frames.forEach { it.fill(0) } } }
        /** A snapshot must be checked before every irreversible byte write. */
        fun isUsable(): Boolean = !closed && isCurrent()
    }
    private data class Frame(val pcm: ByteArray, val capturedAtMs: Long)
    companion object { const val FRAME_BYTES = 3_200; const val FRAME_DURATION_MS = 100L; const val MAX_FRAMES = 200; const val TTL_MS = 20_000L }
}

private val daemonExpiryScheduler = ExpiryScheduler { delayMs, action ->
    val future = scheduler.schedule(action, delayMs, TimeUnit.MILLISECONDS)
    CancelableExpiry { future.cancel(false) }
}
private val scheduler = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "speakloop-pcm-ttl").apply { isDaemon = true } }
