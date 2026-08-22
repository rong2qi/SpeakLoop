package com.fireprogram.speakloop.server.routes

import kotlinx.coroutines.awaitCancellation
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AudioDispatchDeadlineTest {
    @Test fun `a hanging provider is cancelled at the absolute dispatch deadline and handed off PCM is wiped`() = kotlinx.coroutines.runBlocking {
        val handedOff = ByteArray(3200) { 0x5a }
        var cancelled = false
        assertFailsWith<AudioTurnDeadlineExceeded> {
            dispatchBeforeAudioDeadline(expiresAtEpochMs = 50, nowEpochMs = 0) {
                try { awaitCancellation() } finally {
                    cancelled = true
                    handedOff.fill(0)
                }
            }
        }
        assertTrue(cancelled)
        assertTrue(handedOff.all { it == 0.toByte() })
    }

    @Test fun `an expired dispatch cannot start a provider call`() = kotlinx.coroutines.runBlocking {
        var called = false
        assertFailsWith<AudioTurnDeadlineExceeded> {
            dispatchBeforeAudioDeadline(expiresAtEpochMs = 20_000, nowEpochMs = 20_000) { called = true }
        }
        assertTrue(!called)
    }

    @Test fun `deadline records whether the provider block could have started`() = kotlinx.coroutines.runBlocking {
        val before = assertFailsWith<AudioTurnDeadlineExceeded> {
            dispatchBeforeAudioDeadline(expiresAtEpochMs = 0, nowEpochMs = 0) { error("must not run") }
        }
        assertTrue(!before.dispatchStarted)
        val during = assertFailsWith<AudioTurnDeadlineExceeded> {
            dispatchBeforeAudioDeadline(expiresAtEpochMs = 25, nowEpochMs = 0) { awaitCancellation() }
        }
        assertTrue(during.dispatchStarted)
    }
}
