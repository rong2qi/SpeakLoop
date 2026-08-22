package com.fireprogram.speakloop.audio

import com.fireprogram.speakloop.contract.v1.AudioTurnReady
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

/**
 * Session-scoped rendezvous used by the sole websocket receiver.  Capture code
 * never reads the socket; a stale ready is intentionally inert.
 */
class TurnReadyRegistry {
    private data class Key(val turnId: String, val generation: Long)
    private val waiters = ConcurrentHashMap<Key, CompletableDeferred<AudioTurnReady>>()

    fun register(turnId: String, generation: Long): CompletableDeferred<AudioTurnReady> {
        val key = Key(turnId, generation)
        val waiter = CompletableDeferred<AudioTurnReady>()
        check(waiters.putIfAbsent(key, waiter) == null) { "duplicate ready waiter" }
        return waiter
    }

    fun complete(message: AudioTurnReady): Boolean =
        waiters.remove(Key(message.turnId, message.captureGeneration))?.complete(message) == true

    fun cancel(turnId: String, generation: Long) {
        waiters.remove(Key(turnId, generation))?.cancel()
    }

    fun cancelAll() {
        val copy = waiters.values.toList()
        waiters.clear()
        copy.forEach { it.cancel() }
    }
}
