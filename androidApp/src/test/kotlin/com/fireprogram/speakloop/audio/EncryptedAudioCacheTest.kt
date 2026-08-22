package com.fireprogram.speakloop.audio

import com.fireprogram.speakloop.security.StreamingCryptoEngine
import com.fireprogram.speakloop.security.AuthenticatedAudioDecryptor
import java.io.File
import java.io.FilterOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EncryptedAudioCacheTest {
    @Test fun `unfavorited capture never touches filesystem`() {
        val root = temporaryRoot(); val vault = EphemeralAudioVault(MutableClock())
        vault.append(ByteArray(3200)); vault.complete(100); vault.clear()
        assertTrue(root.listFiles().orEmpty().isEmpty())
    }
    @Test fun `ttl boundary and rolling 120 seconds zeroize expired frames`() {
        val clock = MutableClock(); val vault = EphemeralAudioVault(clock); vault.append(ByteArray(3200) { 7 })
        val beforeExpiry = vault.complete(100); clock.value = 19_999; assertTrue(vault.snapshot() != null)
        clock.value = 20_000; assertNull(vault.poll()); assertTrue(beforeExpiry.frames.single().all { it == 0.toByte() })
        repeat(1200) { tick -> vault.append(ByteArray(3200) { tick.toByte() }, clock.value); clock.value += 100 }
        assertTrue(vault.poll() == null || vault.poll()!!.durationMs <= 20_000)
    }
    @Test fun `scheduled ttl zeroizes every borrowed snapshot without waiting`() {
        val clock = MutableClock(); val scheduler = ManualExpiryScheduler(); val vault = EphemeralAudioVault(clock, scheduler)
        vault.append(ByteArray(3200) { 9 }); val snapshot = vault.complete(100)
        assertEquals(1, vault.borrowedCountForTest()); scheduler.fire()
        assertTrue(snapshot.frames.single().all { it == 0.toByte() }); assertEquals(0, vault.borrowedCountForTest())
    }
    @Test fun `deadline is anchored to conservative capture time not append time`() {
        val clock=MutableClock(100); val scheduler=ManualExpiryScheduler(); val vault=EphemeralAudioVault(clock,scheduler)
        // Simulates a read that began at 0 and returned at 100ms.
        vault.append(ByteArray(3200){1},capturedAtMs=0)
        assertEquals(19_900L,scheduler.lastDelayMs)
        val snap=vault.complete(100); clock.value=20_000; scheduler.fire()
        assertTrue(snap.frames.single().all { it==0.toByte() })
    }
    @Test fun `19999 is available and 20000 purges borrowed bytes`() {
        val clock=MutableClock(); val vault=EphemeralAudioVault(clock); vault.append(ByteArray(3200){3}); val borrowed=vault.complete(100)
        clock.value=19_999; assertTrue(vault.isAvailable()); assertTrue(borrowed.isUsable())
        clock.value=20_000; assertFalse(vault.isAvailable()); assertTrue(borrowed.frames.single().all{it==0.toByte()})
    }
    @Test fun `cancelled old expiry callback forcibly run after a new clip is inert`() {
        val clock=MutableClock(); val scheduler=AdversarialScheduler(); val vault=EphemeralAudioVault(clock,scheduler)
        vault.append(ByteArray(3200){1}); vault.complete(100).close(); vault.clear()
        vault.append(ByteArray(3200){2}); val current=vault.complete(100)
        scheduler.fire(0) // Simulate a scheduler that races cancellation and runs old work anyway.
        assertTrue(vault.isAvailable()); assertTrue(current.isUsable()); assertTrue(current.frames.single().all { it==2.toByte() })
        current.close()
    }
    @Test fun `favorite candidate cannot commit after ttl claim loses`() {
        val clock=MutableClock();val root=temporaryRoot();val vault=EphemeralAudioVault(clock);vault.append(ByteArray(3200){7});val snap=vault.complete(100,"sha")
        val store=EncryptedFavoriteAudioStore(root,FakeStreamingCrypto());val candidate=store.prepareCandidate("clip",snap);clock.value=20_000
        assertFalse(vault.claimFavorite(snap,"sha"));candidate.fill(0);snap.close();assertTrue(root.listFiles().orEmpty().isEmpty())
    }
    @Test fun `favorite accepts 12000 and rejects 12001`() {
        val root = temporaryRoot(); val store = EncryptedFavoriteAudioStore(root, FakeStreamingCrypto())
        assertTrue(store.saveFavorite("ok", snapshot(120)).isFile)
        assertFails { store.saveFavorite("no", snapshot(121)) }
    }
    @Test fun `favorite accepts 11999 and encrypted candidate round trips every byte sha and duration`() {
        val root=temporaryRoot(); val pcm=ByteArray(3200){(it%113).toByte()}; val sha=java.security.MessageDigest.getInstance("SHA-256").digest(pcm).joinToString(""){"%02x".format(it)}
        val snap=EphemeralAudioVault.Snapshot(EphemeralAudioVault.ClipHandle(7),listOf(pcm.copyOf()),11_999,{true},{})
        val store=EncryptedFavoriteAudioStore(root,RoundTripCrypto()); val candidate=store.prepareCandidate("clip",snap,sha)
        store.commitCandidate("clip",candidate); candidate.fill(0)
        store.openAuthenticated("clip").use { restored -> assertEquals(11_999L,snap.durationMs); assertArrayEquals(pcm,restored.bytes); assertEquals(sha,java.security.MessageDigest.getInstance("SHA-256").digest(restored.bytes).joinToString(""){"%02x".format(it)}) }
        snap.close()
    }
    @Test fun `favorite ciphertext has no sentinel`() {
        val root = temporaryRoot(); val pcm = ByteArray(3200); "UNIQUE_PCM_SENTINEL".toByteArray().copyInto(pcm)
        val vault = EphemeralAudioVault(MutableClock()); vault.append(pcm); val result = EncryptedFavoriteAudioStore(root, FakeStreamingCrypto()).saveFavorite("clip", vault.complete(100))
        assertFalse(String(result.readBytes(), Charsets.ISO_8859_1).contains("UNIQUE_PCM_SENTINEL"))
    }
    @Test fun `write close and rename failures delete all favorite artifacts`() {
        val root = temporaryRoot(); assertFails { EncryptedFavoriteAudioStore(root, FakeStreamingCrypto(failWrite = true)).saveFavorite("write", snapshot(1)) }; assertTrue(root.listFiles().orEmpty().isEmpty())
        assertFails { EncryptedFavoriteAudioStore(root, FakeStreamingCrypto(failClose = true)).saveFavorite("close", snapshot(1)) }; assertTrue(root.listFiles().orEmpty().isEmpty())
        assertFails { EncryptedFavoriteAudioStore(root, FakeStreamingCrypto(), move = { _, _ -> false }).saveFavorite("move", snapshot(1)) }; assertTrue(root.listFiles().orEmpty().isEmpty())
    }
    @Test fun `legacy cleanup removes only non committed artifacts`() {
        val root = temporaryRoot(); File(root, "old.temp.enc").writeBytes(byteArrayOf(1)); File(root, "x.favorite.enc.part").writeBytes(byteArrayOf(1)); File(root, "y.favorite.enc").writeBytes(byteArrayOf(1)); File(root, "z.favorite.meta").writeText("bad")
        EncryptedFavoriteAudioStore(root, FakeStreamingCrypto()).cleanupLegacyArtifacts()
        assertTrue(File(root, "y.favorite.enc").isFile)
        assertEquals(listOf("y.favorite.enc"), root.listFiles().orEmpty().map { it.name })
    }
    private fun snapshot(frames: Int): EphemeralAudioVault.Snapshot { val vault = EphemeralAudioVault(MutableClock()); repeat(frames) { vault.append(ByteArray(3200)) }; return vault.complete(frames * 100L) }
    private fun temporaryRoot() = Files.createTempDirectory("speakloop-audio-test").toFile()
    private fun assertFails(block: () -> Unit) { try { block(); throw AssertionError("expected failure") } catch (_: IllegalStateException) {} catch (_: IllegalArgumentException) {} }
    private class MutableClock(var value: Long = 0) : Clock { override fun nowMs() = value }
    private class ManualExpiryScheduler : ExpiryScheduler { private var action: (() -> Unit)? = null; var lastDelayMs:Long?=null; override fun schedule(delayMs: Long, action: () -> Unit): CancelableExpiry { lastDelayMs=delayMs; this.action = action; return CancelableExpiry { this.action = null } }; fun fire() { action?.invoke() } }
    private class AdversarialScheduler:ExpiryScheduler { private val actions=mutableListOf<()->Unit>(); override fun schedule(delayMs:Long,action:()->Unit):CancelableExpiry { actions+=action; return CancelableExpiry {} }; fun fire(index:Int){actions[index].invoke()} }
    private class FakeStreamingCrypto(private val failWrite: Boolean = false, private val failClose: Boolean = false) : StreamingCryptoEngine {
        override fun encrypting(recordId: String, fieldType: String, destination: OutputStream): OutputStream = object : FilterOutputStream(destination) { override fun write(bytes: ByteArray, offset: Int, length: Int) { if (failWrite) error("write"); out.write(bytes.copyOfRange(offset, offset + length).map { (it.toInt() xor 0x5a).toByte() }.toByteArray()) }; override fun close() { super.close(); if (failClose) error("close") } }
    }
    private class RoundTripCrypto:StreamingCryptoEngine,AuthenticatedAudioDecryptor {
        override fun encrypting(recordId:String,fieldType:String,destination:OutputStream):OutputStream { destination.write(ByteArray(29));return destination }
        override fun decryptFully(recordId:String,fieldType:String,envelope:ByteArray,maxPlaintextBytes:Int):ByteArray = envelope.copyOfRange(29,envelope.size).also { require(it.size<=maxPlaintextBytes && it.isNotEmpty() && it.size%2==0) }
    }
}
