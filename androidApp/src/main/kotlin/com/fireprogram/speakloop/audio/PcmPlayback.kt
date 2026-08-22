package com.fireprogram.speakloop.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.atomic.AtomicBoolean
import java.util.Base64
import com.fireprogram.speakloop.contract.v1.AssistantAudioChunk

/** Narrow port so playback policy is JVM-testable without an Android AudioTrack. */
interface PcmSink : AutoCloseable {
    fun start()
    /** Returns bytes accepted; zero means no progress. */
    fun write(pcm: ByteArray, offset: Int, length: Int): Int
    /** Waits until all submitted PCM frames have reached the device. Returns false on interruption. */
    fun awaitPlayed(totalFrames: Int, timeoutMs: Long): Boolean
    fun stop()
    override fun close()
}

class PcmPlayer(private val sinkFactory: (Int) -> PcmSink, private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    internal class Run(val sink:PcmSink) { val stopped=AtomicBoolean(false) }
    /** Exact-run stop capability. It cannot affect a later output generation. */
    class PlaybackControl internal constructor(private val run:Run) {
        /** stop + close is intentional: a TTL revocation must also release AudioTrack. */
        fun stop() { run.stopped.set(true); runCatching { run.sink.stop() }; runCatching { run.sink.close() } }
    }
    @Volatile private var activeRun:Run?=null
    /** Blocking by design: caller owns a worker coroutine. No audio is retained after return. */
    fun play(
        pcm: SensitivePcm,
        sampleRateHz: Int,
        maxStalls: Int = 8,
        timeoutMs: Long = 2_000,
        /** Must start the physical sink only while the caller's half-duplex permit is current. */
        startWithPermit: (PcmSink) -> Boolean = { sink -> sink.start(); true },
        onRunStarted: (PlaybackControl) -> Unit = {},
        /** Clip lease check; false means do not submit another raw byte. */
        mayContinue: () -> Boolean = { true },
    ) {
        require(sampleRateHz == 16_000 || sampleRateHz == 24_000) { "Unsupported PCM sample rate" }
        require(pcm.size in 2..MAX_PLAYBACK_PCM_BYTES && pcm.size % 2 == 0) { "Invalid PCM" }
        sinkFactory(sampleRateHz).use { sink ->
            val run=Run(sink)
            activeRun=run
            try {
            onRunStarted(PlaybackControl(run))
            if(!startWithPermit(sink) || run.stopped.get()) return
            var offset=0; var stalls=0; val deadline=elapsedMs()+timeoutMs
            while(offset<pcm.size && !run.stopped.get() && mayContinue()) {
                val wrote=sink.write(pcm.bytes,offset,minOf(FRAME_WRITE_BYTES,pcm.size-offset))
                when {
                    wrote > 0 && wrote <= pcm.size-offset -> { offset+=wrote; stalls=0 }
                    wrote == 0 && (++stalls > maxStalls || elapsedMs() >= deadline) -> throw IllegalStateException("PCM output timed out")
                    wrote < 0 || wrote > pcm.size-offset -> throw IllegalStateException("PCM output failed")
                }
            }
            val frames=pcm.size/2; val renderTimeout=(frames*1_000L/sampleRateHz+2_000L).coerceAtLeast(2_000L)
            if(!run.stopped.get() && mayContinue() && !sink.awaitPlayed(frames,renderTimeout)) throw IllegalStateException("PCM playback interrupted or timed out")
            } finally { runCatching { sink.stop() }; if(activeRun===run) activeRun=null }
        }
    }
    /**
     * Plays vault-borrowed frames directly.  No flattened raw-audio copy is ever
     * created; the owner can zeroize every frame and revoke this exact run at TTL.
     */
    fun playBorrowed(
        snapshot: EphemeralAudioVault.Snapshot,
        sampleRateHz: Int,
        absoluteDeadlineMs: Long,
        startWithPermit: (PcmSink) -> Boolean = { it.start(); true },
        onRunStarted: (PlaybackControl) -> Unit = {},
    ) {
        require(sampleRateHz == 16_000 || sampleRateHz == 24_000)
        sinkFactory(sampleRateHz).use { sink ->
            val run=Run(sink); activeRun=run
            try {
                onRunStarted(PlaybackControl(run))
                if(!startWithPermit(sink) || run.stopped.get()) return
                for(frame in snapshot.frames) {
                    var offset=0
                    while(offset<frame.size) {
                        if(run.stopped.get() || !snapshot.isUsable() || elapsedMs() >= absoluteDeadlineMs) return
                        val wrote=sink.write(frame,offset,minOf(FRAME_WRITE_BYTES,frame.size-offset))
                        if(wrote<=0 || wrote>frame.size-offset) throw IllegalStateException("PCM output failed")
                        offset+=wrote
                    }
                }
                // Sink implementations must observe stop/close.  The deadline check before
                // awaiting prevents extending a raw lease with device buffering.
                if(!run.stopped.get() && snapshot.isUsable() && elapsedMs()<absoluteDeadlineMs) {
                    sink.awaitPlayed(snapshot.frames.sumOf { it.size }/2, (absoluteDeadlineMs-elapsedMs()).coerceAtLeast(1))
                }
            } finally { runCatching { sink.stop() }; if(activeRun===run) activeRun=null }
        }
    }
    fun stop() { activeRun?.let { PlaybackControl(it).stop() } }
    companion object { const val MAX_PLAYBACK_PCM_BYTES = 640_000; private const val FRAME_WRITE_BYTES=3_200 }
}

class FavoritePlaybackController(
    private val favorites: EncryptedFavoriteAudioStore,
    private val player: PcmPlayer,
    private val coordinator: HalfDuplexAudioCoordinator,
) {
    fun play(id: String): Boolean {
        val token = coordinator.beginPlayback(HalfDuplexState.Source.FAVORITE) ?: return false
        try { favorites.openAuthenticated(id).use { player.play(it, 16_000) }; return true }
        finally { coordinator.completePlayback(token) }
    }
    fun stop() = coordinator.emergencyStop()
}

/** Bounded per-turn PCM accumulator. Callers own and close the returned sensitive buffer. */
class AssistantAudioAssembler {
    private var turnId:String?=null; private var sampleRate=0; private val chunks=ArrayList<ByteArray>(); private var total=0
    @Synchronized fun offer(chunk:AssistantAudioChunk): Pair<Int,SensitivePcm>? {
        var pcm:ByteArray?=null
        try {
            require(chunk.encoding=="PCM_S16LE" && chunk.channels==1 && (chunk.sampleRateHz==16_000 || chunk.sampleRateHz==24_000))
            if(turnId==null) { turnId=chunk.turnId; sampleRate=chunk.sampleRateHz }
            require(turnId==chunk.turnId && sampleRate==chunk.sampleRateHz) { "Mixed assistant audio turns" }
            pcm=Base64.getDecoder().decode(chunk.pcmBase64)
            require(pcm.isNotEmpty() && pcm.size%2==0 && total+pcm.size<=EncryptedFavoriteAudioStore.MAX_PCM_BYTES); chunks+=pcm; total+=pcm.size
            if(!chunk.final) return null
            val joined=ByteArray(total); var offset=0; val rate=sampleRate; chunks.forEach { it.copyInto(joined,offset);offset+=it.size }; clear(); return rate to SensitivePcm(joined)
        } catch(t:Throwable) { pcm?.fill(0); clear(); throw t }
    }
    @Synchronized fun clear(){ chunks.forEach{it.fill(0)}; chunks.clear(); total=0;turnId=null;sampleRate=0 }
    /** A stale turn may discard only its own partial bytes, never a newer turn's assembler. */
    @Synchronized fun discardTurn(staleTurnId:String) { if(turnId==staleTurnId) clear() }
    @Synchronized internal fun activeTurnIdForTest():String?=turnId
}

/** Android implementation contains no policy; all validation belongs in PcmPlayer. */
class AndroidAudioTrackSink(sampleRateHz: Int) : PcmSink {
    private val closed=AtomicBoolean(false)
    private val track: AudioTrack
    private val stopped=AtomicBoolean(false)
    init {
        val min=AudioTrack.getMinBufferSize(sampleRateHz,AudioFormat.CHANNEL_OUT_MONO,AudioFormat.ENCODING_PCM_16BIT)
        require(min>0) { "AudioTrack unavailable" }
        track=AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(sampleRateHz).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
            .setBufferSizeInBytes(min.coerceAtLeast(4_800))
            .setTransferMode(AudioTrack.MODE_STREAM).build()
    }
    override fun start() { check(!closed.get()); stopped.set(false); track.play() }
    override fun write(pcm:ByteArray,offset:Int,length:Int):Int = track.write(pcm,offset,length,AudioTrack.WRITE_BLOCKING)
    override fun awaitPlayed(totalFrames:Int,timeoutMs:Long):Boolean {
        val deadline=System.nanoTime()/1_000_000+timeoutMs
        while(!stopped.get() && System.nanoTime()/1_000_000<deadline) {
            if(track.playbackHeadPosition >= totalFrames) return true
            try { Thread.sleep(10) } catch(_:InterruptedException) { Thread.currentThread().interrupt(); return false }
        }
        return false
    }
    override fun stop() { stopped.set(true); runCatching { track.pause(); track.stop(); track.flush() } }
    override fun close() { if(closed.compareAndSet(false,true)) { stop(); track.release() } }
}

sealed interface HalfDuplexState {
    data object Idle: HalfDuplexState
    data object Capturing: HalfDuplexState
    data class AwaitingReply(val generation:Long): HalfDuplexState
    data class Playing(val source: Source,val generation:Long): HalfDuplexState
    data object Paused: HalfDuplexState
    enum class Source { ASSISTANT_PCM, FAVORITE, SELF_RECORDING, DEVICE_TTS }
}

/** Single ownership gate for microphone and every output source. It never auto-resumes. */
class HalfDuplexAudioCoordinator(
    private val stopCapture: () -> Unit,
    private val stopPlayback: () -> Unit,
    private val stopTts: () -> Unit,
) {
    private var generation=0L
    private var current:HalfDuplexState=HalfDuplexState.Idle
    @Synchronized fun state():HalfDuplexState=current
    @Synchronized fun beginCapture():Boolean { if(current !is HalfDuplexState.Idle) return false; current=HalfDuplexState.Capturing; return true }
    @Synchronized fun captureStoppedAwaiting():Long? { if(current !is HalfDuplexState.Capturing) return null; val token=++generation; current=HalfDuplexState.AwaitingReply(token); return token }
    @Synchronized fun captureAborted() { if(current is HalfDuplexState.Capturing) current=HalfDuplexState.Idle }
    /** Exact server terminal without output: AwaitingReply can return to Idle, other generations are untouched. */
    @Synchronized fun replyCompleted(replyToken:Long) { if((current as? HalfDuplexState.AwaitingReply)?.generation==replyToken) current=HalfDuplexState.Idle }
    @Synchronized fun beginPlayback(source:HalfDuplexState.Source, replyToken:Long?=null):Long? {
        val permitted = when(source) {
            HalfDuplexState.Source.FAVORITE, HalfDuplexState.Source.SELF_RECORDING -> current is HalfDuplexState.Idle
            HalfDuplexState.Source.ASSISTANT_PCM, HalfDuplexState.Source.DEVICE_TTS -> replyToken!=null && (current as? HalfDuplexState.AwaitingReply)?.generation==replyToken
        }
        if(!permitted) return null
        stopCapture(); stopPlayback(); stopTts(); val token=++generation; current=HalfDuplexState.Playing(source,token); return token
    }
    /** Executes the non-blocking physical-start operation while the permit is still current. */
    @Synchronized fun startPlaybackIfCurrent(token:Long, start:()->Unit):Boolean {
        if((current as? HalfDuplexState.Playing)?.generation!=token) return false
        start(); return true
    }
    @Synchronized fun completePlayback(token:Long) { if((current as? HalfDuplexState.Playing)?.generation==token) current=HalfDuplexState.Idle }
    /** Stops only the output generation owned by the caller; stale cleanup is inert. */
    @Synchronized fun abortPlayback(token:Long) {
        if((current as? HalfDuplexState.Playing)?.generation!=token)return
        stopPlayback();stopTts();current=HalfDuplexState.Idle
    }
    @Synchronized fun emergencyStop() { ++generation; stopCapture(); stopPlayback(); stopTts(); current=HalfDuplexState.Paused }
    @Synchronized fun resumeManually() { if(current is HalfDuplexState.Paused) current=HalfDuplexState.Idle }
    @Synchronized fun close() { ++generation; stopCapture(); stopPlayback(); stopTts(); current=HalfDuplexState.Idle }
}
