package com.fireprogram.speakloop.security

import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.core.app.ApplicationProvider
import com.fireprogram.speakloop.audio.EncryptedFavoriteAudioStore
import com.fireprogram.speakloop.audio.EphemeralAudioVault
import com.fireprogram.speakloop.audio.Clock
import java.io.File

@RunWith(AndroidJUnit4::class)
class AndroidKeyStoreCryptoTest {
    @Test fun `keystore decrypts and rejects AAD mismatch or tampering`() {
        val c = AndroidKeyStoreCrypto(); val value = c.encrypt(CryptoDomain.TOKEN, "a", "token", "secret".toByteArray())
        assertEquals("secret", String(c.decrypt(CryptoDomain.TOKEN, "a", "token", value)))
        runCatching { c.decrypt(CryptoDomain.TOKEN, "b", "token", value) }.onSuccess { throw AssertionError("AAD mismatch decrypted") }
        value[value.lastIndex] = (value.last().toInt() xor 1).toByte()
        runCatching { c.decrypt(CryptoDomain.TOKEN, "a", "token", value) }.onSuccess { throw AssertionError("tampered value decrypted") }
    }
    @Test fun `history domain decrypts and rejects HISTORY AAD mismatch or tampering`() {
        val c = AndroidKeyStoreCrypto(); val value = c.encrypt(CryptoDomain.HISTORY, "history-a", "turn", "history-secret".toByteArray())
        assertEquals("history-secret", String(c.decrypt(CryptoDomain.HISTORY, "history-a", "turn", value)))
        runCatching { c.decrypt(CryptoDomain.HISTORY, "history-b", "turn", value) }.onSuccess { throw AssertionError("HISTORY AAD mismatch decrypted") }
        value[value.lastIndex] = (value.last().toInt() xor 1).toByte()
        runCatching { c.decrypt(CryptoDomain.HISTORY, "history-a", "turn", value) }.onSuccess { throw AssertionError("tampered HISTORY value decrypted") }
    }
    @Test fun `favorite authenticates before PCM is exposed`() {
        val root=File(ApplicationProvider.getApplicationContext<android.content.Context>().cacheDir,"favorite-auth-test").apply { mkdirs() }
        val vault=EphemeralAudioVault(object:Clock{override fun nowMs()=0L}); vault.append(ByteArray(3200){3}); val snapshot=vault.complete(100)
        val store=EncryptedFavoriteAudioStore(root,AndroidStreamingCrypto()); store.saveFavorite("clip",snapshot); snapshot.close()
        store.openAuthenticated("clip").use { assertEquals(3200,it.size) }
        val file=File(root,"clip.favorite.enc"); val bytes=file.readBytes(); bytes[bytes.lastIndex]=(bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes)
        runCatching { store.openAuthenticated("clip") }.onSuccess { throw AssertionError("tampered favorite exposed PCM") }
        root.deleteRecursively()
    }
}
