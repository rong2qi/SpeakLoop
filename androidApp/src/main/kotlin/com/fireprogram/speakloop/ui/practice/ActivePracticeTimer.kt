package com.fireprogram.speakloop.ui.practice

enum class PracticeGate { WARMUP, CONVERSATION, REVIEW, FINISHED }
data class PracticeClockUi(val elapsedMs: Long, val remainingMs: Long, val gate: PracticeGate) {
    val phaseLabelZh:String get()=when(gate){
        PracticeGate.WARMUP -> "热身 · 1 分钟"
        PracticeGate.CONVERSATION -> "自由对话 · 10 分钟"
        PracticeGate.REVIEW -> "回顾 · 4 分钟"
        PracticeGate.FINISHED -> "已完成 · 15 分钟"
    }
}
data class PracticePhaseDurations(val warmupMs:Long,val conversationMs:Long,val reviewMs:Long)
fun PracticeClockUi.phaseDurations():PracticePhaseDurations {
    val bounded=elapsedMs.coerceIn(0,900_000)
    val warmup=bounded.coerceAtMost(60_000)
    val conversation=(bounded-60_000).coerceIn(0,600_000)
    val review=(bounded-660_000).coerceIn(0,240_000)
    return PracticePhaseDurations(warmup,conversation,review)
}

/** Monotonic timer. Call [advance] before switching active/inactive state. */
class ActivePracticeTimer(private val limitMs: Long = 900_000L) {
    private var lastMs: Long? = null
    private var lastIntervalWasActive = false
    private var elapsedMs = 0L
    fun advance(nowMs: Long, active: Boolean): PracticeClockUi {
        val previous = lastMs
        if (previous != null && lastIntervalWasActive) elapsedMs = (elapsedMs + (nowMs - previous).coerceAtLeast(0)).coerceAtMost(limitMs)
        lastMs = nowMs
        lastIntervalWasActive = active
        return ui()
    }
    fun tick(nowMs: Long, active: Boolean): Long = advance(nowMs, active).elapsedMs
    fun ui() = PracticeClockUi(elapsedMs, (limitMs - elapsedMs).coerceAtLeast(0), when {
        elapsedMs >= limitMs -> PracticeGate.FINISHED
        elapsedMs < 60_000 -> PracticeGate.WARMUP
        elapsedMs < 660_000 -> PracticeGate.CONVERSATION
        else -> PracticeGate.REVIEW
    })
    fun seconds() = elapsedMs / 1_000
    fun finished() = elapsedMs >= limitMs
    fun reset() { lastMs = null; elapsedMs = 0; lastIntervalWasActive = false }
}
