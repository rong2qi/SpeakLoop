package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceStatus
import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.server.config.OfficialProviderConfig
import java.security.SecureRandom
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OfficialAdapterSafetyTest {
    private fun alibaba() = OfficialProviderConfig(
        enabled=true, workspaceId="workspace", appId="app", apiKey="secret-do-not-log",
        endpoint="wss://workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen-audio-3.0-realtime-plus", model="qwen-audio-3.0-realtime-plus",
        activationApproved=true, fixedTurnCostFen=7, privacyApprovalId="privacy", termsHash="a".repeat(64), termsApprovedOn="2026-01-01", pricingVersion="v1", spikeApprovalId="spike", evalApprovalId="eval", approvedDialogueSamples=200, approvedAssessmentSamples=50, spikeEvidenceSha256="b".repeat(64), optionalRecording=false,contentLogging=false,audioUrl=false,training=false,ownObjectStorage=false,
    )
    private fun tencent() = OfficialProviderConfig(
        enabled=true, workspaceId=null, appId="123456", apiKey="secret-key", credentialId="secret-id",
        endpoint="wss://soe.cloud.tencent.com/soe/api/123456", model="16k_en", activationApproved=true, fixedTurnCostFen=9, privacyApprovalId="privacy", termsHash="a".repeat(64), termsApprovedOn="2026-01-01", pricingVersion="v1", spikeApprovalId="spike", evalApprovalId="eval", approvedDialogueSamples=200, approvedAssessmentSamples=50, spikeEvidenceSha256="b".repeat(64), optionalRecording=false,contentLogging=false,audioUrl=false,training=false,ownObjectStorage=false,
    )
    @Test fun `missing spike blocks before dial`() = runTest {
        var dials = 0
        val blocked = alibaba().safelyCopy().also { /* safe copy intentionally removes secret */ }
        val provider = AlibabaDialogueProvider(blocked, OfficialWebSocketDialer { dials++; error("must not dial") })
        assertEquals(ProviderAvailability.INVALID_CONFIGURATION, provider.capability().availability)
        assertFailsWith<ProviderPreDispatchException> { provider.respond(ProviderTurnRequest("s","t","",ByteArray(3200),AudioTurnKind.CONVERSATION)) }
        assertEquals(0, dials)
    }
    @Test fun `alibaba lifecycle uses fake dialer and never exposes bearer`() = runTest {
        val connection = RecordingConnection(listOf(
            OfficialWebSocketEvent.Text("{\"type\":\"session.created\"}"), OfficialWebSocketEvent.Text("{\"type\":\"session.updated\"}"),
            OfficialWebSocketEvent.Text("{\"type\":\"input_audio_buffer.committed\"}"), OfficialWebSocketEvent.Text("{\"type\":\"conversation.item.created\",\"item\":{\"type\":\"message\"}}"),
            OfficialWebSocketEvent.Text("{\"type\":\"conversation.item.input_audio_transcription.completed\",\"transcript\":\"user words\"}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.created\"}"), OfficialWebSocketEvent.Text("{\"type\":\"response.output_item.added\",\"item\":{\"type\":\"message\",\"status\":\"in_progress\"}}"),
            OfficialWebSocketEvent.Text("{\"type\":\"conversation.item.created\",\"item\":{\"type\":\"message\"}}"), OfficialWebSocketEvent.Text("{\"type\":\"response.content_part.added\",\"part\":{\"type\":\"audio\"}}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.audio_transcript.delta\",\"delta\":\"hel\"}"), OfficialWebSocketEvent.Text("{\"type\":\"response.audio.delta\",\"delta\":\"AAE=\"}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.audio_transcript.done\",\"transcript\":\"hello\"}"), OfficialWebSocketEvent.Text("{\"type\":\"response.audio.done\"}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.content_part.done\"}"), OfficialWebSocketEvent.Text("{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"message\",\"status\":\"completed\"}}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.done\",\"response\":{\"status\":\"completed\"}}"),
        ))
        var request: OfficialWebSocketRequest? = null
        val response = AlibabaDialogueProvider(alibaba(), OfficialWebSocketDialer { request=it; connection }).respond(ProviderTurnRequest("s","t","",ByteArray(3200),AudioTurnKind.CONVERSATION))
        assertEquals("hello",response.assistantText); assertTrue(connection.sentText.any { it.contains("input_audio_buffer.append") })
        assertEquals("user words", response.transcript)
        assertFalse(request.toString().contains("secret-do-not-log")); assertFalse(connection.toString().contains("secret-do-not-log"))
    }
    @Test fun `alibaba text lifecycle completes without audio commit`() = runTest {
        val connection = RecordingConnection(listOf(
            OfficialWebSocketEvent.Text("{\"type\":\"session.created\"}"), OfficialWebSocketEvent.Text("{\"type\":\"session.updated\"}"),
            OfficialWebSocketEvent.Text("{\"type\":\"conversation.item.created\",\"item\":{\"type\":\"message\"}}"), OfficialWebSocketEvent.Text("{\"type\":\"response.created\"}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.output_item.added\",\"item\":{\"type\":\"message\",\"status\":\"in_progress\"}}"), OfficialWebSocketEvent.Text("{\"type\":\"conversation.item.created\",\"item\":{\"type\":\"message\"}}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.content_part.added\",\"part\":{\"type\":\"text\"}}"), OfficialWebSocketEvent.Text("{\"type\":\"response.text.done\",\"text\":\"answer\"}"),
            OfficialWebSocketEvent.Text("{\"type\":\"response.content_part.done\"}"), OfficialWebSocketEvent.Text("{\"type\":\"response.output_item.done\",\"item\":{\"type\":\"message\",\"status\":\"completed\"}}"), OfficialWebSocketEvent.Text("{\"type\":\"response.done\",\"response\":{\"status\":\"completed\"}}"),
        ))
        val response = AlibabaDialogueProvider(alibaba(), OfficialWebSocketDialer { connection }).respond(ProviderTurnRequest("s","t","hello",null,AudioTurnKind.CONVERSATION))
        assertEquals("hello", response.transcript); assertEquals("answer", response.assistantText)
        assertFalse(connection.sentText.any { it.contains("input_audio_buffer.commit") })
    }
    @Test fun `tencent signature URL encodes and redacts secrets`() {
        val request=tencentRequest(tencent(),"voice","hello world",false,1_700_000_000,SecureRandom(byteArrayOf(1,2,3)))
        assertTrue(request.toString().contains("redacted")); assertFalse(request.toString().contains("secret-key")); assertFalse(request.toString().contains("ref_text"))
    }
    @Test fun `tencent weekly is advertised only through streaming transport`() = runTest {
        val provider = TencentSoeNAssessmentProvider(tencent(), OfficialWebSocketDialer { error("not used by capability check") })
        assertTrue(provider.supports(AudioTurnKind.WEEKLY_READING)); assertTrue(provider.supports(AudioTurnKind.WEEKLY_FREE_SPEECH))
        assertTrue(provider.capability().features.contains("weekly_reading_streaming"))
    }
    @Test fun `tencent weekly stream opens before capture and paces owned pcm through final`() = runTest {
        val voice = "voice-stream-1"
        val connection = StreamingConnection(
            ArrayDeque(listOf(
                OfficialWebSocketEvent.Text("{\"code\":0,\"voice_id\":\"$voice\",\"final\":0}"),
                OfficialWebSocketEvent.Text("{\"code\":0,\"voice_id\":\"$voice\",\"final\":1,\"result\":{}}"),
            )),
        )
        var request: OfficialWebSocketRequest? = null
        var nowNanos = 0L
        val paced = mutableListOf<Long>()
        val provider = TencentSoeNAssessmentProvider(
            config = tencent(),
            dialer = OfficialWebSocketDialer { request = it; connection },
            epochSeconds = { 1_700_000_000 },
            random = SecureRandom(byteArrayOf(1, 2, 3, 4)),
            voiceIdFactory = { voice },
            monotonicNanos = { nowNanos },
            paceDelayMs = { millis -> paced += millis; nowNanos += millis * 1_000_000L },
        )
        val upload = provider.open(
            StreamingAssessmentOpen(
                sessionId = "session",
                turnId = "turn",
                referenceText = "I enjoy visiting the park",
                kind = AudioTurnKind.WEEKLY_READING,
            ),
        )
        assertTrue(requireNotNull(request).url.contains("ref_text=I%20enjoy%20visiting%20the%20park"))

        upload.writePcm(ByteArray(3_200) { 1 })
        upload.writePcm(ByteArray(3_200) { 2 })
        val response = upload.finish()

        assertEquals(listOf(1_280, 1_280, 1_280, 1_280, 1_280), connection.binarySnapshots.map(ByteArray::size))
        assertTrue(connection.binarySnapshots[0].all { it == 1.toByte() })
        assertTrue(connection.binarySnapshots[1].all { it == 1.toByte() })
        assertTrue(connection.binarySnapshots[2].take(640).all { it == 1.toByte() })
        assertTrue(connection.binarySnapshots[2].drop(640).all { it == 2.toByte() })
        assertTrue(connection.binarySnapshots[3].all { it == 2.toByte() })
        assertTrue(connection.binarySnapshots[4].all { it == 2.toByte() })
        assertEquals(listOf(40L, 40L, 40L, 40L), paced)
        assertTrue(connection.binaryBorrowed.all { bytes -> bytes.all { it == 0.toByte() } })
        assertEquals(listOf("{\"type\":\"end\"}"), connection.sentText)
        assertEquals(6, connection.flushes)
        assertTrue(connection.closed)
        assertEquals(PronunciationEvidenceStatus.ABSTAINED, response.evidence.status)
    }
    @Test fun `official event diagnostics never expose provider content`() {
        val raw = "private transcript sentinel"
        assertFalse(OfficialWebSocketEvent.Text(raw).toString().contains(raw))
        assertFalse(OfficialWebSocketRequest("wss://example.invalid/?secret=sentinel").toString().contains("sentinel"))
    }
    private class RecordingConnection(events:List<OfficialWebSocketEvent>): OfficialWebSocketConnection {
        private val queued=ArrayDeque(events); val sentText=mutableListOf<String>()
        override suspend fun sendText(value:String) { sentText+=value }
        override suspend fun sendBinary(value:ByteArray) { value.fill(0) }
        override suspend fun receive():OfficialWebSocketEvent = queued.removeFirstOrNull() ?: OfficialWebSocketEvent.Closed
        override fun close() = Unit
    }
    private class StreamingConnection(
        private val queued: ArrayDeque<OfficialWebSocketEvent>,
    ) : OfficialWebSocketConnection {
        val binarySnapshots = mutableListOf<ByteArray>()
        val binaryBorrowed = mutableListOf<ByteArray>()
        val sentText = mutableListOf<String>()
        var flushes = 0
        var closed = false
        override suspend fun sendText(value: String) { sentText += value }
        override suspend fun sendBinary(value: ByteArray) {
            binaryBorrowed += value
            binarySnapshots += value.copyOf()
        }
        override suspend fun flush() { flushes++ }
        override suspend fun receive(): OfficialWebSocketEvent = queued.removeFirstOrNull() ?: OfficialWebSocketEvent.Closed
        override fun close() { closed = true }
    }
}
