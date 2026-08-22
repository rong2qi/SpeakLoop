package com.fireprogram.speakloop.audio

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder

class AndroidAudioRecordSource : AudioSource {
 private val lock=Any();private var record:AudioRecord?=null
 override fun start(){val size=maxOf(AudioRecord.getMinBufferSize(16_000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT),3200);synchronized(lock){check(record==null);val made=AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,16_000,AudioFormat.CHANNEL_IN_MONO,AudioFormat.ENCODING_PCM_16BIT,size);try{check(made.state==AudioRecord.STATE_INITIALIZED);made.startRecording();record=made}catch(e:Throwable){made.runCatching{release()};throw e}}}
 override fun readFrame():ByteArray {val frame=ByteArray(3200);try{var offset=0;var zero=0;while(offset<frame.size){val current=synchronized(lock){record}?:throw AudioReadException("Audio capture stopped");when(val n=current.read(frame,offset,frame.size-offset)){in 1..Int.MAX_VALUE->{offset+=n;zero=0};0->{if(++zero>MAX_ZERO_READS)throw AudioReadException("Audio capture did not produce data");Thread.yield()};else->throw AudioReadException("Audio capture error")}};return frame}catch(e:Throwable){frame.fill(0);throw e}}
 override fun stopAndRelease(){synchronized(lock){val old=record;record=null;old?.runCatching{stop()};old?.runCatching{release()}}}
 private companion object{const val MAX_ZERO_READS=3}
}
class AudioReadException(message:String):IllegalStateException(message)
