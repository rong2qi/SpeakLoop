package com.fireprogram.speakloop.audio

import org.junit.Assert.*
import org.junit.Test

class AudioFocusLeaseLedgerTest {
    @Test fun `old same owner cleanup cannot release a rotated lease`() {
        val ledger=AudioFocusLeaseLedger(); val old=ledger.grant(AudioFocusOwner.PLAYBACK); val current=ledger.grant(AudioFocusOwner.PLAYBACK)
        assertNotEquals(old,current); assertFalse(ledger.release(old)); assertEquals(current,ledger.activeLease())
        assertTrue(ledger.release(current)); ledger.invalidate(); assertNull(ledger.activeLease())
    }
    @Test fun `loss invalidates every outstanding lease`() {
        val ledger=AudioFocusLeaseLedger(); val capture=ledger.grant(AudioFocusOwner.CAPTURE); ledger.invalidate()
        assertFalse(ledger.release(capture)); assertNull(ledger.activeLease())
    }
}
