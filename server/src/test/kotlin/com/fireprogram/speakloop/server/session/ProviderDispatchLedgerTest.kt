package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.server.DeterministicIdGenerator
import com.fireprogram.speakloop.server.MutableEpochClock
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.budget.BudgetService
import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ProviderDispatchLedgerTest {
    @TempDir lateinit var tempDir: Path
    @Test fun `concurrent same turn has exactly one durable dispatch owner`() {
        val ledger = ProviderDispatchLedger(SqliteDatabase(tempDir.resolve("dispatch.db")), MutableEpochClock())
        val pool = Executors.newFixedThreadPool(8)
        try {
            val claims = pool.invokeAll(List(16) { Callable { ledger.claim("session", "turn") } }).map { it.get() }
            assertEquals(1, claims.count { it is ProviderDispatchClaim.Owner })
        } finally { pool.shutdownNow() }
    }

    @Test fun `scripted attempts are atomically limited per charged conversation card`() {
        val db = SqliteDatabase(tempDir.resolve("quota.db")); val clock = MutableEpochClock()
        val budget = BudgetService(db, clock, DeterministicIdGenerator(), 20_000, 17_499)
        val ledger = ProviderDispatchLedger(db, clock, budget)
        assertIs<ProviderDispatchClaim.Owner>(ledger.claim("s", "card", AudioTurnKind.CONVERSATION))
        ledger.markCharged("s", "card")
        repeat(3) { assertIs<ProviderDispatchClaim.Owner>(ledger.claim("s", "try-$it", AudioTurnKind.SCRIPTED, "card")) }
        val rejected = assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("s", "try-3", AudioTurnKind.SCRIPTED, "card"))
        assertEquals("SCRIPTED_ATTEMPT_LIMIT", rejected.code); assertEquals(3, rejected.policy.used)
        assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("s", "bad", AudioTurnKind.SCRIPTED, "unknown"))
    }

    @Test fun `degraded budget permits one scripted attempt and scripted replay does not consume another`() {
        val db = SqliteDatabase(tempDir.resolve("degraded.db")); val clock = MutableEpochClock()
        val ledger = ProviderDispatchLedger(db, clock, BudgetService(db, clock, DeterministicIdGenerator(), 20_000, 17_500))
        ledger.claim("s", "card", AudioTurnKind.CONVERSATION); ledger.markCharged("s", "card")
        assertIs<ProviderDispatchClaim.Owner>(ledger.claim("s", "try", AudioTurnKind.SCRIPTED, "card"))
        val inFlight = assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("s", "try", AudioTurnKind.SCRIPTED, "card"))
        assertEquals("SCRIPTED_ATTEMPT_IN_FLIGHT", inFlight.code); assertEquals(1, inFlight.policy.used)
        assertEquals("SCRIPTED_ATTEMPT_LIMIT", assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("s", "try-2", AudioTurnKind.SCRIPTED, "card")).code)
    }
    @Test fun `quota boundaries and attempt ordinals are durable per card`() {
        fun ledger(fixed:Long, name:String):ProviderDispatchLedger { val db=SqliteDatabase(tempDir.resolve("$name.db")); return ProviderDispatchLedger(db, MutableEpochClock(), BudgetService(db, MutableEpochClock(), DeterministicIdGenerator(),20_000,fixed)) }
        val normal=ledger(17_499,"normal"); normal.claim("s","a",AudioTurnKind.CONVERSATION); normal.markCharged("s","a")
        repeat(3) { n -> assertIs<ProviderDispatchClaim.Owner>(normal.claim("s","n$n",AudioTurnKind.SCRIPTED,"a")); assertEquals(n+1, normal.policyForCard("s","a","n$n").attemptNumber) }
        assertEquals("SCRIPTED_ATTEMPT_LIMIT",assertIs<ProviderDispatchClaim.Rejected>(normal.claim("s","n4",AudioTurnKind.SCRIPTED,"a")).code)
        val degraded=ledger(17_500,"degraded"); degraded.claim("s","a",AudioTurnKind.CONVERSATION); degraded.markCharged("s","a"); assertIs<ProviderDispatchClaim.Owner>(degraded.claim("s","one",AudioTurnKind.SCRIPTED,"a")); assertEquals("SCRIPTED_ATTEMPT_LIMIT",assertIs<ProviderDispatchClaim.Rejected>(degraded.claim("s","two",AudioTurnKind.SCRIPTED,"a")).code)
        val blocked=ledger(20_000,"blocked"); blocked.claim("s","a",AudioTurnKind.CONVERSATION); blocked.markCharged("s","a"); val reject=assertIs<ProviderDispatchClaim.Rejected>(blocked.claim("s","zero",AudioTurnKind.SCRIPTED,"a")); assertEquals(0,reject.policy.limit); assertEquals("SCRIPTED_ATTEMPT_LIMIT",reject.code)
    }
    @Test fun `cards sessions and source state are isolated fail closed`() {
        val db=SqliteDatabase(tempDir.resolve("isolation.db")); val clock=MutableEpochClock(); val ledger=ProviderDispatchLedger(db,clock,BudgetService(db,clock,DeterministicIdGenerator(),20_000,17_499))
        ledger.claim("s","a",AudioTurnKind.CONVERSATION); ledger.markCharged("s","a"); ledger.claim("s","b",AudioTurnKind.CONVERSATION); ledger.markCharged("s","b")
        repeat(3){assertIs<ProviderDispatchClaim.Owner>(ledger.claim("s","a-$it",AudioTurnKind.SCRIPTED,"a")); assertIs<ProviderDispatchClaim.Owner>(ledger.claim("s","b-$it",AudioTurnKind.SCRIPTED,"b"))}
        assertEquals("SCRIPTED_CARD_INVALID",assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("other","x",AudioTurnKind.SCRIPTED,"a")).code)
        assertEquals("SCRIPTED_CARD_INVALID",assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("s","unknown",AudioTurnKind.SCRIPTED,"unknown")).code)
        ledger.claim("s","ordinary",AudioTurnKind.CONVERSATION)
        assertEquals("SCRIPTED_CARD_INVALID",assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("s","bad-source",AudioTurnKind.SCRIPTED,"ordinary")).code)
    }
    @Test fun `different concurrent attempts never exceed three owners`() {
        val db=SqliteDatabase(tempDir.resolve("concurrent-card.db")); val clock=MutableEpochClock(); val ledger=ProviderDispatchLedger(db,clock,BudgetService(db,clock,DeterministicIdGenerator(),20_000,17_499)); ledger.claim("s","card",AudioTurnKind.CONVERSATION); ledger.markCharged("s","card")
        val pool=Executors.newFixedThreadPool(16); try { val claims=pool.invokeAll(List(16){ n->Callable{ledger.claim("s","try-$n",AudioTurnKind.SCRIPTED,"card")}}).map{it.get()}; assertEquals(3,claims.count{it is ProviderDispatchClaim.Owner}) } finally { pool.shutdownNow() }
    }
    @Test fun `retry ordinal and quota survive database reconstruction`() {
        val path=tempDir.resolve("restart.db"); val clock=MutableEpochClock(); fun ledger()=ProviderDispatchLedger(SqliteDatabase(path),clock,BudgetService(SqliteDatabase(path),clock,DeterministicIdGenerator(),20_000,17_499))
        var first=ledger(); first.claim("s","card",AudioTurnKind.CONVERSATION); first.markCharged("s","card"); first.claim("s","try",AudioTurnKind.SCRIPTED,"card"); first.markRetryableFailure("s","try")
        val rebuilt=ledger(); assertIs<ProviderDispatchClaim.Owner>(rebuilt.claim("s","try",AudioTurnKind.SCRIPTED,"card")); assertEquals(1,rebuilt.policyForCard("s","card","try").attemptNumber); assertEquals("SCRIPTED_ATTEMPT_CONFLICT",assertIs<ProviderDispatchClaim.Rejected>(rebuilt.claim("s","try",AudioTurnKind.SCRIPTED,"other")).code)
    }
    @Test fun `real budget charge crosses 17499 into degraded quota without granting another slot`() {
        val db=SqliteDatabase(tempDir.resolve("cross.db")); val clock=MutableEpochClock(); val budget=BudgetService(db,clock,DeterministicIdGenerator(),20_000,17_499); val ledger=ProviderDispatchLedger(db,clock,budget)
        ledger.claim("s","card",AudioTurnKind.CONVERSATION); ledger.markCharged("s","card"); assertIs<ProviderDispatchClaim.Owner>(ledger.claim("s","first",AudioTurnKind.SCRIPTED,"card"))
        val reservation=budget.reserve("budget-cross",1,60_000); budget.chargeTurn(reservation.reservationId,"budget-cross","seed",1)
        assertEquals("SCRIPTED_ATTEMPT_LIMIT",assertIs<ProviderDispatchClaim.Rejected>(ledger.claim("s","second",AudioTurnKind.SCRIPTED,"card")).code)
        val at18999=ProviderDispatchLedger(db,clock,BudgetService(db,clock,DeterministicIdGenerator(),20_000,18_999)); assertEquals(1,at18999.policyForCard("s","card").limit)
    }
}
