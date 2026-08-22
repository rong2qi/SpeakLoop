package com.fireprogram.speakloop.server.provider

import java.util.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val ALIBABA_INPUT_FRAME_BYTES = 3_200
private const val ALIBABA_MAX_INPUT_FRAMES = 120
private const val ALIBABA_MAX_EVENT_CHARS = 1_000_000
private const val ALIBABA_MAX_OUTPUT_BYTES = 1_152_000
private const val ALIBABA_MAX_TEXT_CHARS = 20_000

/** A single-owner response buffer. Borrowed bytes are always wiped when [useBytes] returns. */
class OwnedPcm24k private constructor(private var bytes: ByteArray?) : AutoCloseable {
    fun useBytes(block: (ByteArray) -> Unit) {
        val value = bytes ?: throw IllegalStateException("audio already consumed")
        bytes = null
        try {
            block(value)
        } finally {
            value.fill(0)
        }
    }

    override fun close() {
        bytes?.fill(0)
        bytes = null
    }

    companion object {
        fun copyOf(source: ByteArray): OwnedPcm24k = OwnedPcm24k(source.copyOf())
    }
}

class AlibabaRealtimeCodec internal constructor(
    private val decodeAudio: (String) -> ByteArray,
) {
    constructor() : this({ Base64.getDecoder().decode(it) })

    enum class State { NEW, CONFIGURED, APPENDING, RESPONDING, DONE, CLOSED }

    private var inputFrames = 0
    private var outputBytes = 0
    private var transcriptSeen = false
    private var textSeen = false
    private var responseContentSeen = false
    private var sessionCreated = false
    private var sessionUpdated = false
    private var responseCreated = false
    private var outputItemSeen = false
    private var contentPartSeen = false
    private var inputCommitted = false
    private var conversationItems = 0
    private var audioSeen = false
    private var audioDone = false
    private var contentPartDone = false
    private var outputItemDone = false
    private var inputMode: InputMode? = null

    private enum class InputMode { AUDIO, TEXT }

    var state: State = State.NEW
        private set

    fun sessionUpdate(): String {
        ensureState(State.NEW, State.CONFIGURED)
        if (!sessionCreated || sessionUpdated) fail()
        state = State.CONFIGURED
        return """{"type":"session.update","session":{"input_audio_format":"pcm","output_audio_format":"pcm","turn_detection":null,"modalities":["text","audio"]}}"""
    }
    /** Strict adapter-only lifecycle; no provider payload is retained. */
    fun acceptLifecycle(type: String) {
        when (type) {
            "session.created" -> if (state != State.NEW || sessionCreated) fail() else sessionCreated = true
            "session.updated" -> if (!sessionCreated || state != State.CONFIGURED || sessionUpdated) fail() else sessionUpdated = true
            else -> fail()
        }
    }
    fun textInputCommitted() {
        if (!sessionUpdated || state != State.CONFIGURED) fail()
        inputMode = InputMode.TEXT
        state = State.RESPONDING
    }

    fun appendPcm(frame: ByteArray): String {
        ensureState(State.CONFIGURED, State.APPENDING)
        if (sessionCreated && !sessionUpdated) fail()
        if (frame.size != ALIBABA_INPUT_FRAME_BYTES || inputFrames >= ALIBABA_MAX_INPUT_FRAMES) fail()
        val owned = frame.copyOf()
        return try {
            val encoded = Base64.getEncoder().encodeToString(owned)
            inputFrames += 1
            state = State.APPENDING
            """{"type":"input_audio_buffer.append","audio":"$encoded"}"""
        } finally {
            owned.fill(0)
        }
    }

    fun commit(): List<String> {
        ensureState(State.APPENDING)
        if (inputFrames == 0) fail()
        inputMode = InputMode.AUDIO
        state = State.RESPONDING
        return listOf(
            """{"type":"input_audio_buffer.commit"}""",
            """{"type":"response.create"}""",
        )
    }

    fun receive(raw: String): AlibabaEvent {
        ensureState(State.RESPONDING)
        if (raw.length !in 1..ALIBABA_MAX_EVENT_CHARS) fail()
        val envelope = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrElse { fail() }
        return when (envelope["type"]?.jsonPrimitive?.content) {
            "input_audio_buffer.committed" -> lifecycleEvent("input_audio_buffer.committed", envelope)
            "conversation.item.created" -> lifecycleEvent("conversation.item.created", envelope)
            "response.created" -> lifecycleEvent("response.created", envelope)
            "response.output_item.added" -> lifecycleEvent("response.output_item.added", envelope)
            "response.content_part.added" -> lifecycleEvent("response.content_part.added", envelope)
            "response.audio.delta" -> receiveAudio(envelope["delta"]?.jsonPrimitive?.content)
            "conversation.item.input_audio_transcription.delta" -> {
                if (inputMode != InputMode.AUDIO || transcriptSeen) fail()
                boundedFragment(envelope["text"]?.jsonPrimitive?.content)
                boundedFragment(envelope["stash"]?.jsonPrimitive?.content, allowEmpty = true)
                AlibabaEvent.Lifecycle
            }
            "conversation.item.input_audio_transcription.completed" -> {
                if (inputMode != InputMode.AUDIO) fail()
                if (transcriptSeen) fail()
                transcriptSeen = true
                AlibabaEvent.Transcript(boundedText(envelope["transcript"]?.jsonPrimitive?.content))
            }
            "response.audio_transcript.delta", "response.text.delta" -> {
                if (!contentPartSeen || textSeen) fail()
                boundedFragment(envelope["delta"]?.jsonPrimitive?.content)
                AlibabaEvent.Lifecycle
            }
            "response.audio_transcript.done" -> {
                if (!contentPartSeen || textSeen) fail()
                textSeen = true
                responseContentSeen = true
                AlibabaEvent.Text(boundedText(envelope["transcript"]?.jsonPrimitive?.content))
            }
            "response.text.done" -> {
                if (!contentPartSeen || textSeen) fail()
                textSeen = true
                responseContentSeen = true
                AlibabaEvent.Text(boundedText(envelope["text"]?.jsonPrimitive?.content))
            }
            "response.audio.done" -> {
                if (!contentPartSeen || !audioSeen || audioDone) fail()
                audioDone = true
                AlibabaEvent.Lifecycle
            }
            "response.content_part.done" -> {
                if (!contentPartSeen || contentPartDone || !textSeen || (audioSeen && !audioDone)) fail()
                contentPartDone = true
                AlibabaEvent.Lifecycle
            }
            "response.output_item.done" -> {
                val item = envelope["item"]?.jsonObject ?: fail()
                if (!contentPartDone || outputItemDone || item["type"]?.jsonPrimitive?.content != "message" || item["status"]?.jsonPrimitive?.content != "completed") fail()
                outputItemDone = true
                AlibabaEvent.Lifecycle
            }
            "response.done" -> {
                if (!responseCreated || !responseContentSeen || !contentPartDone || !outputItemDone) fail()
                if (envelope["response"]?.jsonObject?.get("status")?.jsonPrimitive?.content != "completed") fail()
                state = State.DONE
                AlibabaEvent.Done
            }
            else -> fail()
        }
    }
    private fun lifecycleEvent(type: String, envelope: kotlinx.serialization.json.JsonObject): AlibabaEvent = when (type) {
        "input_audio_buffer.committed" -> {
            if (inputMode != InputMode.AUDIO || inputCommitted || responseCreated) fail()
            inputCommitted = true
            AlibabaEvent.Lifecycle
        }
        "conversation.item.created" -> {
            if (responseCreated && !outputItemSeen) fail()
            val itemType = envelope["item"]?.jsonObject?.get("type")?.jsonPrimitive?.content
            if (itemType != "message") fail()
            conversationItems += 1
            if (conversationItems > 2) fail()
            AlibabaEvent.Lifecycle
        }
        "response.created" -> {
            if (responseCreated || (inputMode == InputMode.AUDIO && !inputCommitted) || conversationItems == 0) fail()
            responseCreated = true
            AlibabaEvent.Lifecycle
        }
        "response.output_item.added" -> {
            if (!responseCreated || outputItemSeen) fail()
            val item = envelope["item"]?.jsonObject ?: fail()
            if (item["type"]?.jsonPrimitive?.content != "message" || item["status"]?.jsonPrimitive?.content != "in_progress") fail()
            outputItemSeen = true
            AlibabaEvent.Lifecycle
        }
        "response.content_part.added" -> {
            if (!outputItemSeen || contentPartSeen) fail()
            val partType = envelope["part"]?.jsonObject?.get("type")?.jsonPrimitive?.content
            if (partType !in setOf("audio", "text")) fail()
            contentPartSeen = true
            AlibabaEvent.Lifecycle
        }
        else -> fail()
    }

    private fun receiveAudio(encoded: String?): AlibabaEvent.Audio {
        if (!contentPartSeen || audioDone || encoded.isNullOrEmpty() || encoded.length > ALIBABA_MAX_EVENT_CHARS) fail()
        val decoded = runCatching { decodeAudio(encoded) }.getOrElse { fail() }
        try {
            if (
                decoded.isEmpty() ||
                decoded.size % 2 != 0 ||
                decoded.size > ALIBABA_MAX_OUTPUT_BYTES - outputBytes
            ) {
                fail()
            }
            val owner = OwnedPcm24k.copyOf(decoded)
            outputBytes += decoded.size
            audioSeen = true
            responseContentSeen = true
            return AlibabaEvent.Audio(owner)
        } finally {
            decoded.fill(0)
        }
    }

    private fun boundedText(value: String?): String {
        if (
            value.isNullOrBlank() ||
            value.length > ALIBABA_MAX_TEXT_CHARS ||
            value.any { it.code < 32 && it != '\n' && it != '\t' }
        ) {
            fail()
        }
        return value
    }

    private fun boundedFragment(value: String?, allowEmpty: Boolean = false) {
        if (value == null || (!allowEmpty && value.isEmpty()) || value.length > ALIBABA_MAX_TEXT_CHARS || value.any { it.code < 32 && it != '\n' && it != '\t' }) fail()
    }

    private fun ensureState(vararg allowed: State) {
        if (state !in allowed) fail()
    }

    override fun toString(): String =
        "AlibabaRealtimeCodec(state=$state,inputFrames=$inputFrames,outputBytes=$outputBytes)"

    fun close() {
        state = State.CLOSED
    }

    private fun fail(): Nothing {
        close()
        throw IllegalArgumentException("Invalid Alibaba realtime event")
    }
}

sealed interface AlibabaEvent {
    data object Lifecycle : AlibabaEvent
    data class Audio(val pcm24k: OwnedPcm24k) : AlibabaEvent
    data class Transcript(val value: String) : AlibabaEvent
    data class Text(val value: String) : AlibabaEvent
    data object Done : AlibabaEvent
}
