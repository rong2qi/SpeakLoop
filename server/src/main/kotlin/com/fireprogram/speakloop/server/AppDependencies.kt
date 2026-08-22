package com.fireprogram.speakloop.server

import com.fireprogram.speakloop.server.auth.AuthService
import com.fireprogram.speakloop.server.budget.BudgetService
import com.fireprogram.speakloop.server.config.AppConfig
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.provider.FakeDialogueProvider
import com.fireprogram.speakloop.server.provider.AlibabaDialogueProvider
import com.fireprogram.speakloop.server.provider.TencentSoeNAssessmentProvider
import com.fireprogram.speakloop.server.provider.ProviderRegistry
import com.fireprogram.speakloop.server.provider.DialogueProvider
import com.fireprogram.speakloop.server.provider.AssessmentProviderRegistry
import com.fireprogram.speakloop.server.provider.FakeAssessmentProvider
import com.fireprogram.speakloop.server.provider.AssessmentProvider
import com.fireprogram.speakloop.server.provider.ProviderPricing
import com.fireprogram.speakloop.server.session.SessionService
import com.fireprogram.speakloop.server.session.ActiveSession
import com.fireprogram.speakloop.server.session.ProviderDispatchLedger
import com.fireprogram.speakloop.server.session.TurnResultStore
import com.fireprogram.speakloop.server.util.EpochClock
import com.fireprogram.speakloop.server.util.IdGenerator
import com.fireprogram.speakloop.server.util.SecureIdGenerator
import com.fireprogram.speakloop.server.util.SystemEpochClock

data class AppDependencies(
    val config: AppConfig,
    val database: SqliteDatabase,
    val auth: AuthService,
    val budget: BudgetService,
    val providers: ProviderRegistry,
    val assessmentProviders: AssessmentProviderRegistry,
    val sessions: SessionService,
    val turnResults: TurnResultStore,
    val providerDispatches: ProviderDispatchLedger,
    val providerPricing: ProviderPricing,
    val clock: EpochClock,
    /** Narrow test seam; production always delegates to SessionService. */
    val chargeTurn: (ActiveSession, String, Long) -> Unit,
)

fun createDependencies(
    config: AppConfig,
    clock: EpochClock = SystemEpochClock,
    ids: IdGenerator = SecureIdGenerator(),
    providerOverrides: List<DialogueProvider>? = null,
    chargeTurnOverride: ((ActiveSession, String, Long) -> Unit)? = null,
    assessmentProviderOverrides: List<AssessmentProvider>? = null,
    providerPricingOverride: ProviderPricing? = null,
): AppDependencies {
    val database = SqliteDatabase(config.databasePath)
    val auth = AuthService(
        database = database,
        clock = clock,
        ids = ids,
        pairingTtlMs = config.pairingTtlSeconds * 1_000,
        tokenTtlMs = config.authTokenTtlSeconds * 1_000,
    )
    val budget = BudgetService(
        database = database,
        clock = clock,
        ids = ids,
        configuredLimitFen = config.monthlyBudgetLimitFen,
        fixedMonthlyCostFen = config.fixedMonthlyCostFen,
    )
    val providers = ProviderRegistry(
        providers = providerOverrides ?: listOf(
            FakeDialogueProvider(config.fakeProviderEnabled),
            AlibabaDialogueProvider(config.alibaba),
        ),
        selectedProviderId = config.selectedProviderId,
    )
    val assessmentProviders = AssessmentProviderRegistry(assessmentProviderOverrides ?: listOf(
        FakeAssessmentProvider(config.fakeProviderEnabled), TencentSoeNAssessmentProvider(config.tencent),
    ), config.selectedAssessmentProviderId)
    val turnResults = TurnResultStore(clock)
    val providerDispatches = ProviderDispatchLedger(database, clock, budget)
    val providerPricing = providerPricingOverride ?: ProviderPricing.fromConfig(config)
    val sessions = SessionService(
        providers = providers,
        assessmentProviders = assessmentProviders,
        budget = budget,
        clock = clock,
        ids = ids,
        defaultReservationFen = config.defaultSessionReservationFen,
        sessionTtlMs = config.sessionTtlSeconds * 1_000,
        turnResults = turnResults,
    )
    return AppDependencies(config, database, auth, budget, providers, assessmentProviders, sessions, turnResults, providerDispatches, providerPricing, clock,
        chargeTurnOverride ?: sessions::chargeTurn)
}
