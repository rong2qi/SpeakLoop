package com.fireprogram.speakloop.audio

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

sealed interface LocalQaTtsResult { data object Started:LocalQaTtsResult; data object Unavailable:LocalQaTtsResult }
interface LocalQaTtsPort:AutoCloseable { fun speak(text:String,generation:Long,onDone:()->Unit):LocalQaTtsResult; fun stop() }

/** Device-only QA fallback. It never downloads voices, persists audio, or runs in production. */
class AndroidLocalQaTtsPlayer(context:Context, private val enabled:Boolean):LocalQaTtsPort {
    private val closed=AtomicBoolean(false); @Volatile private var ready=false; @Volatile private var voice:Voice?=null
    private val callbacks=java.util.concurrent.ConcurrentHashMap<String,()->Unit>()
    @Suppress("UNNECESSARY_LATEINIT")
    private lateinit var tts:TextToSpeech
    init { tts=TextToSpeech(context.applicationContext) { status ->
        if(status==TextToSpeech.SUCCESS && enabled) {
            voice=tts.voices?.firstOrNull { it.locale.language==Locale.US.language && it.locale.country==Locale.US.country && !it.isNetworkConnectionRequired }
            ready=voice!=null
        }
    }; tts.setOnUtteranceProgressListener(object:UtteranceProgressListener(){
        override fun onStart(utteranceId:String) = Unit
        override fun onDone(utteranceId:String) { callbacks.remove(utteranceId)?.invoke() }
        @Deprecated("Deprecated in Java") override fun onError(utteranceId:String) { callbacks.remove(utteranceId)?.invoke() }
    }) }
    override fun speak(text:String,generation:Long,onDone:()->Unit):LocalQaTtsResult {
        val selected=voice
        if(!enabled || closed.get() || !ready || selected==null || text.isBlank()) return LocalQaTtsResult.Unavailable
        val id="speakloop-localqa-$generation"; callbacks[id]=onDone
        tts.voice=selected; val result=tts.speak(text,TextToSpeech.QUEUE_FLUSH,Bundle(),id)
        if(result!=TextToSpeech.SUCCESS) { callbacks.remove(id); return LocalQaTtsResult.Unavailable }
        return LocalQaTtsResult.Started
    }
    override fun stop(){ callbacks.clear(); runCatching { tts.stop() } }
    override fun close(){ if(closed.compareAndSet(false,true)) { stop(); tts.shutdown() } }
}
