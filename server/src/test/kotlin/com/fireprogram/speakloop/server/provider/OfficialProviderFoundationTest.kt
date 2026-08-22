package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.server.config.AppConfig
import com.fireprogram.speakloop.server.config.OfficialProviderConfig
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OfficialProviderFoundationTest {
    private fun configure(codec: AlibabaRealtimeCodec) {
        codec.acceptLifecycle("session.created")
        assertTrue(codec.sessionUpdate().contains("\"turn_detection\":null"))
        codec.acceptLifecycle("session.updated")
    }
    private fun fullAlibaba(
        endpoint: String = "wss://workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen-audio-3.0-realtime-plus",
    ) = OfficialProviderConfig(
        enabled = true,
        workspaceId = "workspace",
        appId = "application",
        apiKey = "top-secret",
        endpoint = endpoint,
        model = "qwen-audio-3.0-realtime-plus",
        activationApproved = true,
        fixedTurnCostFen = 7,
        privacyApprovalId = "privacy-approval",
        termsHash = "a".repeat(64),
        termsApprovedOn = "2026-01-01",
        pricingVersion = "pricing-v1",
        spikeApprovalId = "spike-approval",
        evalApprovalId = "evaluation-approval",
        approvedDialogueSamples = 200,
        approvedAssessmentSamples = 50,
        spikeEvidenceSha256 = "c".repeat(64),
        optionalRecording = false,
        contentLogging = false,
        audioUrl = false,
        training = false,
        ownObjectStorage = false,
    )

    private fun fullTencent(
        endpoint: String = "wss://soe.cloud.tencent.com/soe/api/123456",
    ) = OfficialProviderConfig(
        enabled = true,
        workspaceId = null,
        appId = "123456",
        apiKey = "secret-key",
        endpoint = endpoint,
        model = "16k_en",
        activationApproved = true,
        fixedTurnCostFen = 9,
        privacyApprovalId = "privacy-approval",
        termsHash = "b".repeat(64),
        termsApprovedOn = "2026-01-01",
        pricingVersion = "pricing-v1",
        spikeApprovalId = "spike-approval",
        evalApprovalId = "evaluation-approval",
        approvedDialogueSamples = 200,
        approvedAssessmentSamples = 50,
        spikeEvidenceSha256 = "d".repeat(64),
        optionalRecording = false,
        contentLogging = false,
        audioUrl = false,
        training = false,
        ownObjectStorage = false,
        credentialId = "secret-id",
    )

    @Test
    fun `gate never becomes available and secrets stay redacted`() {
        assertEquals(ProviderAvailability.NOT_IMPLEMENTED, OfficialProviderGate.evaluate("alibaba", fullAlibaba()).availability)
        assertEquals(ProviderAvailability.NOT_IMPLEMENTED, OfficialProviderGate.evaluate("tencent_soe_n", fullTencent()).availability)
        assertEquals(ProviderAvailability.INVALID_CONFIGURATION, OfficialProviderGate.evaluate("unknown", fullAlibaba()).availability)
        assertFalse(fullAlibaba().toString().contains("top-secret"))
        assertFalse(fullAlibaba().safelyCopy().hasCredential())
    }

    @Test
    fun `endpoint gate rejects same-host and app-id attacks`() {
        listOf(
            "wss://workspace.cn-beijing.maas.aliyuncs.com/other",
            "wss://workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?x=1",
            "wss://x@workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen-audio-3.0-realtime-plus",
            "wss://workspace.cn-beijing.maas.aliyuncs.com:443/api-ws/v1/realtime?model=qwen-audio-3.0-realtime-plus",
        ).forEach {
            assertEquals(
                ProviderAvailability.INVALID_CONFIGURATION,
                OfficialProviderGate.evaluate("alibaba", fullAlibaba(it)).availability,
            )
        }
        assertEquals(
            ProviderAvailability.INVALID_CONFIGURATION,
                OfficialProviderGate.evaluate("tencent_soe_n", fullTencent("wss://soe.cloud.tencent.com/soe/api/other")).availability,
        )
    }

    @Test
    fun `gate requires every approval and explicit false retention choice`() {
        val missing = OfficialProviderConfig(
            enabled = true,
            workspaceId = "workspace",
            appId = "application",
            apiKey = "secret",
            endpoint = "wss://workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=model",
            model = "model",
            activationApproved = true,
            fixedTurnCostFen = 7,
        )
        assertEquals(ProviderAvailability.INVALID_CONFIGURATION, OfficialProviderGate.evaluate("alibaba", missing).availability)
        val retained = OfficialProviderConfig(
            enabled = true,
            workspaceId = "workspace",
            appId = "application",
            apiKey = "secret",
            endpoint = "wss://workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=model",
            model = "model",
            activationApproved = true,
            fixedTurnCostFen = 7,
            privacyApprovalId = "privacy",
            termsHash = "a".repeat(64),
            termsApprovedOn = "2026-01-01",
            pricingVersion = "v1",
            spikeApprovalId = "spike",
            evalApprovalId = "eval",
            optionalRecording = false,
            contentLogging = false,
            audioUrl = false,
            training = true,
            ownObjectStorage = false,
        )
        assertEquals(ProviderAvailability.INVALID_CONFIGURATION, OfficialProviderGate.evaluate("alibaba", retained).availability)
    }

    @Test
    fun `environment reads every approval flag but remains not implemented`() {
        val complete = mapOf(
            "ALIBABA_PROVIDER_ENABLED" to "true",
            "ALIBABA_WORKSPACE_ID" to "workspace",
            "ALIBABA_APP_ID" to "application",
            "ALIBABA_API_KEY" to "secret",
            "ALIBABA_REALTIME_ENDPOINT" to "wss://workspace.cn-beijing.maas.aliyuncs.com/api-ws/v1/realtime?model=qwen-audio-3.0-realtime-plus",
            "ALIBABA_REALTIME_MODEL" to "qwen-audio-3.0-realtime-plus",
            "ALIBABA_ACTIVATION_APPROVED" to "true",
            "ALIBABA_FIXED_TURN_COST_FEN" to "7",
            "ALIBABA_PRIVACY_APPROVAL_ID" to "privacy",
            "ALIBABA_TERMS_HASH" to "a".repeat(64),
            "ALIBABA_TERMS_APPROVED_ON" to "2026-01-01",
            "ALIBABA_PRICING_VERSION" to "pricing-v1",
            "ALIBABA_SPIKE_APPROVAL_ID" to "spike",
            "ALIBABA_EVAL_APPROVAL_ID" to "eval",
            "ALIBABA_SPIKE_DIALOGUE_SAMPLES" to "200",
            "ALIBABA_SPIKE_ASSESSMENT_SAMPLES" to "50",
            "ALIBABA_SPIKE_EVIDENCE_SHA256" to "c".repeat(64),
            "ALIBABA_OPTIONAL_RECORDING" to "false",
            "ALIBABA_CONTENT_LOGGING" to "false",
            "ALIBABA_AUDIO_URL" to "false",
            "ALIBABA_TRAINING" to "false",
            "ALIBABA_OWN_OBJECT_STORAGE" to "false",
        )
        val config = AppConfig.fromEnvironment(complete)
        assertEquals(ProviderAvailability.NOT_IMPLEMENTED, OfficialProviderGate.evaluate("alibaba", config.alibaba).availability)
        val missingExplicitFlag = AppConfig.fromEnvironment(complete - "ALIBABA_TRAINING")
        assertEquals(
            ProviderAvailability.INVALID_CONFIGURATION,
            OfficialProviderGate.evaluate("alibaba", missingExplicitFlag.alibaba).availability,
        )
    }

    @Test
    fun `alibaba golden flow is ordered and borrowed audio is wiped`() {
        val codec = AlibabaRealtimeCodec()
        configure(codec)
        val pcm = ByteArray(3_200) { 1 }
        assertTrue(codec.appendPcm(pcm).contains(Base64.getEncoder().encodeToString(ByteArray(3_200) { 1 })))
        assertEquals(2, codec.commit().size)
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"input_audio_buffer.committed"}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"conversation.item.created","item":{"type":"message"}}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"conversation.item.input_audio_transcription.delta","text":"hi","stash":""}"""))
        assertIs<AlibabaEvent.Transcript>(codec.receive("""{"type":"conversation.item.input_audio_transcription.completed","transcript":"hi"}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"response.created"}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"response.output_item.added","item":{"type":"message","status":"in_progress"}}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"conversation.item.created","item":{"type":"message"}}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"response.content_part.added","part":{"type":"audio"}}"""))
        val audio = assertIs<AlibabaEvent.Audio>(
            codec.receive("""{"type":"response.audio.delta","delta":"AAE="}"""),
        )
        lateinit var borrowed: ByteArray
        audio.pcm24k.useBytes {
            borrowed = it
            assertContentEquals(byteArrayOf(0, 1), it)
        }
        assertTrue(borrowed.all { it == 0.toByte() })
        assertIs<AlibabaEvent.Text>(
            codec.receive("""{"type":"response.audio_transcript.done","transcript":"Hello"}"""),
        )
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"response.audio.done"}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"response.content_part.done"}"""))
        assertEquals(AlibabaEvent.Lifecycle, codec.receive("""{"type":"response.output_item.done","item":{"type":"message","status":"completed"}}"""))
        assertEquals(AlibabaEvent.Done, codec.receive("""{"type":"response.done","response":{"status":"completed"}}"""))
        assertFailsWith<IllegalArgumentException> { codec.receive("""{"type":"response.done","response":{"status":"completed"}}""") }
    }

    @Test
    fun `alibaba invalid decoded response and throwing borrower are wiped`() {
        lateinit var invalidDecoded: ByteArray
        val invalid = AlibabaRealtimeCodec {
            ByteArray(3) { 7 }.also { invalidDecoded = it }
        }
        configure(invalid)
        invalid.appendPcm(ByteArray(3_200))
        invalid.commit()
        invalid.receive("""{"type":"input_audio_buffer.committed"}""")
        invalid.receive("""{"type":"conversation.item.created","item":{"type":"message"}}""")
        invalid.receive("""{"type":"response.created"}""")
        invalid.receive("""{"type":"response.output_item.added","item":{"type":"message","status":"in_progress"}}""")
        invalid.receive("""{"type":"conversation.item.created","item":{"type":"message"}}""")
        invalid.receive("""{"type":"response.content_part.added","part":{"type":"audio"}}""")
        assertFailsWith<IllegalArgumentException> {
            invalid.receive("""{"type":"response.audio.delta","delta":"ignored"}""")
        }
        assertTrue(invalidDecoded.all { it == 0.toByte() })

        val valid = AlibabaRealtimeCodec()
        configure(valid)
        valid.appendPcm(ByteArray(3_200))
        valid.commit()
        valid.receive("""{"type":"input_audio_buffer.committed"}""")
        valid.receive("""{"type":"conversation.item.created","item":{"type":"message"}}""")
        valid.receive("""{"type":"response.created"}""")
        valid.receive("""{"type":"response.output_item.added","item":{"type":"message","status":"in_progress"}}""")
        valid.receive("""{"type":"conversation.item.created","item":{"type":"message"}}""")
        valid.receive("""{"type":"response.content_part.added","part":{"type":"audio"}}""")
        val audio = assertIs<AlibabaEvent.Audio>(
            valid.receive("""{"type":"response.audio.delta","delta":"AAE="}"""),
        )
        lateinit var borrowed: ByteArray
        assertFailsWith<IllegalStateException> {
            audio.pcm24k.useBytes {
                borrowed = it
                error("consumer failed")
            }
        }
        assertTrue(borrowed.all { it == 0.toByte() })
    }

    @Test
    fun `alibaba rejects empty completion duplicates and input overflow`() {
        val empty = AlibabaRealtimeCodec()
        configure(empty)
        empty.appendPcm(ByteArray(3_200))
        empty.commit()
        assertFailsWith<IllegalArgumentException> { empty.receive("""{"type":"response.done"}""") }

        val duplicate = AlibabaRealtimeCodec()
        configure(duplicate)
        duplicate.appendPcm(ByteArray(3_200))
        duplicate.commit()
        duplicate.receive("""{"type":"input_audio_buffer.committed"}""")
        duplicate.receive("""{"type":"conversation.item.created","item":{"type":"message"}}""")
        duplicate.receive("""{"type":"response.created"}""")
        duplicate.receive("""{"type":"response.output_item.added","item":{"type":"message","status":"in_progress"}}""")
        duplicate.receive("""{"type":"conversation.item.created","item":{"type":"message"}}""")
        duplicate.receive("""{"type":"response.content_part.added","part":{"type":"audio"}}""")
        duplicate.receive("""{"type":"response.audio_transcript.done","transcript":"one"}""")
        assertFailsWith<IllegalArgumentException> {
            duplicate.receive("""{"type":"response.audio_transcript.done","transcript":"two"}""")
        }

        val overflow = AlibabaRealtimeCodec()
        configure(overflow)
        repeat(120) { overflow.appendPcm(ByteArray(3_200)) }
        assertFailsWith<IllegalArgumentException> { overflow.appendPcm(ByteArray(3_200)) }
    }

    @Test
    fun `soe request uses bounded binary frames and wipes every borrowed frame`() {
        assertFailsWith<IllegalArgumentException> {
            TencentSoeNCodec.prepare("voice", "one two", ByteArray(2))
        }
        assertFailsWith<IllegalArgumentException> {
            TencentSoeNCodec.prepare("voice", "one two three", ByteArray(384_001))
        }
        val caller = ByteArray(3_200) { 4 }
        val request = TencentSoeNCodec.prepare("voice", "one two three", caller)
        caller.fill(9)
        val borrowed = mutableListOf<ByteArray>()
        val payloads = mutableListOf<ByteArray>()
        request.useFrames {
            borrowed += it
            payloads += it.copyOf()
        }
        assertEquals(listOf(1_280, 1_280, 640), payloads.map { it.size })
        assertTrue(payloads.flatMap { it.asIterable() }.all { it == 4.toByte() })
        assertTrue(borrowed.all { frame -> frame.all { it == 0.toByte() } })
        assertEquals("0", request.session.unsignedQueryFields()["voice_format"])
        assertEquals("one two three", request.session.unsignedQueryFields()["ref_text"])
        assertFalse(request.toString().contains("one two three"))
        assertEquals("""{"type":"end"}""", request.endEvent())
    }

    @Test
    fun `soe official nested final shape yields normalized typed evidence`() {
        val evidence = assertIs<CandidateEvidence.Complete>(TencentSoeNCodec.normalize(SOE_GOLDEN, "voice"))
        assertEquals(0.8, evidence.accuracy)
        assertEquals(0.9, evidence.words.single().accuracy)
        assertEquals(0.95, evidence.words.single().phones.single().accuracy)
        assertEquals(100L, evidence.words.single().phones.single().endMs)
    }

    @Test
    fun `soe malformed or incomplete evidence always abstains`() {
        val invalidShapes = listOf(
            """{"final":1,"PronAccuracy":80,"Words":[]}""",
            SOE_GOLDEN.replace("\"final\":1", "\"final\":0"),
            SOE_GOLDEN.replace("\"code\":0", "\"code\":4001"),
            SOE_GOLDEN.replace("\"Words\":[{", "\"Words\":[null,{"),
            SOE_GOLDEN.replace("\"PhoneInfos\":[{", "\"PhoneInfos\":[] , \"ignored\":[{"),
            SOE_GOLDEN.replace("\"PronAccuracy\":80.0", "\"PronAccuracy\":-1.0"),
            SOE_GOLDEN.replace("false", "\"false\""),
        )
        invalidShapes.forEachIndexed { index, value ->
            assertEquals(CandidateEvidence.Abstained, TencentSoeNCodec.normalize(value, "voice"), "case $index")
        }
        assertEquals(CandidateEvidence.Abstained, TencentSoeNCodec.normalize(SOE_GOLDEN, "another-voice"))
    }

    @Test
    fun `fixed cost is server allowlisted only`() {
        assertEquals(7, ProviderCostPolicy(mapOf("alibaba" to 7)).fixedCostFen("alibaba"))
        assertFailsWith<IllegalArgumentException> { ProviderCostPolicy(mapOf("alibaba" to 20_001)) }
        assertFailsWith<ProviderUnavailableException> {
            ProviderCostPolicy(mapOf("alibaba" to 7)).fixedCostFen("tencent")
        }
    }

    private companion object {
        val SOE_GOLDEN = """
            {
              "code":0,
              "voice_id":"voice",
              "final":1,
              "result":{
                "PronAccuracy":80.0,
                "PronFluency":0.8,
                "PronCompletion":1.0,
                "Words":[{
                  "Word":"hello",
                  "ReferenceWord":"hello_0",
                  "PronAccuracy":90.0,
                  "PronFluency":0.9,
                  "MemBeginTime":0,
                  "MemEndTime":100,
                  "MatchTag":0,
                  "PhoneInfos":[{
                    "Phone":"hh",
                    "ReferencePhone":"hh",
                    "PronAccuracy":95.0,
                    "MemBeginTime":0,
                    "MemEndTime":100,
                    "Stress":false,
                    "DetectedStress":false,
                    "MatchTag":0
                  }]
                }]
              }
            }
        """.trimIndent()
    }
}
