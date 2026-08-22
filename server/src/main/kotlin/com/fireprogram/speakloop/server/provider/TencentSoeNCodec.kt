package com.fireprogram.speakloop.server.provider

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

private const val SOE_MAX_PCM_BYTES = 384_000
private const val SOE_MAX_RESULT_CHARS = 1_000_000
private const val SOE_RECOMMENDED_FRAME_BYTES = 1_280
private val SCRIPTED_ENGLISH_WORD = Regex("[A-Za-z]+(?:['-][A-Za-z]+)*")
private val SAFE_PROVIDER_ID = Regex("[A-Za-z0-9_-]{1,128}")

data class CandidatePhone(
    val phone: String,
    val referencePhone: String,
    val accuracy: Double,
    val startMs: Long,
    val endMs: Long,
    val stress: Boolean,
    val detectedStress: Boolean,
    val matchTag: Int,
)

data class CandidateWord(
    val word: String,
    val referenceWord: String,
    val accuracy: Double,
    val fluency: Double,
    val startMs: Long,
    val endMs: Long,
    val matchTag: Int,
    val phones: List<CandidatePhone>,
)

sealed interface CandidateEvidence {
    data class Complete(
        val accuracy: Double,
        val fluency: Double,
        val completion: Double,
        val words: List<CandidateWord>,
    ) : CandidateEvidence

    data object Abstained : CandidateEvidence
}

class SoeSessionSpec internal constructor(
    val voiceId: String,
    private val referenceText: String,
) {
    val evalMode: Int = 1
    val recMode: Int = 0
    val voiceFormat: Int = 0
    val serverEngineType: String = "16k_en"

    internal fun unsignedQueryFields(): Map<String, String> = mapOf(
        "voice_id" to voiceId,
        "eval_mode" to evalMode.toString(),
        "rec_mode" to recMode.toString(),
        "voice_format" to voiceFormat.toString(),
        "server_engine_type" to serverEngineType,
        "ref_text" to referenceText,
    )

    override fun toString(): String =
        "SoeSessionSpec(voiceId=<configured>,referenceText=<redacted>,evalMode=$evalMode,recMode=$recMode,voiceFormat=$voiceFormat,serverEngineType=$serverEngineType)"
}

/** Owns the assessment PCM and exposes only bounded, wipe-after-callback binary frames. */
class PreparedSoeRequest internal constructor(
    val session: SoeSessionSpec,
    private var pcm: ByteArray?,
) : AutoCloseable {
    fun useFrames(block: (ByteArray) -> Unit) {
        val source = pcm ?: throw IllegalStateException("assessment PCM already consumed")
        pcm = null
        try {
            var offset = 0
            while (offset < source.size) {
                val size = minOf(SOE_RECOMMENDED_FRAME_BYTES, source.size - offset)
                val frame = source.copyOfRange(offset, offset + size)
                try {
                    block(frame)
                } finally {
                    frame.fill(0)
                }
                offset += size
            }
        } finally {
            source.fill(0)
        }
    }

    /** Provider transport uses this overload so no second copy is made from caller PCM. */
    suspend fun useFramesSuspend(block: suspend (ByteArray) -> Unit) {
        val source = pcm ?: throw IllegalStateException("assessment PCM already consumed")
        pcm = null
        try {
            var offset = 0
            while (offset < source.size) {
                val size = minOf(SOE_RECOMMENDED_FRAME_BYTES, source.size - offset)
                val frame = source.copyOfRange(offset, offset + size)
                try { block(frame) } finally { frame.fill(0) }
                offset += size
            }
        } finally { source.fill(0) }
    }

    fun endEvent(): String = """{"type":"end"}"""

    override fun close() {
        pcm?.fill(0)
        pcm = null
    }

    override fun toString(): String = "PreparedSoeRequest(session=$session,pcm=<redacted>)"
}

object TencentSoeNCodec {
    /** The current SOE-N API table defines raw PCM as voice_format=0. */
    const val REC_MODE = 0
    const val VOICE_FORMAT_PCM = 0

    fun prepare(
        voiceId: String,
        reference: String,
        pcm: ByteArray,
    ): PreparedSoeRequest {
        val words = reference.trim().split(Regex("\\s+")).filter(String::isNotBlank)
        require(voiceId.matches(SAFE_PROVIDER_ID)) { "voice id is invalid" }
        require(words.size in 3..12 && words.all { it.matches(SCRIPTED_ENGLISH_WORD) }) {
            "reference must contain 3 to 12 English words"
        }
        require(pcm.size in 2..SOE_MAX_PCM_BYTES && pcm.size % 2 == 0) { "PCM length is invalid" }
        return PreparedSoeRequest(SoeSessionSpec(voiceId, reference), pcm.copyOf())
    }

    /** Free speech has no reference text and uses the provider's mode=3 envelope. */
    fun prepareFree(voiceId: String, pcm: ByteArray): PreparedSoeRequest {
        require(voiceId.matches(SAFE_PROVIDER_ID)) { "voice id is invalid" }
        require(pcm.size in 2..SOE_MAX_PCM_BYTES && pcm.size % 2 == 0) { "PCM length is invalid" }
        return PreparedSoeRequest(SoeSessionSpec(voiceId, ""), pcm.copyOf())
    }

    fun normalize(raw: String, expectedVoiceId: String): CandidateEvidence {
        if (!expectedVoiceId.matches(SAFE_PROVIDER_ID)) return CandidateEvidence.Abstained
        if (raw.length !in 1..SOE_MAX_RESULT_CHARS) return CandidateEvidence.Abstained
        val top = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: return CandidateEvidence.Abstained
        if (
            top["code"]?.jsonPrimitive?.intOrNull != 0 ||
            top["final"]?.jsonPrimitive?.intOrNull != 1 ||
            top["voice_id"]?.jsonPrimitive?.content != expectedVoiceId
        ) {
            return CandidateEvidence.Abstained
        }
        val result = top["result"] as? JsonObject ?: return CandidateEvidence.Abstained
        val accuracy = finiteDouble(result, "PronAccuracy") ?: return CandidateEvidence.Abstained
        val fluency = finiteDouble(result, "PronFluency") ?: return CandidateEvidence.Abstained
        val completion = finiteDouble(result, "PronCompletion") ?: return CandidateEvidence.Abstained
        if (accuracy !in 0.0..100.0 || fluency !in 0.0..1.0 || completion !in 0.0..1.0) {
            return CandidateEvidence.Abstained
        }

        val rawWords = result["Words"] as? JsonArray ?: return CandidateEvidence.Abstained
        if (rawWords.size !in 1..30) return CandidateEvidence.Abstained
        val words = ArrayList<CandidateWord>(rawWords.size)
        for (rawWord in rawWords) {
            val wordObject = rawWord as? JsonObject ?: return CandidateEvidence.Abstained
            val word = parseWord(wordObject) ?: return CandidateEvidence.Abstained
            words += word
        }
        return CandidateEvidence.Complete(
            accuracy = accuracy / 100.0,
            fluency = fluency,
            completion = completion,
            words = words,
        )
    }

    private fun parseWord(value: JsonObject): CandidateWord? {
        val start = value["MemBeginTime"]?.jsonPrimitive?.longOrNull ?: return null
        val end = value["MemEndTime"]?.jsonPrimitive?.longOrNull ?: return null
        val accuracy = finiteDouble(value, "PronAccuracy") ?: return null
        val fluency = finiteDouble(value, "PronFluency") ?: return null
        val matchTag = value["MatchTag"]?.jsonPrimitive?.intOrNull ?: return null
        val word = safeText(value, "Word", allowEmpty = false) ?: return null
        val referenceWord = safeText(value, "ReferenceWord", allowEmpty = true) ?: return null
        if (start < 0 || end < start || accuracy !in 0.0..100.0 || fluency !in 0.0..1.0 || matchTag !in 0..5) {
            return null
        }
        val rawPhones = value["PhoneInfos"] as? JsonArray ?: return null
        if (rawPhones.size !in 1..64) return null
        val phones = ArrayList<CandidatePhone>(rawPhones.size)
        for (rawPhone in rawPhones) {
            val phoneObject = rawPhone as? JsonObject ?: return null
            val phone = parsePhone(phoneObject, start, end) ?: return null
            phones += phone
        }
        return CandidateWord(word, referenceWord, accuracy / 100.0, fluency, start, end, matchTag, phones)
    }

    private fun parsePhone(value: JsonObject, wordStart: Long, wordEnd: Long): CandidatePhone? {
        val start = value["MemBeginTime"]?.jsonPrimitive?.longOrNull ?: return null
        val end = value["MemEndTime"]?.jsonPrimitive?.longOrNull ?: return null
        val accuracy = finiteDouble(value, "PronAccuracy") ?: return null
        val matchTag = value["MatchTag"]?.jsonPrimitive?.intOrNull ?: return null
        val stress = strictBoolean(value["Stress"] as? JsonPrimitive) ?: return null
        val detectedStress = strictBoolean(value["DetectedStress"] as? JsonPrimitive) ?: return null
        val phone = safeText(value, "Phone", allowEmpty = false) ?: return null
        val referencePhone = safeText(value, "ReferencePhone", allowEmpty = true) ?: return null
        if (
            start < wordStart || end < start || end > wordEnd ||
            accuracy !in 0.0..100.0 || matchTag !in 0..5
        ) {
            return null
        }
        return CandidatePhone(phone, referencePhone, accuracy / 100.0, start, end, stress, detectedStress, matchTag)
    }

    private fun finiteDouble(value: JsonObject, name: String): Double? =
        value[name]?.jsonPrimitive?.doubleOrNull?.takeIf(Double::isFinite)

    private fun strictBoolean(value: JsonPrimitive?): Boolean? =
        value?.takeUnless { it.isString }?.booleanOrNull

    private fun safeText(value: JsonObject, name: String, allowEmpty: Boolean): String? {
        val text = runCatching { value[name]?.jsonPrimitive?.content }.getOrNull() ?: return null
        if ((!allowEmpty && text.isBlank()) || text.length > 128 || text.any { it.code < 32 }) return null
        return text
    }
}
