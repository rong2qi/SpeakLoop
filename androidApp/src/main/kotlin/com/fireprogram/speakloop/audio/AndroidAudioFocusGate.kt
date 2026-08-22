package com.fireprogram.speakloop.audio

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.AudioAttributes

/** Small foreground audio-focus gate; any loss uses the same synchronous emergency-stop path. */
enum class AudioFocusOwner { CAPTURE, PLAYBACK }
data class AudioFocusLease(val owner:AudioFocusOwner,val id:Long)
interface AudioFocusPort { fun request(owner:AudioFocusOwner):AudioFocusLease?; fun abandon(lease:AudioFocusLease); fun abandonAll() }
/** Pure identity ledger: delayed cleanups may only release the exact lease they acquired. */
class AudioFocusLeaseLedger {
    private var nextId=0L; private var active:AudioFocusLease?=null
    fun activeLease():AudioFocusLease?=active
    fun grant(owner:AudioFocusOwner):AudioFocusLease=AudioFocusLease(owner,++nextId).also { active=it }
    fun release(lease:AudioFocusLease):Boolean=active==lease
    fun invalidate(){ active=null }
}
class AndroidAudioFocusGate(context: Context, private val onLoss: () -> Unit) : AudioFocusPort {
    private val manager = context.getSystemService(AudioManager::class.java)
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY).build())
        .setOnAudioFocusChangeListener { change ->
            // LOSS values are negative but are not an ordered severity scale: match each documented loss.
            when (change) {
                AudioManager.AUDIOFOCUS_LOSS,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> { invalidateFromLoss(); onLoss() }
            }
        }
        .build()
    private val ledger=AudioFocusLeaseLedger()
    @Synchronized override fun request(owner:AudioFocusOwner): AudioFocusLease? {
        if(ledger.activeLease()?.owner!=owner && ledger.activeLease()!=null) manager.abandonAudioFocusRequest(request)
        val granted=manager.requestAudioFocus(request)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        return if(granted) ledger.grant(owner) else { ledger.invalidate(); null }
    }
    @Synchronized override fun abandon(lease:AudioFocusLease) { if(ledger.release(lease)) { manager.abandonAudioFocusRequest(request); ledger.invalidate() } }
    @Synchronized override fun abandonAll() { manager.abandonAudioFocusRequest(request); ledger.invalidate() }
    @Synchronized private fun invalidateFromLoss() { ledger.invalidate() }
}
