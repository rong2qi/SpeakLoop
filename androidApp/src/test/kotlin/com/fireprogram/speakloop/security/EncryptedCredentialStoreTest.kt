package com.fireprogram.speakloop.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EncryptedCredentialStoreTest {
    @Test fun `storage contains ciphertext and rejects tamper expiry and origin mismatch`() {
        val storage = MemoryStorage(); val store = EncryptedCredentialStore(storage, ReversingCrypto)
        val credential = Credential("device", "token", 100, "http://127.0.0.1:8080")
        store.save(credential)
        assertTrue(!storage.value.orEmpty().contains("token"))
        assertEquals(credential, store.load("http://127.0.0.1:8080", 99))
        assertNull(store.load("http://127.0.0.1:8080", 100))
        store.save(credential); assertNull(store.load("https://example.test", 1))
        store.save(credential); storage.value = "not-base64"; assertNull(store.load("http://127.0.0.1:8080", 1))
    }
    private class MemoryStorage : CredentialStorage { var value: String? = null; override fun read() = value; override fun write(value: String) = true.also { this.value = value }; override fun remove() = true.also { value = null } }
    private object ReversingCrypto : CryptoEngine {
        override fun encrypt(domain: CryptoDomain, recordId: String, fieldType: String, plaintext: ByteArray) = plaintext.reversedArray()
        override fun decrypt(domain: CryptoDomain, recordId: String, fieldType: String, envelope: ByteArray) = envelope.reversedArray()
    }
}
