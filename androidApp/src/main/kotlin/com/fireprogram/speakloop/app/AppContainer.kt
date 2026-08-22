package com.fireprogram.speakloop.app

import android.app.Application
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import com.fireprogram.speakloop.BuildConfig
import com.fireprogram.speakloop.audio.Clock
import com.fireprogram.speakloop.audio.AndroidAudioRecordSource
import com.fireprogram.speakloop.audio.RecordingTurnCoordinator
import com.fireprogram.speakloop.audio.EncryptedFavoriteAudioStore
import com.fireprogram.speakloop.audio.AndroidLocalQaTtsPlayer
import com.fireprogram.speakloop.contract.v1.CloseSessionResponse
import com.fireprogram.speakloop.contract.v1.CreateSessionRequest
import com.fireprogram.speakloop.contract.v1.PairRequest
import com.fireprogram.speakloop.contract.v1.PairResponse
import com.fireprogram.speakloop.contract.v1.BudgetResponse
import com.fireprogram.speakloop.contract.v1.SessionResponse
import com.fireprogram.speakloop.contract.v1.SessionPurpose
import com.fireprogram.speakloop.contract.v1.PracticeTopicV1
import com.fireprogram.speakloop.data.local.EncryptedHistoryRepository
import com.fireprogram.speakloop.data.local.HistoryDeletionCoordinator
import com.fireprogram.speakloop.data.local.FileDeleteMarkerStore
import com.fireprogram.speakloop.data.local.SpeakLoopDatabase
import com.fireprogram.speakloop.network.SpeakLoopApi
import com.fireprogram.speakloop.network.WebSocketPracticeChannel
import com.fireprogram.speakloop.network.speakLoopHttpClient
import com.fireprogram.speakloop.security.AndroidKeyStoreCrypto
import com.fireprogram.speakloop.security.AndroidStreamingCrypto
import com.fireprogram.speakloop.security.EncryptedCredentialStore
import com.fireprogram.speakloop.session.SessionApiPort
import com.fireprogram.speakloop.session.SessionGateway
import com.fireprogram.speakloop.ui.practice.PracticeViewModel
import com.fireprogram.speakloop.ui.weekly.WeeklyAssessmentViewModel
import com.fireprogram.speakloop.weekly.WeeklyCaptureCoordinator
import com.fireprogram.speakloop.reminder.*
import com.fireprogram.speakloop.onboarding.AndroidOnboardingStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File

/** Application-scoped resources only. It never starts pairing, a session, or microphone capture. */
class AppContainer(application: Application) : AutoCloseable {
    private val maintenanceJob = SupervisorJob()
    val scope = CoroutineScope(maintenanceJob + Dispatchers.IO)
    private val crypto = AndroidKeyStoreCrypto()
    val credentials = EncryptedCredentialStore(application, crypto)
    /** Only a completion bit; topic text and credentials are deliberately never persisted here. */
    val onboardingStore = AndroidOnboardingStore(application)
    val database = Room.databaseBuilder(application, SpeakLoopDatabase::class.java, "speakloop.db")
        .setJournalMode(RoomDatabase.JournalMode.WRITE_AHEAD_LOGGING)
        .addCallback(object : RoomDatabase.Callback() {
            override fun onOpen(db: SupportSQLiteDatabase) { super.onOpen(db); db.execSQL("PRAGMA secure_delete=ON") }
        }).build()
    val practiceRepository = EncryptedHistoryRepository(database.historyDao(), crypto)
    val favorites = EncryptedFavoriteAudioStore(File(application.filesDir, "audio"), AndroidStreamingCrypto())
    private val reminderStore = SharedPreferencesReminderStore(application)
    val reminderScheduler = ReminderScheduler(reminderStore, AndroidReminderAlarmPort(application), { java.time.Instant.now() }, { java.time.ZoneId.systemDefault() }, { ContextCompat.checkSelfPermission(application, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED })
    val reminderDataCleaner = AndroidReminderDataCleaner(reminderStore, reminderScheduler)
    val localQaTts = AndroidLocalQaTtsPlayer(application, BuildConfig.IS_LOCAL_QA)
    val historyDeletion = HistoryDeletionCoordinator(
        practiceRepository, favorites,
        FileDeleteMarkerStore(File(application.filesDir, "history-delete-all.pending")),
        checkpoint = { database.openHelper.writableDatabase.execSQL("PRAGMA wal_checkpoint(TRUNCATE)") }, reminders = reminderDataCleaner,
    )
    private val httpClient = speakLoopHttpClient()
    private val api = SpeakLoopApi(httpClient)

    private val gateway by lazy { SessionGateway(ApiAdapter(api), credentials, { purpose -> WebSocketPracticeChannel(httpClient, allowReconnect = purpose == SessionPurpose.PRACTICE) }, BuildConfig.IS_LOCAL_QA) }
    fun sessionGateway(): SessionGateway = gateway
    /** Activity-free factory: microphone capture is created only after a ready foreground session. */
    fun practiceViewModelFactory(): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(PracticeViewModel::class.java))
            val clock = object : Clock { override fun nowMs() = SystemClock.elapsedRealtime() }
            return PracticeViewModel(
                configuredGateway = sessionGateway(), repository = practiceRepository,
                recorderFactory = { channel, sessionScope -> RecordingTurnCoordinator(channel, AndroidAudioRecordSource(), sessionScope, clock, requireTurnReady = true) },
                favorites = favorites,
                deletion = historyDeletion,
                localQaTts = localQaTts,
                localQaEnabled = BuildConfig.IS_LOCAL_QA,
                onboardingStore = onboardingStore,
            ) as T
        }
    }
    fun weeklyViewModelFactory(): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(WeeklyAssessmentViewModel::class.java))
            return WeeklyAssessmentViewModel(gateway, practiceRepository, { sessionScope -> WeeklyCaptureCoordinator(AndroidAudioRecordSource(), { SystemClock.elapsedRealtime() }, sessionScope, requireTurnReady = true) }) as T
        }
    }
    fun reminderViewModelFactory(): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST") override fun <T : ViewModel> create(modelClass: Class<T>): T {
            require(modelClass.isAssignableFrom(com.fireprogram.speakloop.reminder.ReminderViewModel::class.java))
            return com.fireprogram.speakloop.reminder.ReminderViewModel(reminderStore, reminderScheduler) as T
        }
    }
    override fun close() { maintenanceJob.cancel(); localQaTts.close(); httpClient.close(); database.close() }
    fun closeForTest() = close()

    private class ApiAdapter(private val api: SpeakLoopApi) : SessionApiPort {
        override val serverOrigin get() = api.serverOrigin
        override suspend fun pair(request: PairRequest): PairResponse = api.pair(request)
        override suspend fun budget(token: String): BudgetResponse = api.budget(token)
        override suspend fun createSession(token: String, purpose: SessionPurpose, practiceTopic: PracticeTopicV1?): SessionResponse =
            api.createSession(token, CreateSessionRequest(purpose=purpose, practiceTopic=practiceTopic))
        override suspend fun closeSession(token: String, sessionId: String): CloseSessionResponse = api.closeSession(token, sessionId)
        override fun endpoint(path: String) = api.webSocketEndpoint(path)
    }
}
