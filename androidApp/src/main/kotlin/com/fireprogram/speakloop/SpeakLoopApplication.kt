package com.fireprogram.speakloop

import android.app.Application
import com.fireprogram.speakloop.app.AppContainer
import kotlinx.coroutines.launch

class SpeakLoopApplication : Application() {
    lateinit var container: AppContainer; private set
    override fun onCreate() { super.onCreate(); container = AppContainer(this); container.scope.launch {
        container.favorites.cleanupLegacyArtifacts()
        val rows=container.practiceRepository.allFavorites()
        // WRITING never became durable; FAILED has no valid file by contract. READY is retained.
        rows.filter{it.state==com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_WRITING || it.state==com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_FAILED}.forEach{ container.favorites.delete(it.favoriteId); container.practiceRepository.setFavorite(it.favoriteId, com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_FAILED, "收藏写入未完成") }
        container.favorites.reconcile(rows.filter{it.state==com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_READY || it.state==com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_UNAVAILABLE}.map{it.favoriteId}.toSet())
        rows.filter{it.state==com.fireprogram.speakloop.data.local.HistoryState.FAVORITE_READY && !container.favorites.exists(it.favoriteId)}.forEach{container.practiceRepository.markFavoriteUnavailable(it.favoriteId)}
        container.historyDeletion.recoverPending()
    } }
    override fun onTerminate() { container.close(); super.onTerminate() }
}
