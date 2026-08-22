package com.fireprogram.speakloop.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.OutputStream
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Audio-only AES-256-GCM stream envelope: version(1), IV(12), ciphertext+tag. */
class AndroidStreamingCrypto : StreamingCryptoEngine, AuthenticatedAudioDecryptor {
    override fun encrypting(recordId: String, fieldType: String, destination: OutputStream): OutputStream = runCatching {
        val iv = ByteArray(IV_BYTES).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION).apply {
            init(Cipher.ENCRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv)); updateAAD(aad(recordId, fieldType))
        }
        destination.write(byteArrayOf(VERSION)); destination.write(iv)
        CipherOutputStream(destination, cipher)
    }.getOrElse { throw SecurityException("Audio encryption unavailable", it) }

    override fun decryptFully(recordId: String, fieldType: String, envelope: ByteArray, maxPlaintextBytes: Int): ByteArray = runCatching {
        require(envelope.size in (1 + IV_BYTES + TAG_BYTES)..(1 + IV_BYTES + maxPlaintextBytes + TAG_BYTES)) { "Invalid encrypted audio size" }
        require(envelope[0] == VERSION) { "Unsupported encrypted audio version" }
        val iv = envelope.copyOfRange(1, 1 + IV_BYTES)
        val ciphertext = envelope.copyOfRange(1 + IV_BYTES, envelope.size)
        try {
            val cipher = Cipher.getInstance(TRANSFORMATION).apply {
                init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, iv)); updateAAD(aad(recordId, fieldType))
            }
            cipher.doFinal(ciphertext).also { plain -> require(plain.size <= maxPlaintextBytes && plain.isNotEmpty() && plain.size % 2 == 0) }
        } finally { iv.fill(0); ciphertext.fill(0) }
    }.getOrElse { throw SecurityException("Encrypted audio authentication failed", it) }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(AUDIO_ALIAS, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(AUDIO_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun aad(recordId: String, fieldType: String) = "$recordId:$fieldType".toByteArray(Charsets.UTF_8)
    private companion object { const val AUDIO_ALIAS = "speakloop.v1.audio.streaming"; const val TRANSFORMATION = "AES/GCM/NoPadding"; const val VERSION: Byte = 1; const val IV_BYTES = 12; const val TAG_BITS = 128; const val TAG_BYTES = 16 }
}
