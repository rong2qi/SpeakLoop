package com.fireprogram.speakloop.ui.practice

import com.fireprogram.speakloop.audio.*
import com.fireprogram.speakloop.contract.v1.*
import com.fireprogram.speakloop.data.local.*
import com.fireprogram.speakloop.network.*
import com.fireprogram.speakloop.security.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.*
import org.junit.Assert.*
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * These deliberately use a real repository, vault and encrypted-favourite store.
 * Latches are protocol barriers, never timing sleeps: every interleaving is explicit.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FavoriteSaveClaimTest {
    private val dispatcher=StandardTestDispatcher()
    @Before fun main() { Dispatchers.setMain(dispatcher) }
    @After fun reset() { Dispatchers.resetMain() }

    @Test fun `repository create barrier cannot save B clip into A or mutate B feedback`()=runTest(dispatcher) {
        val dao=MemoryDao(blockCreate=true); val repo=EncryptedHistoryRepository(dao,IdentityCrypto)
        val fixture=store(); val store=fixture.store; val root=fixture.root; val vm=PracticeViewModel(repository=repo,favorites=store)
        val sessionA=repo.openPracticeSession(1); vm.installLocalSessionForTest(sessionA)
        val a=retained(1); vm.installRecorderForTest(a.first); vm.setScreenForProductTest(PracticeScreenState.Feedback("A"))
        vm.saveFavorite(); runCurrent(); assertTrue(dao.createEntered.await(2,TimeUnit.SECONDS))

        val sessionB=repo.openPracticeSession(2); val b=retained(2)
        vm.resetSessionForTest(); vm.installLocalSessionForTest(sessionB); vm.installRecorderForTest(b.first)
        val bFeedback=PracticeScreenState.Feedback("B"); vm.setScreenForProductTest(bFeedback)
        dao.releaseCreate.complete(Unit); awaitMain(dao,fixture)

        assertEquals(bFeedback,vm.state.value)
        assertEquals(1,dao.favorites.size); val row=dao.favorites.single()
        assertEquals(sessionA,row.sessionId); assertEquals(HistoryState.FAVORITE_READY,row.state)
        val bytes=File(root,"${row.favoriteId}.favorite.enc").readBytes()
        assertTrue("A bytes must be the only persisted source",bytes.any { it==1.toByte() }); assertFalse("B bytes leaked into A favourite",bytes.any { it==2.toByte() })
        a.first.discardLocalNow(); b.first.discardLocalNow()
    }

    @Test fun `new clip on same owner makes old expected clip claim fail with no ready file`()=runTest(dispatcher) {
        val dao=MemoryDao(blockCreate=true); val repo=EncryptedHistoryRepository(dao,IdentityCrypto); val fixture=store(); val store=fixture.store; val root=fixture.root; val vm=PracticeViewModel(repository=repo,favorites=store)
        val session=repo.openPracticeSession(1); vm.installLocalSessionForTest(session)
        val first=retained(3); vm.installRecorderForTest(first.first); vm.setScreenForProductTest(PracticeScreenState.Feedback("first"))
        vm.saveFavorite();runCurrent();assertTrue(dao.createEntered.await(2,TimeUnit.SECONDS))
        // start() clears FEEDBACK_RETAINED synchronously, then owns an actual new committed clip.
        val second=retainedOn(first.first,4); vm.installRecorderForTest(second.first)
        vm.installPendingForTest("new-turn",AudioTurnKind.CONVERSATION,false)
        val newFeedback=PracticeScreenState.Feedback("new card");vm.setScreenForProductTest(newFeedback)
        dao.releaseCreate.complete(Unit);awaitMain(dao,null)

        assertEquals(1,dao.favorites.size); val row=dao.favorites.single()
        assertEquals(HistoryState.FAVORITE_FAILED,row.state)
        assertFalse(store.exists(row.favoriteId)); assertFalse(File(root,"${row.favoriteId}.favorite.enc.part").exists())
        assertEquals("old save failure must not clobber a newer same-owner card",newFeedback,vm.state.value)
        second.first.discardLocalNow()
    }

    @Test fun `old failed save is inert after Finished and replacement session`()=runTest(dispatcher) {
        val dao=MemoryDao(blockCreate=true); val repo=EncryptedHistoryRepository(dao,IdentityCrypto); val fixture=store(FailingStreamingCrypto); val vm=PracticeViewModel(repository=repo,favorites=fixture.store)
        val sessionA=repo.openPracticeSession(1);vm.installLocalSessionForTest(sessionA);val old=retained(5);vm.installRecorderForTest(old.first);vm.setScreenForProductTest(PracticeScreenState.Feedback("old"))
        vm.saveFavorite();runCurrent();assertTrue(dao.createEntered.await(2,TimeUnit.SECONDS))
        vm.finishSession(); assertEquals(PracticeScreenState.Finished,vm.state.value)
        val sessionB=repo.openPracticeSession(2); val newer=retained(6)
        vm.resetSessionForTest();vm.installLocalSessionForTest(sessionB);vm.installRecorderForTest(newer.first);val feedback=PracticeScreenState.Feedback("replacement");vm.setScreenForProductTest(feedback)
        dao.releaseCreate.complete(Unit);awaitMain(dao,null)

        assertEquals(feedback,vm.state.value); assertEquals(1,dao.favorites.size);assertEquals(HistoryState.FAVORITE_FAILED,dao.favorites.single().state)
        newer.first.discardLocalNow()
    }

    @Test fun `synchronous double tap creates and saves exactly one favourite row`()=runTest(dispatcher) {
        val dao=MemoryDao();val repo=EncryptedHistoryRepository(dao,IdentityCrypto);val fixture=store();val store=fixture.store;val vm=PracticeViewModel(repository=repo,favorites=store)
        val session=repo.openPracticeSession(1);vm.installLocalSessionForTest(session);val clip=retained(7);vm.installRecorderForTest(clip.first);vm.setScreenForProductTest(PracticeScreenState.Feedback("card"))
        vm.saveFavorite();vm.saveFavorite();runCurrent();awaitMain(dao,fixture)
        assertEquals(1,dao.createCalls);assertEquals(1,dao.favorites.size);assertEquals(HistoryState.FAVORITE_READY,dao.favorites.single().state);assertTrue(store.exists(dao.favorites.single().favoriteId))
    }

    private suspend fun TestScope.awaitMain(dao:MemoryDao,fixture:StoreFixture?) {
        repeat(64) { runCurrent(); if(dao.updated.isCompleted) return }
        fixture?.let { assertEquals("candidate promotion must happen before its repository state",0,it.moved.count) }
        assertTrue("repository state update must complete",dao.updated.isCompleted)
    }

    private suspend fun TestScope.retainedOn(owner:RecordingTurnCoordinator, byte:Int):Pair<RecordingTurnCoordinator,RecordingHandle> {
        // The test's coordinator source is reusable and emits the next configured byte.
        val source=(ownerSource[owner] ?: error("missing source")); val channel=(ownerChannel[owner] ?: error("missing channel")); source.next=byte.toByte();channel.resetAudioBarrier()
        var handle:RecordingHandle?=null;assertTrue("start",owner.start(true,true,true,true,AudioTurnKind.CONVERSATION,onStarted={handle=it}));assertTrue("audio frame was appended and sent",channel.audioSent.await(2,TimeUnit.SECONDS));assertTrue("stop",owner.stop());owner.onResultCompleted(handle!!.turnId);return owner to handle!!
    }
    private val ownerSource=java.util.IdentityHashMap<RecordingTurnCoordinator,ReusableSource>()
    private val ownerChannel=java.util.IdentityHashMap<RecordingTurnCoordinator,CaptureChannel>()
    private suspend fun TestScope.retained(byte:Int):Pair<RecordingTurnCoordinator,RecordingHandle> {
        val source=ReusableSource(byte.toByte());val channel=CaptureChannel();val owner=RecordingTurnCoordinator(channel,source,this,object:Clock{override fun nowMs()=0L},captureDispatcher=Dispatchers.Default,favoriteWorkDispatcher=UnconfinedTestDispatcher(testScheduler));ownerSource[owner]=source;ownerChannel[owner]=channel
        return retainedOn(owner,byte)
    }

    private data class StoreFixture(val store:EncryptedFavoriteAudioStore,val root:File,val moved:CountDownLatch)
    private fun store(crypto:StreamingCryptoEngine=PassThroughStreamingCrypto):StoreFixture { val root=Files.createTempDirectory("favorite-claim").toFile();val moved=CountDownLatch(1);return StoreFixture(EncryptedFavoriteAudioStore(root,crypto){from,to->moved.countDown();from.renameTo(to)},root,moved) }

    private class ReusableSource(initial:Byte):AudioSource { @Volatile var frame=CountDownLatch(1);@Volatile var next=initial;private var released=false;private var reads=0;override fun start(){released=false;reads=0;frame=CountDownLatch(1)};override fun readFrame():ByteArray { if(reads++==0){frame.countDown();return ByteArray(3200){next}};while(!released)Thread.yield();throw CancellationException("released") };override fun stopAndRelease(){released=true} }
    private class NoopChannel:PracticeChannel { override suspend fun connect(endpoint:WebSocketEndpoint,accessToken:String,sessionId:String,lastAckedSequence:Long){};override suspend fun send(message:ClientDialogueMessage){};override suspend fun sendAudioFrame(bytes:ByteArray){};override suspend fun receive():ServerDialogueMessage?=null;override suspend fun close(){} }
    private class CaptureChannel:PracticeChannel { @Volatile var audioSent=CountDownLatch(1);fun resetAudioBarrier(){audioSent=CountDownLatch(1)};override suspend fun connect(endpoint:WebSocketEndpoint,accessToken:String,sessionId:String,lastAckedSequence:Long){};override suspend fun send(message:ClientDialogueMessage){};override suspend fun sendAudioFrame(bytes:ByteArray){audioSent.countDown()};override suspend fun receive():ServerDialogueMessage?=null;override suspend fun close(){} }
    private class MemoryDao(private val blockCreate:Boolean=false):HistoryDao {
        val sessions=MutableStateFlow<List<PracticeSessionEntity>>(emptyList());val favorites=mutableListOf<FavoriteAudioEntity>();var createCalls=0;val createEntered=CountDownLatch(1);val releaseCreate=CompletableDeferred<Unit>();val updated=CompletableDeferred<Unit>()
        override suspend fun insertSession(entity:PracticeSessionEntity){sessions.value=sessions.value+entity};override suspend fun finishSession(id:String,endedAtMs:Long,state:Int){sessions.value=sessions.value.map{if(it.localSessionId==id)it.copy(endedAtMs=endedAtMs,lifecycleState=state)else it}};override suspend fun updateSessionContent(id:String,cipher:ByteArray)=1;override suspend fun session(id:String)=sessions.value.firstOrNull{it.localSessionId==id}
        override suspend fun insertTurn(entity:PracticeTurnEntity)=1L
        override suspend fun insertFavorite(entity:FavoriteAudioEntity){createCalls++;favorites+=entity;createEntered.countDown();if(blockCreate)releaseCreate.await()}
        override suspend fun updateFavorite(id:String,state:Int,cipher:ByteArray){favorites.replaceAll{if(it.favoriteId==id)it.copy(state=state,contentCipher=cipher)else it};updated.complete(Unit)};override suspend fun markSessionDelete(id:String,state:Int){}
        override fun sessions():Flow<List<PracticeSessionEntity>> = sessions;override fun turns(id:String):Flow<List<PracticeTurnEntity>> = flowOf(emptyList());override fun favorites(id:String):Flow<List<FavoriteAudioEntity>> = flowOf(favorites.filter{it.sessionId==id});override suspend fun allFavorites()=favorites.toList();override suspend fun favorite(id:String)=favorites.firstOrNull{it.favoriteId==id};override suspend fun sessionsWithDeleteState(state:Int)=emptyList<PracticeSessionEntity>();override suspend fun deleteFavorite(id:String){favorites.removeAll{it.favoriteId==id}};override suspend fun deleteSession(id:String){};override suspend fun deleteEverything(){favorites.clear();sessions.value=emptyList()}
    }
    private object IdentityCrypto:CryptoEngine { override fun encrypt(domain:CryptoDomain,recordId:String,fieldType:String,plaintext:ByteArray)=plaintext.copyOf();override fun decrypt(domain:CryptoDomain,recordId:String,fieldType:String,envelope:ByteArray)=envelope.copyOf() }
    private object PassThroughStreamingCrypto:StreamingCryptoEngine { override fun encrypting(recordId:String,fieldType:String,destination:OutputStream)=destination }
    private object FailingStreamingCrypto:StreamingCryptoEngine { override fun encrypting(recordId:String,fieldType:String,destination:OutputStream):OutputStream=throw IllegalStateException("write failed") }
}
