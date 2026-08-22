package com.fireprogram.speakloop.security

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Versioned AES-GCM envelope: version(1), IV(12), ciphertext+tag. Never falls back to plaintext. */
class AndroidKeyStoreCrypto : CryptoEngine {
    override fun encrypt(domain: CryptoDomain, recordId: String, fieldType: String, plaintext: ByteArray): ByteArray = runCatching {
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key(domain), GCMParameterSpec(128, iv)); updateAAD(aad(recordId, fieldType)) }
        ByteBuffer.allocate(13 + cipher.getOutputSize(plaintext.size)).put(1).put(iv).put(cipher.doFinal(plaintext)).array()
    }.getOrElse { throw SecurityException("Encryption unavailable", it) }
    override fun decrypt(domain: CryptoDomain, recordId: String, fieldType: String, envelope: ByteArray): ByteArray = runCatching {
        require(envelope.size >= 29 && envelope[0].toInt() == 1)
        val iv = envelope.copyOfRange(1, 13); val ciphertext = envelope.copyOfRange(13, envelope.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.DECRYPT_MODE, key(domain), GCMParameterSpec(128, iv)); updateAAD(aad(recordId, fieldType)) }
        cipher.doFinal(ciphertext)
    }.getOrElse { throw SecurityException("Encrypted data unavailable", it) }
    private fun key(domain: CryptoDomain): SecretKey {
        val alias = "speakloop.v1.${domain.name.lowercase()}"; val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return (store.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT).setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun aad(recordId: String, field: String) = "$recordId:$field".toByteArray(Charsets.UTF_8)
}
