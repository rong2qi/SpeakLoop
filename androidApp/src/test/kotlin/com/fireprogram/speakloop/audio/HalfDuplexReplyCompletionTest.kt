package com.fireprogram.speakloop.audio

import org.junit.Assert.*
import org.junit.Test

class HalfDuplexReplyCompletionTest {
    @Test fun `reply completion clears awaiting only and cannot stop a newer playback generation`() {
        val d=HalfDuplexAudioCoordinator({}, {}, {})
        assertTrue(d.beginCapture()); val reply=d.captureStoppedAwaiting()!!; d.replyCompleted(reply); assertEquals(HalfDuplexState.Idle,d.state())
        assertTrue(d.beginCapture()); val second=d.captureStoppedAwaiting()!!; val token=d.beginPlayback(HalfDuplexState.Source.ASSISTANT_PCM,second)!!
        d.replyCompleted(second); assertEquals(HalfDuplexState.Playing(HalfDuplexState.Source.ASSISTANT_PCM,token),d.state())
    }
}
