package com.fireprogram.speakloop.security

import java.io.OutputStream

/** Streaming encryption contract; callers must not buffer an audio clip just to encrypt it. */
interface StreamingCryptoEngine {
    fun encrypting(recordId: String, fieldType: String, destination: OutputStream): OutputStream
}

/**
 * Authenticated, bounded decryption for playback.  `CipherInputStream` is deliberately
 * not suitable here: it can expose GCM plaintext before the authentication tag is read.
 */
interface AuthenticatedAudioDecryptor {
    fun decryptFully(recordId: String, fieldType: String, envelope: ByteArray, maxPlaintextBytes: Int): ByteArray
}
