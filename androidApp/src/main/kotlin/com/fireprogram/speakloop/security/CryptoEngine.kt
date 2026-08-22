package com.fireprogram.speakloop.security

interface CryptoEngine {
    fun encrypt(domain: CryptoDomain, recordId: String, fieldType: String, plaintext: ByteArray): ByteArray
    fun decrypt(domain: CryptoDomain, recordId: String, fieldType: String, envelope: ByteArray): ByteArray
}
enum class CryptoDomain { TOKEN, TRANSCRIPT, AUDIO, HISTORY }
