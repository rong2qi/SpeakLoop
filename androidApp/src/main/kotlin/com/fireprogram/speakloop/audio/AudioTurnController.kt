package com.fireprogram.speakloop.audio

interface AudioSource { fun start(); fun readFrame(): ByteArray; fun stopAndRelease() }
fun interface AbortCallback { fun onAbort() }
class AudioTurnController(private val source: AudioSource, private val onAbort: AbortCallback = AbortCallback {}) {
    private var resumed = false; private var active = false
    fun onResumed() { resumed = true }
    fun onPausedOrFocusLostOrError() { resumed = false; abort() }
    fun userStart(permissionGranted: Boolean, userGesture: Boolean) {
        check(resumed && permissionGranted && userGesture && !active)
        try { source.start(); active = true } catch (error: Throwable) { safeRelease(); throw error }
    }
    fun nextFrame(): ByteArray {
        check(active)
        return try { source.readFrame().also { require(it.size == 3200) } } catch (error: Throwable) { abort(); throw error }
    }
    fun stop() { if (active) source.stopAndRelease(); active = false }
    fun cancel() = abort()
    private fun abort() { if (active) { safeRelease(); onAbort.onAbort() }; active = false }
    private fun safeRelease() { try { source.stopAndRelease() } finally { active = false } }
}
