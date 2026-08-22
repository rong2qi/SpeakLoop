package com.fireprogram.speakloop.network

import com.fireprogram.speakloop.contract.v1.AckTurnResults
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSocketPracticeChannelTest {
    @Test fun `ACK progress changes only after a successful write and wire encodes sequence`() = runTest {
        val state = LastAckedSequence(3)
        // A failed socket write deliberately does not call afterSuccessfulSend.
        assertEquals(3, state.current)
        state.afterSuccessfulSend(5)
        state.afterSuccessfulSend(4)
        assertEquals(5, state.current)

        val channel = WebSocketPracticeChannel(HttpClient(MockEngine { error("no network") }))
        val encoded = channel.encodedForTest(AckTurnResults(upToSequence = 5))
        assertEquals("turn.ack", networkJson.parseToJsonElement(encoded).jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(5, networkJson.parseToJsonElement(encoded).jsonObject["upToSequence"]!!.jsonPrimitive.long)
    }

    @Test fun `audio transmitter copies caller bytes, flushes, then zeroizes owned bytes`() = runTest {
        val caller = ByteArray(WebSocketPracticeChannel.PCM_FRAME_BYTES) { (it % 113).toByte() }
        val sender = RecordingBinarySender()

        OwnedBinaryFrameTransmitter().send(caller, sender)

        assertNotSame(caller, sender.received)
        assertTrue(sender.sentSnapshot!!.contentEquals(caller))
        assertEquals(1, sender.flushes)
        assertTrue(sender.received!!.all { it == 0.toByte() })
        assertFalse(caller.all { it == 0.toByte() })
    }

    @Test fun `audio transmitter zeroizes owned bytes when send or flush fails`() = runTest {
        val caller = ByteArray(WebSocketPracticeChannel.PCM_FRAME_BYTES) { 7 }
        val sendFailure = RecordingBinarySender(failSend = true)
        val flushFailure = RecordingBinarySender(failFlush = true)

        runCatching { OwnedBinaryFrameTransmitter().send(caller, sendFailure) }
        runCatching { OwnedBinaryFrameTransmitter().send(caller, flushFailure) }

        assertTrue(sendFailure.received!!.all { it == 0.toByte() })
        assertTrue(flushFailure.received!!.all { it == 0.toByte() })
        assertEquals(1, flushFailure.flushes)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun `audio transmitter zeroizes owned bytes when cancelled during send`() = runTest {
        val caller = ByteArray(WebSocketPracticeChannel.PCM_FRAME_BYTES) { 9 }
        val sender = RecordingBinarySender(blockSend = true)
        val job = launch { OwnedBinaryFrameTransmitter().send(caller, sender) }
        runCurrent()

        job.cancel()
        job.join()

        assertTrue(sender.received!!.all { it == 0.toByte() })
        assertEquals(0, sender.flushes)
    }

    @Test fun `audio transmitter rejects non frame sized payload before sender observes it`() = runTest {
        val sender = RecordingBinarySender()

        runCatching { OwnedBinaryFrameTransmitter().send(ByteArray(WebSocketPracticeChannel.PCM_FRAME_BYTES - 1), sender) }

        assertEquals(null, sender.received)
    }

    private class RecordingBinarySender(
        private val failSend: Boolean = false,
        private val failFlush: Boolean = false,
        private val blockSend: Boolean = false,
    ) : BinaryFrameSender {
        var received: ByteArray? = null
        var sentSnapshot: ByteArray? = null
        var flushes = 0

        override suspend fun sendBinary(data: ByteArray) {
            received = data
            sentSnapshot = data.copyOf()
            if (failSend) error("send failure")
            if (blockSend) awaitCancellation()
        }

        override suspend fun flush() {
            flushes++
            if (failFlush) error("flush failure")
        }
    }
}
