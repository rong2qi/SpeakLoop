package com.fireprogram.speakloop.security

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EncryptedTokenStoreTest {
    @Test fun `token store contains only envelope and clears tampered content`() {
        val storage = MemoryStorage(); val store = EncryptedTokenStore(storage, FakeCrypto())
        store.save("UNIQUE_TOKEN")
        assertEquals("UNIQUE_TOKEN", store.load()); storage.value = "tampered"
        assertNull(store.load()); assertNull(storage.value)
    }
    private class MemoryStorage : TokenStorage { var value: String? = null; override fun read() = value; override fun write(value: String) = true.also { this.value = value }; override fun remove() = true.also { value = null } }
    private class FakeCrypto : CryptoEngine {
        override fun encrypt(domain: CryptoDomain, recordId: String, fieldType: String, plaintext: ByteArray) = byteArrayOf(1) + plaintext.map { (it.toInt() xor 3).toByte() }.toByteArray()
        override fun decrypt(domain: CryptoDomain, recordId: String, fieldType: String, envelope: ByteArray): ByteArray { require(envelope.firstOrNull() == 1.toByte()); return envelope.drop(1).map { (it.toInt() xor 3).toByte() }.toByteArray() }
    }
}
