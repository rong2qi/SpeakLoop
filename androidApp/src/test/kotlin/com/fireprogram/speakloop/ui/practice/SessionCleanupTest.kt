package com.fireprogram.speakloop.ui.practice

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SessionCleanupTest {
    @Test fun `hung server close still closes channel and only once`() = runTest {
        var channelCloses = 0
        val cleanup = SessionCleanup(this, { awaitCancellation() }, { channelCloses++ }, timeoutMs = 10)
        val job = cleanup.launch(); assertNull(cleanup.launch())
        withTimeout(1_000) { job!!.join() }
        assertEquals(1, channelCloses)
    }
    @Test fun `throwing server close still closes channel`() = runTest {
        val closed = CompletableDeferred<Unit>()
        val cleanup = SessionCleanup(this, { error("network") }, { closed.complete(Unit) })
        cleanup.launch(); withTimeout(1_000) { closed.await() }
    }
}
