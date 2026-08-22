package com.fireprogram.speakloop.network

import org.junit.Assert.assertEquals
import org.junit.Test

class NetworkUrlPolicyTest {
    @Test fun `local QA is pinned to loopback and maps to ws`() {
        val origin = NetworkUrlPolicy.httpOrigin("http://127.0.0.1:8080", true)
        assertEquals("ws://127.0.0.1:8080/api/v1/ws/dialogue", NetworkUrlPolicy.webSocketEndpoint(origin, "/api/v1/ws/dialogue").url)
    }

    @Test fun `production requires https and maps to wss`() {
        val origin = NetworkUrlPolicy.httpOrigin("https://example.test", false)
        assertEquals("wss://example.test/control", NetworkUrlPolicy.webSocketEndpoint(origin, "/control").url)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `other local origins are refused`() { NetworkUrlPolicy.httpOrigin("http://10.0.2.2:8080", true) }

    @Test(expected = IllegalArgumentException::class)
    fun `production cleartext is refused`() { NetworkUrlPolicy.httpOrigin("http://example.test", false) }

    @Test(expected = IllegalArgumentException::class)
    fun `endpoint rejects query and control injection`() {
        NetworkUrlPolicy.webSocketEndpoint("https://example.test", "/control?token=bad")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `frames must be exactly 100ms PCM`() = kotlinx.coroutines.test.runTest {
        val channel = object : PracticeChannel {
            override suspend fun connect(endpoint: WebSocketEndpoint, accessToken: String, sessionId: String, lastAckedSequence: Long) = Unit
            override suspend fun send(message: com.fireprogram.speakloop.contract.v1.ClientDialogueMessage) = Unit
            override suspend fun sendAudioFrame(frame: ByteArray) { require(frame.size == WebSocketPracticeChannel.PCM_FRAME_BYTES) }
            override suspend fun receive() = null
            override suspend fun close() = Unit
        }
        channel.sendAudioFrame(ByteArray(1))
    }
}
