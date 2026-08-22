package com.fireprogram.speakloop.server.util

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

fun interface EpochClock {
    fun nowEpochMs(): Long
}

object SystemEpochClock : EpochClock {
    override fun nowEpochMs(): Long = System.currentTimeMillis()
}

interface IdGenerator {
    fun id(prefix: String): String
    fun pairingCode(): String
    fun accessToken(): String
}

class SecureIdGenerator(
    private val random: SecureRandom = SecureRandom(),
) : IdGenerator {
    override fun id(prefix: String): String = "$prefix-${UUID.randomUUID()}"

    override fun pairingCode(): String = random.nextInt(1_000_000).toString().padStart(6, '0')

    override fun accessToken(): String {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }
}

fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray(Charsets.UTF_8))
    .joinToString(separator = "") { byte -> "%02x".format(byte) }

