package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.server.DeterministicIdGenerator
import com.fireprogram.speakloop.server.MutableEpochClock
import com.fireprogram.speakloop.server.budget.BudgetService
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.provider.ProviderOperation
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertFails

/** SQLite-level proof that unresolved outbound calls cannot disappear from projected spend. */
class ProviderLiabilitySafetyTest {
    @TempDir lateinit var tempDir: Path

    private fun fixture(name: String, now: Long = 1_700_000_000_000L, fixed: Long = 0): Fixture {
        val clock = MutableEpochClock(now)
        val database = SqliteDatabase(tempDir.resolve("$name.db"))
        val budget = BudgetService(database, clock, DeterministicIdGenerator(), 20_000, fixed)
        return Fixture(database, clock, budget, ProviderDispatchLedger(database, clock, budget))
    }
    private data class Fixture(val db: SqliteDatabase, val clock: MutableEpochClock, val budget: BudgetService, val ledger: ProviderDispatchLedger)
    private fun Fixture.reserve(session: String = "s", amount: Long = 100, ttl: Long = 60_000L) = budget.reserve(session, amount, ttl)
    private fun Fixture.begin(id: String = "t", provider: String = "p", op: ProviderOperation = ProviderOperation.DIALOGUE, fixed: Long = 10) = ledger.beginLiability("s", id, provider, op, fixed)

    @Test fun `active reservation owns unresolved liability then settled or expired liability takes over exactly once`() {
        listOf("IN_FLIGHT", "RESPONDED", "UNCERTAIN").forEach { state ->
            val f = fixture("active-$state")
            val reservation = f.reserve()
            assertTrue(f.begin())
            when (state) {
                "RESPONDED" -> f.ledger.markLiabilityResponded("s", "t", "p", ProviderOperation.DIALOGUE)
                "UNCERTAIN" -> f.ledger.markLiabilityUncertain("s", "t", "p", ProviderOperation.DIALOGUE)
            }
            assertEquals(100, f.budget.snapshot().projectedFen, "$state must not double-count the active reservation")
            f.budget.settle(reservation.reservationId)
            assertEquals(10, f.budget.snapshot().projectedFen, "$state must replace, not add to, released reservation")
        }
        val expired = fixture("expired")
        expired.reserve(ttl = 1)
        assertTrue(expired.begin())
        expired.clock.epochMs += 1
        assertEquals(10, expired.budget.snapshot().projectedFen)
    }

    @Test fun `response followed by charge failure survives reconstruction and cannot redispatch`() {
        val path = tempDir.resolve("restart-after-charge-failure.db")
        val clock = MutableEpochClock()
        val database = SqliteDatabase(path)
        val budget = BudgetService(database, clock, DeterministicIdGenerator(), 20_000, 0)
        val ledger = ProviderDispatchLedger(database, clock, budget)
        budget.reserve("s", 20, 60_000)
        assertIs<ProviderDispatchClaim.Owner>(ledger.claim("s", "t", AudioTurnKind.CONVERSATION))
        assertTrue(ledger.beginLiability("s", "t", "p", ProviderOperation.DIALOGUE, 10))
        ledger.markLiabilityResponded("s", "t", "p", ProviderOperation.DIALOGUE)
        ledger.markRetryableFailure("s", "t") // models local charge injection failure before a result exists

        val rebuiltDb = SqliteDatabase(path)
        val rebuiltBudget = BudgetService(rebuiltDb, clock, DeterministicIdGenerator(), 20_000, 0)
        val rebuilt = ProviderDispatchLedger(rebuiltDb, clock, rebuiltBudget)
        assertEquals(20, rebuiltBudget.snapshot().projectedFen)
        assertFalse(rebuilt.beginLiability("s", "t", "p", ProviderOperation.DIALOGUE, 10))
        assertIs<ProviderDispatchClaim.Owner>(rebuilt.claim("s", "t", AudioTurnKind.CONVERSATION))
        assertEquals(1, rows(rebuiltDb, "SELECT COUNT(*) FROM provider_cost_liabilities"))
    }

    @Test fun `turn charge makes outstanding liability disappear even if settlement marker is left behind`() {
        val f = fixture("charge-idempotence")
        val reservation = f.reserve(amount = 20)
        assertTrue(f.begin(fixed = 10))
        f.ledger.markLiabilityResponded("s", "t", "p", ProviderOperation.DIALOGUE)
        assertFalse(f.budget.chargeTurn(reservation.reservationId, "s", "t", 10).duplicate)
        assertTrue(f.budget.chargeTurn(reservation.reservationId, "s", "t", 10).duplicate)
        assertEquals(20, f.budget.snapshot().projectedFen, "10 committed plus 10 reservation remainder, no liability duplicate")
        assertEquals(10, f.budget.snapshot().committedFen)
        assertEquals(1, rows(f.db, "SELECT COUNT(*) FROM turn_charges"))
    }

    @Test fun `uncertain liability never reopens including after restart while explicit release may reopen`() {
        val f = fixture("retry-conflict")
        val reservation = f.reserve(amount = 20)
        assertTrue(f.begin())
        f.ledger.markLiabilityUncertain("s", "t", "p", ProviderOperation.DIALOGUE)
        assertFalse(f.begin(), "uncertain outbound can never be replayed")
        val rebuilt=ProviderDispatchLedger(SqliteDatabase(tempDir.resolve("retry-conflict.db")),f.clock,BudgetService(SqliteDatabase(tempDir.resolve("retry-conflict.db")),f.clock,DeterministicIdGenerator(),20_000,0))
        assertFalse(rebuilt.beginLiability("s", "t", "p", ProviderOperation.DIALOGUE, 10), "restart preserves the uncertain fence")
        assertFalse(f.ledger.beginLiability("s", "t", "other", ProviderOperation.DIALOGUE, 10))
        assertFalse(f.ledger.beginLiability("s", "t", "p", ProviderOperation.SCRIPTED_ASSESSMENT, 10))
        assertFalse(f.ledger.beginLiability("s", "t", "p", ProviderOperation.DIALOGUE, 9))
        assertEquals(1, rows(f.db, "SELECT COUNT(*) FROM provider_cost_liabilities"))
        f.ledger.releaseLiability("s", "t", "p", ProviderOperation.DIALOGUE)
        assertTrue(f.begin(), "only an explicit pre-dispatch release may reopen")
        f.ledger.releaseLiability("s", "t", "p", ProviderOperation.DIALOGUE)
        f.budget.settle(reservation.reservationId)
        assertEquals(0, f.budget.snapshot().projectedFen)
    }

    @Test fun `atomic capacity permits exactly N distinct liabilities and one concurrent identity owner`() {
        val f = fixture("concurrent", fixed = 0)
        f.reserve(amount = 80)
        val pool = Executors.newFixedThreadPool(16)
        try {
            val results = pool.invokeAll((1..16).map { n -> Callable { f.begin("t$n", fixed = 10) } }).map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(8, results.count { it })
            assertEquals(8, rows(f.db, "SELECT COUNT(*) FROM provider_cost_liabilities"))
        } finally { pool.shutdownNow() }

        val one = fixture("same-request")
        one.reserve(amount = 20)
        val samePool = Executors.newFixedThreadPool(16)
        try {
            val results = samePool.invokeAll(List(16) { Callable { one.begin("same") } }).map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, results.count { it })
            assertEquals(1, rows(one.db, "SELECT COUNT(*) FROM provider_cost_liabilities"))
        } finally { samePool.shutdownNow() }
    }

    @Test fun `close-before-begin has no outbound liability while begin-before-close preserves fixed spend`() {
        val closed = fixture("close-first")
        val reservation = closed.reserve(amount = 10)
        closed.budget.settle(reservation.reservationId)
        assertFalse(closed.begin())
        assertEquals(0, closed.budget.snapshot().projectedFen)

        val begun = fixture("begin-first")
        val active = begun.reserve(amount = 10)
        assertTrue(begun.begin())
        begun.budget.settle(active.reservationId)
        assertEquals(10, begun.budget.snapshot().projectedFen)
    }

    @Test fun `Shanghai month is pinned at dispatch and database contains only content-free liability fields`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val january = ZonedDateTime.of(2026, 1, 31, 23, 59, 0, 0, zone).toInstant().toEpochMilli()
        val f = fixture("month-and-privacy", january)
        f.reserve(amount = 10)
        assertTrue(f.begin())
        assertEquals("2026-01", text(f.db, "SELECT month_key FROM provider_cost_liabilities"))
        f.clock.epochMs = ZonedDateTime.of(2026, 2, 1, 0, 1, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals(0, f.budget.snapshot().projectedFen)
        assertEquals("2026-01", text(f.db, "SELECT month_key FROM provider_cost_liabilities"))
        val bytes = buildString {
            // WAL/SHM are binary SQLite pages; ISO-8859-1 preserves every byte without
            // making the test depend on platform decoding of arbitrary page contents.
            Files.list(tempDir).use { paths -> paths.filter { Files.isRegularFile(it) }.forEach { append(Files.readAllBytes(it).toString(Charsets.ISO_8859_1)) } }
        }.lowercase()
        listOf("reference text", "transcript", "pcm", "sha256", "secret-token").forEach { sentinel -> assertFalse(bytes.contains(sentinel), sentinel) }
    }

    @Test fun `legacy database with ambiguous request identities fails closed during unique migration`() {
        val path = tempDir.resolve("ambiguous-legacy.db")
        val database = SqliteDatabase(path)
        database.immediateTransaction { c ->
            c.createStatement().use { it.execute("DROP INDEX uq_provider_cost_liability_request") }
            c.prepareStatement("INSERT INTO provider_cost_liabilities(session_id,request_id,provider_id,operation,fixed_fen,month_key,state,created_at_ms,updated_at_ms) VALUES ('s','t',?,?,10,'2026-01','UNCERTAIN',1,1)").use { s ->
                s.setString(1, "p1"); s.setString(2, ProviderOperation.DIALOGUE.name); s.executeUpdate()
                s.setString(1, "p2"); s.setString(2, ProviderOperation.SCRIPTED_ASSESSMENT.name); s.executeUpdate()
            }
        }
        assertFails { SqliteDatabase(path) }
    }

    @Test fun `reconciliation is durable idempotent and preserves the dispatch month without content`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val janEnd = ZonedDateTime.of(2026, 1, 31, 23, 59, 0, 0, zone).toInstant().toEpochMilli()
        val f = fixture("reconcile", janEnd)
        val reservation = f.reserve(amount = 10)
        assertTrue(f.begin(fixed = 10))
        f.ledger.markLiabilityUncertain("s", "t", "p", ProviderOperation.DIALOGUE)
        f.budget.settle(reservation.reservationId)
        f.clock.epochMs = ZonedDateTime.of(2026, 2, 1, 0, 1, 0, 0, zone).toInstant().toEpochMilli()
        val approval = "approve-2026-01-operator"
        assertTrue(f.ledger.reconcile("s", "t", approval, LiabilityReconciliationAction.CONFIRMED_BILLED))
        assertTrue(f.ledger.reconcile("s", "t", approval, LiabilityReconciliationAction.CONFIRMED_BILLED))
        assertFalse(f.ledger.reconcile("s", "t", "approve-other-operator", LiabilityReconciliationAction.CONFIRMED_BILLED))
        assertFalse(f.ledger.reconcile("s", "t", approval, LiabilityReconciliationAction.CONFIRMED_NOT_BILLED))
        assertEquals(10, rows(f.db, "SELECT committed_fen FROM monthly_budgets WHERE month_key='2026-01'"))
        assertEquals("SETTLED", text(f.db, "SELECT state FROM provider_cost_liabilities WHERE session_id='s' AND request_id='t'"))
        assertEquals(1, rows(f.db, "SELECT COUNT(*) FROM provider_liability_reconciliations"))
        val rebuilt = ProviderDispatchLedger(SqliteDatabase(tempDir.resolve("reconcile.db")), f.clock, BudgetService(SqliteDatabase(tempDir.resolve("reconcile.db")), f.clock, DeterministicIdGenerator(), 20_000, 0))
        assertTrue(rebuilt.reconcile("s", "t", approval, LiabilityReconciliationAction.CONFIRMED_BILLED))
        assertEquals(10, rows(f.db, "SELECT committed_fen FROM monthly_budgets WHERE month_key='2026-01'"))

        val notBilled = fixture("not-billed")
        val active = notBilled.reserve(amount = 10)
        assertTrue(notBilled.begin(fixed = 10))
        notBilled.ledger.markLiabilityUncertain("s", "t", "p", ProviderOperation.DIALOGUE)
        assertFalse(notBilled.ledger.reconcile("s", "t", approval, LiabilityReconciliationAction.CONFIRMED_NOT_BILLED), "active reservation is an atomic deny")
        notBilled.budget.settle(active.reservationId)
        assertTrue(notBilled.ledger.reconcile("s", "t", approval, LiabilityReconciliationAction.CONFIRMED_NOT_BILLED))
        assertEquals("RELEASED", text(notBilled.db, "SELECT state FROM provider_cost_liabilities"))
        assertFalse(notBilled.begin(), "NOT_BILLED reconciliation closes the original request; a caller must use a new request id")
        notBilled.budget.reserve("new-explicit-session",10,60_000)
        assertTrue(notBilled.ledger.beginLiability("new-explicit-session","new-explicit-request","p",ProviderOperation.DIALOGUE,10), "a distinct explicit request remains eligible")
        assertEquals(0, notBilled.budget.snapshot().committedFen)
        val normal = fixture("normal-final")
        val normalReservation = normal.reserve(amount = 10)
        assertTrue(normal.begin(fixed = 10))
        normal.budget.chargeTurn(normalReservation.reservationId, "s", "t", 10)
        normal.ledger.settleLiability("s", "t", "p", ProviderOperation.DIALOGUE)
        normal.budget.settle(normalReservation.reservationId)
        assertFalse(normal.ledger.reconcile("s", "t", approval, LiabilityReconciliationAction.CONFIRMED_NOT_BILLED))
        assertEquals("SETTLED", text(normal.db, "SELECT state FROM provider_cost_liabilities"))
        assertEquals(10, normal.budget.snapshot().committedFen)
        listOf("short", "spaces are invalid", "!invalid-approval").forEach { invalid -> assertFails { notBilled.ledger.reconcile("s", "t", invalid, LiabilityReconciliationAction.CONFIRMED_NOT_BILLED) } }
        val content = Files.readAllBytes(tempDir.resolve("not-billed.db")).toString(Charsets.ISO_8859_1).lowercase()
        listOf("reference text", "transcript", "pcm", "sha256", "secret-token").forEach { assertFalse(content.contains(it), it) }
    }

    private fun rows(db: SqliteDatabase, sql: String): Int = db.read { c -> c.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getInt(1) } } }
    private fun text(db: SqliteDatabase, sql: String): String = db.read { c -> c.createStatement().use { s -> s.executeQuery(sql).use { r -> r.next(); r.getString(1) } } }
}
