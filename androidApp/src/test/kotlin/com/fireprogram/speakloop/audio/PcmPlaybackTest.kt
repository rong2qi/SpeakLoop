package com.fireprogram.speakloop.audio

import com.fireprogram.speakloop.security.AuthenticatedAudioDecryptor
import com.fireprogram.speakloop.security.StreamingCryptoEngine
import com.fireprogram.speakloop.contract.v1.AssistantAudioChunk
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.*
import org.junit.Test

class PcmPlaybackTest {
    @Test fun `favorite authenticates before sink receives any byte`() {
        val root=Files.createTempDirectory("pcm").toFile(); val crypto=FakeAuthenticatedCrypto { throw SecurityException("bad tag") }
        val store=EncryptedFavoriteAudioStore(root,crypto); java.io.File(root,"clip.favorite.enc").writeBytes(ByteArray(29){1})
        val sink=FakeSink(); assertFails { store.openAuthenticated("clip").use { PcmPlayer(sinkFactory = { sink }).play(it,16_000) } }
        assertEquals(0,sink.written)
    }
    @Test fun `authenticated bounded pcm reaches partial-write sink then zeroizes`() {
        val root=Files.createTempDirectory("pcm").toFile(); val plain=ByteArray(384_000){7}; val crypto=FakeAuthenticatedCrypto { plain.copyOf() }
        val store=EncryptedFavoriteAudioStore(root,crypto); java.io.File(root,"clip.favorite.enc").writeBytes(ByteArray(29){1})
        val sink=FakeSink(max=777); store.openAuthenticated("clip").use { pcm -> PcmPlayer(sinkFactory = { sink }).play(pcm,16_000); assertTrue(pcm.bytes.all { it==7.toByte() }) }
        assertEquals(384_000,sink.written); assertTrue(sink.awaited); assertTrue(sink.stopped)
    }
    @Test fun `invalid sizes and output errors fail closed`() {
        val pcm=SensitivePcm(ByteArray(4)); assertFails { PcmPlayer(sinkFactory = { FakeSink(result=-1) }).play(pcm,16_000) }; pcm.close(); assertTrue(pcm.bytes.all{it==0.toByte()})
        assertFails { PcmPlayer(sinkFactory = { FakeSink() }).play(SensitivePcm(ByteArray(3)),16_000) }
        assertFails { PcmPlayer(sinkFactory = { FakeSink() }).play(SensitivePcm(ByteArray(2)),22_050) }
    }
    @Test fun `half duplex prevents capture while playing and stale completion cannot clear newer generation`() {
        var captures=0; var outputs=0
        val gate=HalfDuplexAudioCoordinator({captures++},{outputs++},{outputs++})
        assertTrue(gate.beginCapture()); assertNull(gate.beginPlayback(HalfDuplexState.Source.FAVORITE)); gate.captureStoppedAwaiting()
        // Assistant output belongs to AwaitingReply; an offline favorite is only legal while idle.
        assertNull(gate.beginPlayback(HalfDuplexState.Source.FAVORITE)); gate.emergencyStop(); gate.resumeManually()
        val one=gate.beginPlayback(HalfDuplexState.Source.FAVORITE)!!; gate.emergencyStop(); gate.resumeManually(); val two=gate.beginPlayback(HalfDuplexState.Source.FAVORITE)!!
        gate.completePlayback(one); assertEquals(HalfDuplexState.Playing(HalfDuplexState.Source.FAVORITE,two),gate.state())
    }
    @Test fun `twelve second clip waits expected duration plus margin and timeout fails`() {
        val observed=ArrayList<Long>(); val ok=object:PcmSink { override fun start(){}; override fun write(pcm:ByteArray,offset:Int,length:Int)=length; override fun awaitPlayed(totalFrames:Int,timeoutMs:Long):Boolean { observed+=timeoutMs; return true }; override fun stop(){}; override fun close(){} }
        SensitivePcm(ByteArray(384_000)).use { PcmPlayer(sinkFactory={ok}).play(it,16_000) }
        assertTrue(observed.single() >= 14_000)
        val timeout=object:PcmSink { override fun start(){}; override fun write(pcm:ByteArray,offset:Int,length:Int)=length; override fun awaitPlayed(totalFrames:Int,timeoutMs:Long)=false; override fun stop(){}; override fun close(){} }
        assertFails { SensitivePcm(ByteArray(4)).use { PcmPlayer(sinkFactory={timeout}).play(it,16_000) } }
    }
    @Test fun `emergency during favorite authentication fence never starts a late sink`() {
        val gate=HalfDuplexAudioCoordinator({}, {}, {})
        val token=gate.beginPlayback(HalfDuplexState.Source.FAVORITE)!!
        val factoryEntered=CountDownLatch(1); val allowFactory=CountDownLatch(1); val sink=FakeSink()
        val worker=Thread {
            SensitivePcm(ByteArray(4)).use {
                PcmPlayer({ factoryEntered.countDown(); assertTrue(allowFactory.await(2,TimeUnit.SECONDS)); sink }).play(it,16_000,startWithPermit={ output -> gate.startPlaybackIfCurrent(token) { output.start() } })
            }
        }
        worker.start(); assertTrue(factoryEntered.await(2,TimeUnit.SECONDS)); gate.emergencyStop(); allowFactory.countDown(); worker.join(2_000)
        assertFalse(worker.isAlive); assertEquals(0,sink.starts)
    }
    @Test fun `paused state rejects every output until explicit resume and sources are scoped`() {
        val gate=HalfDuplexAudioCoordinator({}, {}, {})
        assertNull(gate.beginPlayback(HalfDuplexState.Source.ASSISTANT_PCM))
        assertTrue(gate.beginCapture()); val reply=gate.captureStoppedAwaiting()!!
        assertNotNull(gate.beginPlayback(HalfDuplexState.Source.ASSISTANT_PCM,reply)); gate.emergencyStop()
        assertNull(gate.beginPlayback(HalfDuplexState.Source.FAVORITE)); assertNull(gate.beginPlayback(HalfDuplexState.Source.DEVICE_TTS))
        gate.resumeManually(); assertNotNull(gate.beginPlayback(HalfDuplexState.Source.FAVORITE))
    }
    @Test fun `raw ttl stops and closes an exact blocked AudioTrack run with no post deadline write`() {
        val clock=object:Clock { var now=0L; override fun nowMs()=now }
        val scheduler=ManualScheduler(); val control=AtomicReference<PcmPlayer.PlaybackControl?>()
        val vault=EphemeralAudioVault(clock,scheduler) { control.get()?.stop() }
        vault.append(ByteArray(3200){8}); val snapshot=vault.complete(100)
        val sink=BlockingSink(); val player=PcmPlayer({sink}) { clock.nowMs() }
        val worker=Thread { player.playBorrowed(snapshot,16_000,20_000,onRunStarted={control.set(it)}) }
        worker.start(); assertTrue(sink.entered.await(2,TimeUnit.SECONDS))
        clock.now=20_000; scheduler.fire()
        // A native blocking write can only be forcibly released by stop/close; once it
        // returns the run performs no further writes because the exact run is stopped.
        assertTrue(sink.stopped); assertTrue(sink.closed); sink.release.countDown(); worker.join(2_000)
        assertFalse(worker.isAlive); assertEquals(1,sink.writes); assertTrue(snapshot.frames.single().all { it==0.toByte() })
    }
    @Test fun `a late exact playback control cannot stop a newer output run`() {
        val first=BlockingSink(); val second=BlockingSink(); val sinks=ArrayDeque<PcmSink>(listOf(first,second))
        val player=PcmPlayer({ sinks.removeFirst() }); val old=AtomicReference<PcmPlayer.PlaybackControl?>()
        val worker=Thread { SensitivePcm(ByteArray(4)).use { player.play(it,16_000,onRunStarted={old.set(it)}) } }
        worker.start(); assertTrue(first.entered.await(2,TimeUnit.SECONDS)); first.release.countDown(); worker.join(2_000)
        val newer=Thread { SensitivePcm(ByteArray(4)).use { player.play(it,16_000) } }
        newer.start(); assertTrue(second.entered.await(2,TimeUnit.SECONDS))
        old.get()!!.stop()
        assertFalse("late old control must not touch later sink",second.stopped)
        second.release.countDown(); newer.join(2_000)
    }
    @Test fun `assembler clears accumulated pcm after mixed turn failure`() {
        val assembler=AssistantAudioAssembler(); val pcm=java.util.Base64.getEncoder().encodeToString(byteArrayOf(1,2))
        assertNull(assembler.offer(AssistantAudioChunk(turnId="one",pcmBase64=pcm,final=false)))
        assertFails { assembler.offer(AssistantAudioChunk(turnId="two",pcmBase64=pcm,final=true)) }
        assembler.offer(AssistantAudioChunk(turnId="three",pcmBase64=pcm,final=true)).let { result ->
            assertNotNull(result); result!!.second.use { assertArrayEquals(byteArrayOf(1,2),it.bytes) }
        }
    }
    private fun assertFails(block:()->Unit){ assertTrue("expected failure", runCatching(block).isFailure) }
    private class FakeSink(private val max:Int=Int.MAX_VALUE,private val result:Int?=null):PcmSink { var written=0; var stopped=false; var awaited=false; var starts=0; override fun start(){starts++}; override fun write(pcm:ByteArray,offset:Int,length:Int):Int { val r=result?:minOf(max,length); if(r>0)written+=r; return r }; override fun awaitPlayed(totalFrames:Int,timeoutMs:Long):Boolean { awaited=true; return true }; override fun stop(){stopped=true};override fun close(){} }
    private class ManualScheduler:ExpiryScheduler { private var action:(()->Unit)?=null; override fun schedule(delayMs:Long,action:()->Unit):CancelableExpiry { this.action=action; return CancelableExpiry { this.action=null } }; fun fire(){action?.invoke()} }
    private class BlockingSink: PcmSink {
        val entered=CountDownLatch(1); val release=CountDownLatch(1); var writes=0; @Volatile var stopped=false; @Volatile var closed=false
        override fun start()=Unit
        override fun write(pcm:ByteArray,offset:Int,length:Int):Int { writes++; entered.countDown(); release.await(2,TimeUnit.SECONDS); return length }
        override fun awaitPlayed(totalFrames:Int,timeoutMs:Long)=true
        override fun stop(){stopped=true}; override fun close(){closed=true;stop()}
    }
    private class FakeAuthenticatedCrypto(private val decrypt:(ByteArray)->ByteArray):StreamingCryptoEngine,AuthenticatedAudioDecryptor {
        override fun encrypting(recordId:String,fieldType:String,destination:OutputStream)=destination
        override fun decryptFully(recordId:String,fieldType:String,envelope:ByteArray,maxPlaintextBytes:Int)=decrypt(envelope).also { require(it.size<=maxPlaintextBytes && it.size%2==0 && it.isNotEmpty()) }
    }
}
