package com.fireprogram.speakloop.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class AudioTurnControllerTest {
    @Test fun `permission and user gesture gate start`() { val source = FakeSource(); val c = AudioTurnController(source); c.onResumed(); assertFails { c.userStart(false, true) }; assertFails { c.userStart(true, false) }; assertEquals(0, source.starts) }
    @Test fun `start failure releases and remains inactive`() { val source = FakeSource(startError = true); val c = AudioTurnController(source); c.onResumed(); assertFails { c.userStart(true, true) }; assertEquals(1, source.releases); assertFails { c.nextFrame() } }
    @Test fun `bad frame and read error stop and abort once`() { val bad = FakeSource(frame = ByteArray(1)); var aborts = 0; val c = AudioTurnController(bad) { aborts++ }; c.onResumed(); c.userStart(true, true); assertFails { c.nextFrame() }; c.cancel(); assertEquals(1, bad.releases); assertEquals(1, aborts)
        val broken = FakeSource(readError = true); val d = AudioTurnController(broken); d.onResumed(); d.userStart(true, true); assertFails { d.nextFrame() }; assertEquals(1, broken.releases) }
    @Test fun `pause focus and double stop are idempotent`() { val source = FakeSource(); var aborts = 0; val c = AudioTurnController(source) { aborts++ }; c.onResumed(); c.userStart(true, true); c.onPausedOrFocusLostOrError(); c.onPausedOrFocusLostOrError(); c.stop(); assertEquals(1, source.releases); assertEquals(1, aborts) }
    private class FakeSource(val startError: Boolean = false, val readError: Boolean = false, val frame: ByteArray = ByteArray(3200)) : AudioSource { var starts = 0; var releases = 0; override fun start() { starts++; if (startError) error("start") }; override fun readFrame(): ByteArray { if (readError) error("read"); return frame }; override fun stopAndRelease() { releases++ } }
    private fun assertFails(block: () -> Unit) { try { block(); throw AssertionError("expected failure") } catch (_: IllegalStateException) {} catch (_: IllegalArgumentException) {} }
}
