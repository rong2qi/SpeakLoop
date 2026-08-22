package com.fireprogram.speakloop.security

import android.content.Context
import java.util.Base64
import java.security.SecureRandom

interface TokenStorage { fun read(): String?; fun write(value: String): Boolean; fun remove(): Boolean }
private class SharedPreferencesTokenStorage(context: Context) : TokenStorage {
    private val prefs = context.getSharedPreferences("speakloop.secure", Context.MODE_PRIVATE)
    override fun read() = prefs.getString("access_token", null)
    override fun write(value: String) = prefs.edit().putString("access_token", value).commit()
    override fun remove() = prefs.edit().remove("access_token").commit()
}

class EncryptedTokenStore(private val storage: TokenStorage, private val crypto: CryptoEngine) {
    constructor(context: Context, crypto: CryptoEngine) : this(SharedPreferencesTokenStorage(context), crypto)
    fun save(token: String) {
        val envelope = crypto.encrypt(CryptoDomain.TOKEN, "device", "token", token.toByteArray(Charsets.UTF_8))
        check(storage.write(Base64.getEncoder().encodeToString(envelope)))
    }
    fun load(): String? = storage.read()?.let { stored ->
        runCatching { String(crypto.decrypt(CryptoDomain.TOKEN, "device", "token", Base64.getDecoder().decode(stored)), Charsets.UTF_8) }
            .getOrElse { clear(); null }
    }
    fun clear() { check(storage.remove()) }
}

data class Credential(val deviceId: String, val accessToken: String, val expiresAtEpochMs: Long, val serverOrigin: String)
interface CredentialStorage { fun read(): String?; fun write(value: String): Boolean; fun remove(): Boolean }
private class SharedPreferencesCredentialStorage(context: Context) : CredentialStorage {
    private val prefs = context.getSharedPreferences("speakloop.credentials", Context.MODE_PRIVATE)
    override fun read() = prefs.getString("credential_envelope", null)
    override fun write(value: String) = prefs.edit().putString("credential_envelope", value).commit()
    override fun remove() = prefs.edit().remove("credential_envelope").commit()
}

/** Credential envelope is encrypted atomically; pairing codes are deliberately not part of this type. */
class EncryptedCredentialStore(private val storage: CredentialStorage, private val crypto: CryptoEngine) {
    constructor(context: Context, crypto: CryptoEngine) : this(SharedPreferencesCredentialStorage(context), crypto)

    fun save(credential: Credential) {
        require(validOrigin(credential.serverOrigin)) { "Invalid credential origin" }
        val plaintext = listOf(credential.deviceId, credential.accessToken, credential.expiresAtEpochMs.toString(), credential.serverOrigin)
            .joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.toByteArray(Charsets.UTF_8)) }
        val encrypted = crypto.encrypt(CryptoDomain.TOKEN, "credential", credential.serverOrigin, plaintext.toByteArray(Charsets.UTF_8))
        check(storage.write(Base64.getEncoder().encodeToString(encrypted)))
    }

    fun load(expectedOrigin: String, nowEpochMs: Long): Credential? = runCatching {
        require(validOrigin(expectedOrigin))
        val envelope = storage.read() ?: return null
        val fields = String(crypto.decrypt(CryptoDomain.TOKEN, "credential", expectedOrigin, Base64.getDecoder().decode(envelope)), Charsets.UTF_8)
            .split('.').map { String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8) }
        require(fields.size == 4 && fields[3] == expectedOrigin)
        Credential(fields[0], fields[1], fields[2].toLong(), fields[3]).also { require(it.expiresAtEpochMs > nowEpochMs) }
    }.getOrElse { clear(); null }

    fun clear() { storage.remove() }
    fun newDeviceId(): String = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
    private fun validOrigin(value: String) = value.matches(Regex("https?://[^/@?#]+(?::[0-9]{1,5})?"))
}
