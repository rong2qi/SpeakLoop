package com.fireprogram.speakloop.audio

import com.fireprogram.speakloop.security.StreamingCryptoEngine
import com.fireprogram.speakloop.security.AuthenticatedAudioDecryptor
import java.io.File
import java.io.FileOutputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest

/** Opaque encrypted favorite blobs only. Metadata belongs in encrypted Room rows, never beside audio. */
class EncryptedFavoriteAudioStore(private val dir:File,private val crypto:StreamingCryptoEngine,private val move:(File,File)->Boolean=File::renameTo){
 /** Candidate remains process memory until the vault's exact clip claim succeeds. */
 fun prepareCandidate(id:String,snapshot:EphemeralAudioVault.Snapshot,expectedSha:String?=null):ByteArray { require(ID.matches(id));require(snapshot.durationMs<=MAX_FAVORITE_MS);check(snapshot.isUsable()){ "Raw audio expired" }; val memory=ByteArrayOutputStream(); val digest=MessageDigest.getInstance("SHA-256"); try { crypto.encrypting(id,"FAVORITE",memory).use { out -> snapshot.frames.forEach { frame -> check(snapshot.isUsable()){ "Raw audio expired" }; digest.update(frame); out.write(frame) } };check(snapshot.isUsable()){ "Raw audio expired" }; if(expectedSha!=null) check(digest.digest().joinToString(""){"%02x".format(it)}==expectedSha){"Favorite SHA mismatch"};return memory.toByteArray() } catch(t:Throwable) { memory.reset(); throw t } }
 /** Only accepts an already-authenticated candidate after [EphemeralAudioVault.claimFavorite]. */
 fun commitCandidate(id:String,candidate:ByteArray):File { require(ID.matches(id));require(candidate.size in MIN_ENVELOPE_BYTES..MAX_ENVELOPE_BYTES); val p=paths(id);remove(p.part);remove(p.final);dir.mkdirs();try{FileOutputStream(p.part).use{it.write(candidate)};check(move(p.part,p.final));return p.final}catch(t:Throwable){remove(p.part);remove(p.final);throw t} }
 /**
  * The owner may revoke [snapshot] while encryption is running.  Check before
  * every source write and after the authenticated stream closes; a clip that
  * crosses its absolute TTL is never promoted from .part.
  */
 fun saveFavorite(id:String,snapshot:EphemeralAudioVault.Snapshot):File { val candidate=prepareCandidate(id,snapshot); return try { commitCandidate(id,candidate) } finally { candidate.fill(0) } }
 /** Authenticates the entire bounded GCM envelope before any PCM reaches a sink. */
 fun openAuthenticated(id:String):SensitivePcm {
     require(ID.matches(id)); val file=paths(id).final
     require(file.isFile && file.length() in MIN_ENVELOPE_BYTES..MAX_ENVELOPE_BYTES) { "Favorite audio unavailable" }
     val encrypted=file.readBytes()
     try {
         val decryptor=crypto as? AuthenticatedAudioDecryptor ?: throw SecurityException("Authenticated playback unavailable")
         return SensitivePcm(decryptor.decryptFully(id,"FAVORITE",encrypted,MAX_PCM_BYTES))
     } finally { encrypted.fill(0) }
 }
 fun delete(id:String):Boolean{require(ID.matches(id));val f=paths(id).final;return !f.exists()||f.delete()}
 fun exists(id:String)=ID.matches(id)&&paths(id).final.isFile
 fun listOpaqueIds():Set<String> = dir.listFiles().orEmpty().mapNotNull{f->f.name.takeIf{it.endsWith(".favorite.enc")}?.removeSuffix(".favorite.enc")?.takeIf(ID::matches)}.toSet()
 /** Removes only artifacts which cannot be a committed favourite. Never remove *.favorite.enc here. */
 fun cleanupLegacyArtifacts(){if(!dir.isDirectory)return;dir.listFiles().orEmpty().forEach{f->if(f.name.endsWith(".part")||f.name.contains(".temp.")||f.name.endsWith(".favorite.meta"))remove(f)}}
 fun reconcile(knownIds:Set<String>){if(!dir.isDirectory)return;dir.listFiles().orEmpty().forEach{f->when{f.name.endsWith(".part")||f.name.contains(".temp.")||f.name.endsWith(".favorite.meta")->remove(f);f.name.endsWith(".favorite.enc")&&f.name.removeSuffix(".favorite.enc") !in knownIds->remove(f)}}}
 private fun paths(id:String)=Paths(File(dir,"$id.favorite.enc"),File(dir,"$id.favorite.enc.part"));private fun remove(f:File){if(f.exists()&&!f.delete())throw IllegalStateException("Cannot remove encrypted favorite")};private data class Paths(val final:File,val part:File)
 companion object{const val MAX_FAVORITE_MS=12_000L; const val MAX_PCM_BYTES=384_000; private const val MIN_ENVELOPE_BYTES=29L; private const val MAX_ENVELOPE_BYTES=1L+12L+MAX_PCM_BYTES+16L;val ID=Regex("[A-Za-z0-9_-]{1,96}")}
}

/** The sole in-memory PCM copy used by a playback operation; callers must close it. */
class SensitivePcm internal constructor(internal val bytes: ByteArray) : AutoCloseable {
    @Volatile private var closed=false
    val size: Int get() = bytes.size
    override fun close() { if (!closed) { closed=true; bytes.fill(0) } }
}
