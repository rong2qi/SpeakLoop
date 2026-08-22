package com.fireprogram.speakloop.server.provider

import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.PhoneEvidenceV1
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceStatus
import com.fireprogram.speakloop.contract.v1.PronunciationEvidenceV1
import com.fireprogram.speakloop.contract.v1.ProviderCapability
import com.fireprogram.speakloop.contract.v1.ProviderAvailability
import com.fireprogram.speakloop.contract.v1.WordEvidenceV1
import com.fireprogram.speakloop.server.config.OfficialProviderConfig
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val MAX_PROVIDER_EVENTS = 1_000
private const val TENCENT_FRAME_BYTES = 1_280

class AlibabaDialogueProvider(
    private val config: OfficialProviderConfig,
    private val dialer: OfficialWebSocketDialer = KtorOfficialWebSocketDialer,
) : DialogueProvider {
    override val providerId = "alibaba"
    override fun capability(): ProviderCapability = gateCapability("Alibaba Qwen Realtime", OfficialProviderGate.evaluate(providerId, config, true))
    override suspend fun respond(request: ProviderTurnRequest): ProviderTurnResponse {
        requireGate(providerId, config)
        val pcm = request.audioPcm16
        if (pcm != null && (pcm.size !in 3_200..(3_200 * 120) || pcm.size % 3_200 != 0)) throw ProviderPreDispatchException("Invalid dialogue audio")
        if (pcm == null && request.text.length !in 1..20_000) throw ProviderPreDispatchException("Invalid dialogue text")
        val socket = dialSafely(dialer, OfficialWebSocketRequest(config.endpoint!!, config.withBearer()))
        val codec = AlibabaRealtimeCodec(); val output = ArrayList<ByteArray>(); var transcript = if (pcm == null) request.text else ""; var text = ""
        try {
            codec.acceptLifecycle(expectAlibaba(socket))
            socket.sendText(codec.sessionUpdate())
            codec.acceptLifecycle(expectAlibaba(socket))
            if (pcm != null) {
                var offset = 0
                while (offset < pcm.size) {
                    val frame = pcm.copyOfRange(offset, offset + 3_200)
                    try { socket.sendText(codec.appendPcm(frame)); socket.flush() } finally { frame.fill(0) }
                    offset += 3_200
                }
            } else {
                socket.sendText("{\"type\":\"conversation.item.create\",\"item\":{\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":${Json.encodeToString(request.text)}]}}")
                codec.textInputCommitted()
            }
            if (pcm != null) for (event in codec.commit()) socket.sendText(event)
            else socket.sendText("{\"type\":\"response.create\"}")
            var received = 0
            while (received++ < MAX_PROVIDER_EVENTS && codec.state != AlibabaRealtimeCodec.State.DONE) {
                when (val event = socket.receive()) {
                    is OfficialWebSocketEvent.Text -> when (val parsed = codec.receive(event.value)) {
                        is AlibabaEvent.Audio -> parsed.pcm24k.useBytes { output += it.copyOf() }
                        is AlibabaEvent.Transcript -> transcript = parsed.value
                        is AlibabaEvent.Text -> text = parsed.value
                        AlibabaEvent.Lifecycle -> Unit
                        AlibabaEvent.Done -> Unit
                    }
                    else -> throw ProviderTransportException()
                }
            }
            if (codec.state != AlibabaRealtimeCodec.State.DONE || text.isBlank() || (pcm != null && transcript.isBlank())) throw ProviderTransportException()
            val bytes = joinAndWipe(output)
            return ProviderTurnResponse(transcript, text, bytes, 24_000)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: ProviderPreDispatchException) { throw e }
        catch (_: Throwable) { throw ProviderTransportException() }
        finally { output.forEach { it.fill(0) }; codec.close(); socket.close() }
    }
    private fun OfficialProviderConfig.withBearer(): Map<String, String> { var header: String? = null; withCredential { header = "Bearer ${it.reveal()}" }; return mapOf("Authorization" to requireNotNull(header)) }
}

class TencentSoeNAssessmentProvider(
    private val config: OfficialProviderConfig,
    private val dialer: OfficialWebSocketDialer = KtorOfficialWebSocketDialer,
    private val epochSeconds: () -> Long = { System.currentTimeMillis() / 1_000 },
    private val random: SecureRandom = SecureRandom(),
    private val voiceIdFactory: () -> String = { randomVoiceId(random) },
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val paceDelayMs: suspend (Long) -> Unit = { delay(it) },
) : StreamingAssessmentProvider {
    override val providerId = "tencent_soe_n"
    override fun capability(): ProviderCapability = gateCapability(
        "Tencent SOE-N", OfficialProviderGate.evaluate(providerId, config, true),
        features = listOf("scripted_assessment", "weekly_reading_streaming", "weekly_free_speech_streaming"),
    )
    override fun supports(kind: AudioTurnKind): Boolean = kind in setOf(AudioTurnKind.SCRIPTED, AudioTurnKind.WEEKLY_READING, AudioTurnKind.WEEKLY_FREE_SPEECH)
    override suspend fun assess(request: AssessmentTurnRequest): AssessmentResponse {
        requireGate(providerId, config)
        val free = request.kind == AudioTurnKind.WEEKLY_FREE_SPEECH
        if (request.kind !in setOf(AudioTurnKind.SCRIPTED, AudioTurnKind.WEEKLY_READING, AudioTurnKind.WEEKLY_FREE_SPEECH)) throw ProviderPreDispatchException("Unsupported assessment operation")
        if (request.kind == AudioTurnKind.WEEKLY_READING || free) throw ProviderPreDispatchException("WEEKLY_REALTIME_PACING_UNAVAILABLE")
        // 40ms per frame leaves a conservative handshake/response margin inside the 20s collection TTL.
        if (((request.pcm16.size + TENCENT_FRAME_BYTES - 1) / TENCENT_FRAME_BYTES) * 40L > 8_000L) throw ProviderPreDispatchException("PACED_UPLOAD_EXCEEDS_TTL")
        val voiceId = voiceIdFactory()
        val prepared = if (free) TencentSoeNCodec.prepareFree(voiceId, request.pcm16) else TencentSoeNCodec.prepare(voiceId, request.referenceText ?: throw ProviderPreDispatchException("Reference unavailable"), request.pcm16)
        try {
            val ws = tencentRequest(config, voiceId, if (free) "" else requireNotNull(request.referenceText), free, epochSeconds(), random)
            val socket = dialSafely(dialer, ws)
            try {
                expectTencentHandshake(socket, voiceId)
                var sent = 0
                prepared.useFramesSuspend { frame -> socket.sendBinary(frame); socket.flush(); sent += frame.size; delay(40) }
                socket.sendText(prepared.endEvent()); socket.flush()
                if (sent != request.pcm16.size) throw ProviderTransportException()
                repeat(MAX_PROVIDER_EVENTS) {
                    val event = socket.receive() as? OfficialWebSocketEvent.Text ?: throw ProviderTransportException()
                    val raw = event.value
                    val final = tencentFinal(raw, voiceId)
                    if (final) {
                        val candidate = TencentSoeNCodec.normalize(raw, voiceId)
                        return assessmentFrom(candidate, config.model!!, free)
                    }
                }
                throw ProviderTransportException()
            } finally { socket.close() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (e: ProviderPreDispatchException) { throw e }
        catch (_: Throwable) { throw ProviderTransportException() }
        finally { prepared.close() }
    }
    /**
     * The streaming primitive is deliberately private to the route's future
     * transactional path.  It opens only after all local validation and the
     * official handshake; callers must treat every later error as dispatched.
     */
    override suspend fun open(request: StreamingAssessmentOpen): AssessmentUpload {
        requireGate(providerId, config)
        val free=request.kind==AudioTurnKind.WEEKLY_FREE_SPEECH
        if(request.kind !in setOf(AudioTurnKind.SCRIPTED,AudioTurnKind.WEEKLY_READING,AudioTurnKind.WEEKLY_FREE_SPEECH)) throw ProviderPreDispatchException("Unsupported assessment operation")
        val voiceId=voiceIdFactory()
        try {
            val probe=if(free) TencentSoeNCodec.prepareFree(voiceId,ByteArray(2)) else TencentSoeNCodec.prepare(voiceId,request.referenceText?:throw ProviderPreDispatchException("Reference unavailable"),ByteArray(2))
            probe.close()
            val socket=dialSafely(dialer,tencentRequest(config,voiceId,if(free)"" else requireNotNull(request.referenceText),free,epochSeconds(),random))
            try { expectTencentHandshake(socket,voiceId); return TencentStreamingUpload(socket,voiceId,config.model!!,free,monotonicNanos,paceDelayMs) }
            catch(t:Throwable){ socket.close(); throw t }
        } catch(c:CancellationException){throw c}
        catch(e:ProviderPreDispatchException){throw e}
        catch(_:Throwable){throw ProviderTransportException()}
    }
}

private class TencentStreamingUpload(private val socket:OfficialWebSocketConnection,private val voiceId:String,private val model:String,private val free:Boolean,private val monotonicNanos:()->Long,private val paceDelayMs:suspend(Long)->Unit):AssessmentUpload {
    private var remainder=ByteArray(0); private var closed=false; private var nextDue=monotonicNanos()
    override suspend fun writePcm(bytes:ByteArray) {
        check(!closed); require(bytes.isNotEmpty()&&bytes.size%2==0)
        val merged=ByteArray(remainder.size+bytes.size)
        try { remainder.copyInto(merged);bytes.copyInto(merged,remainder.size); remainder.fill(0); remainder=ByteArray(0)
            var offset=0
            while(merged.size-offset>=TENCENT_FRAME_BYTES){ sendOwned(merged.copyOfRange(offset,offset+TENCENT_FRAME_BYTES));offset+=TENCENT_FRAME_BYTES }
            remainder=merged.copyOfRange(offset,merged.size)
        } finally { merged.fill(0) }
    }
    private suspend fun sendOwned(frame:ByteArray){
        try {
            val waitNanos=(nextDue-monotonicNanos()).coerceAtLeast(0)
            if(waitNanos>0) paceDelayMs((waitNanos+999_999L)/1_000_000L)
            socket.sendBinary(frame);socket.flush()
            nextDue=maxOf(nextDue+40_000_000L,monotonicNanos())
        } finally { frame.fill(0) }
    }
    override suspend fun finish():AssessmentResponse { check(!closed); try { if(remainder.isNotEmpty()){val tail=remainder;remainder=ByteArray(0);sendOwned(tail)};socket.sendText("{\"type\":\"end\"}");socket.flush();repeat(MAX_PROVIDER_EVENTS){val raw=(socket.receive() as? OfficialWebSocketEvent.Text)?.value?:throw ProviderTransportException();if(tencentFinal(raw,voiceId))return assessmentFrom(TencentSoeNCodec.normalize(raw,voiceId),model,free)};throw ProviderTransportException() } finally { close() } }
    override suspend fun abort(){close()}
    override fun close(){if(!closed){closed=true;remainder.fill(0);remainder=ByteArray(0);socket.close()}}
    override fun toString()="TencentStreamingUpload(<redacted>)"
}

private fun requireGate(id: String, config: OfficialProviderConfig) {
    val gate = OfficialProviderGate.evaluate(id, config, true)
    if (gate.availability.name != "AVAILABLE") throw ProviderPreDispatchException("Official provider is not activated")
}
private fun gateCapability(name: String, gate: ProviderGate, features: List<String> = emptyList(), extraReasons: List<String> = emptyList()) = ProviderCapability(if (name.startsWith("Alibaba")) "alibaba" else "tencent_soe_n", name, gate.availability, listOf("wss"), features, gate.reasons + extraReasons)
private suspend fun dialSafely(dialer: OfficialWebSocketDialer, request: OfficialWebSocketRequest): OfficialWebSocketConnection = try { dialer.dial(request) }
catch (cancelled: CancellationException) { throw cancelled }
catch (_: Throwable) { throw ProviderTransportException() }

private suspend fun expectAlibaba(socket: OfficialWebSocketConnection): String {
    val value = (socket.receive() as? OfficialWebSocketEvent.Text)?.value ?: throw ProviderTransportException()
    val type = runCatching { Json.parseToJsonElement(value).jsonObject["type"]?.jsonPrimitive?.content }.getOrNull()
    if (type !in setOf("session.created", "session.updated")) throw ProviderTransportException()
    return requireNotNull(type)
}
private fun joinAndWipe(chunks: List<ByteArray>): ByteArray { val result = ByteArray(chunks.sumOf { it.size }); var at=0; chunks.forEach { it.copyInto(result, at); at += it.size; it.fill(0) }; return result }

/** Builds a signed URL without exposing canonical fields in diagnostics. */
internal fun tencentRequest(c: OfficialProviderConfig, voiceId: String, reference: String, free: Boolean, now: Long, random: SecureRandom): OfficialWebSocketRequest {
    val nonce = random.nextInt(900_000_000) + 100_000_000
    val fields = sortedMapOf(
        "eval_mode" to if (free) "3" else "1", "expired" to (now + 300).toString(), "nonce" to nonce.toString(),
        "rec_mode" to "0", "ref_text" to if (free) "" else reference, "score_coeff" to "4.0", "secretid" to c.credentialId!!,
        "sentence_info_enabled" to "0", "server_engine_type" to c.model!!, "timestamp" to now.toString(),
        "voice_format" to "0", "voice_id" to voiceId,
    )
    val path = "soe.cloud.tencent.com/soe/api/${c.appId}"
    val canonical = "$path?" + fields.entries.joinToString("&") { "${it.key}=${it.value}" }
    var key: String? = null; c.withCredential { key = it.reveal() }
    val signature = Base64.getEncoder().encodeToString(Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(requireNotNull(key).toByteArray(UTF_8), "HmacSHA1")) }.doFinal(canonical.toByteArray(UTF_8)))
    val encoded = (fields + ("signature" to signature)).entries.joinToString("&") { "${urlEncode(it.key)}=${urlEncode(it.value)}" }
    return OfficialWebSocketRequest("wss://$path?$encoded")
}
private fun urlEncode(value: String) = URLEncoder.encode(value, UTF_8).replace("+", "%20")
private fun randomVoiceId(random: SecureRandom) = ByteArray(16).also(random::nextBytes).joinToString("") { "%02x".format(it) }
private suspend fun expectTencentHandshake(socket: OfficialWebSocketConnection, voiceId: String) { val text=(socket.receive() as? OfficialWebSocketEvent.Text)?.value?:throw ProviderTransportException(); if (!tencentCodeAndVoice(text, voiceId)) throw ProviderTransportException() }
private fun tencentFinal(text:String, voice:String):Boolean { val o=runCatching{Json.parseToJsonElement(text).jsonObject}.getOrNull()?:return false; return o["final"]?.jsonPrimitive?.content=="1" && tencentCodeAndVoice(text,voice) }
private fun tencentCodeAndVoice(text:String, voice:String):Boolean { val o=runCatching{Json.parseToJsonElement(text).jsonObject}.getOrNull()?:return false; return o["code"]?.jsonPrimitive?.content=="0" && o["voice_id"]?.jsonPrimitive?.content==voice }
private fun assessmentFrom(candidate: CandidateEvidence, model: String, free: Boolean): AssessmentResponse = when(candidate) {
    CandidateEvidence.Abstained -> AssessmentResponse(evidence=PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED,providerId="tencent_soe_n",modelVersion=model,abstainReason="PROVIDER_EVIDENCE_INCOMPLETE"),modelVersion=model)
    is CandidateEvidence.Complete -> {
        if (free) return AssessmentResponse(evidence=PronunciationEvidenceV1(PronunciationEvidenceStatus.ABSTAINED,providerId="tencent_soe_n",modelVersion=model,abstainReason="FREE_SPEECH_VALID_DURATION_UNPROVEN"),modelVersion=model)
        val words=candidate.words.map { WordEvidenceV1(it.word,it.accuracy*100,it.startMs,it.endMs,it.phones.map { p -> PhoneEvidenceV1(p.phone,p.accuracy*100,p.matchTag != 0) }) }
        val valid=if(free) candidate.words.filter { it.endMs >= it.startMs && it.matchTag in 0..4 }.sumOf { it.endMs-it.startMs }.takeIf { it > 0 } else null
        AssessmentResponse(evidence=PronunciationEvidenceV1(PronunciationEvidenceStatus.CONFIRMED,providerId="tencent_soe_n",modelVersion=model,integrity=candidate.completion,words=words),modelVersion=model,freeSpeechFluency=if(free) candidate.fluency*100 else null,validSpeechMs=valid)
    }
}
