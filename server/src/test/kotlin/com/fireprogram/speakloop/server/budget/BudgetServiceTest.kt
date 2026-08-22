package com.fireprogram.speakloop.server.budget

import com.fireprogram.speakloop.contract.v1.BudgetWarningLevel
import com.fireprogram.speakloop.server.DeterministicIdGenerator
import com.fireprogram.speakloop.server.MutableEpochClock
import com.fireprogram.speakloop.server.config.AppConfig
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.util.IdGenerator
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.ZonedDateTime
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.*

class BudgetServiceTest {
    @TempDir lateinit var tempDir: Path
    private fun service(
        fixed: Long,
        clock: MutableEpochClock = MutableEpochClock(),
        path: Path = tempDir.resolve("budget-${fixed}.db"),
        ids: IdGenerator = DeterministicIdGenerator(),
    ) = BudgetService(SqliteDatabase(path), clock, ids, 20_000, fixed)

    @Test fun `thresholds honor 175 190 and 200 yuan boundaries`() {
        listOf(
            Triple(17_499L, BudgetWarningLevel.NORMAL, true), Triple(17_500L, BudgetWarningLevel.WARNING, true),
            Triple(18_999L, BudgetWarningLevel.WARNING, true), Triple(19_000L, BudgetWarningLevel.CRITICAL, false),
            Triple(19_999L, BudgetWarningLevel.CRITICAL, false), Triple(20_000L, BudgetWarningLevel.BLOCKED, false),
        ).forEach { (fixed, level, allows) ->
            val snapshot = service(fixed).snapshot()
            assertEquals(fixed, snapshot.projectedFen)
            assertEquals(level, snapshot.warningLevel); assertEquals(allows, snapshot.newCloudSessionsAllowed)
        }
    }

    @Test fun `fixed cost is present when a monthly ledger is initialized`() {
        val snapshot = service(17_500).snapshot()
        assertEquals(17_500, snapshot.fixedFen)
        assertEquals(0, snapshot.committedFen)
        assertEquals(0, snapshot.reservedFen)
        assertEquals(BudgetWarningLevel.WARNING, snapshot.warningLevel)
    }

    @Test fun `reservation that reaches 190 yuan is rejected`() {
        assertFailsWith<BudgetExceededException> { service(18_999).reserve("s", 1, 60_000) }
    }

    @Test fun `fixed cost at the stop threshold blocks new sessions`() {
        assertFailsWith<BudgetExceededException> { service(19_000).reserve("s", 1, 60_000) }
    }

    @Test fun `turn charges are idempotent in the ledger`() {
        val budget = service(0); val reservation = budget.reserve("s", 10, 60_000)
        assertFalse(budget.chargeTurn(reservation.reservationId, "s", "t", 1).duplicate)
        assertTrue(budget.chargeTurn(reservation.reservationId, "s", "t", 1).duplicate)
        assertEquals(1, budget.snapshot().committedFen)
        assertEquals(9, budget.settle(reservation.reservationId).releasedFen)
    }

    @Test fun `expired reservation cannot be charged or create a turn charge`() {
        val clock = MutableEpochClock(); val budget = service(0, clock)
        val reservation = budget.reserve("expired", 10, 1)
        clock.epochMs += 2
        assertFailsWith<BudgetExceededException> { budget.chargeTurn(reservation.reservationId, "expired", "turn", 1) }
        assertEquals(0, budget.snapshot().committedFen)
    }

    @Test fun `month rolls over in Asia Shanghai`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val clock = MutableEpochClock(ZonedDateTime.of(2026, 1, 31, 23, 59, 0, 0, zone).toInstant().toEpochMilli())
        val budget = service(0, clock)
        assertEquals("2026-01", budget.snapshot().month)
        clock.epochMs = ZonedDateTime.of(2026, 2, 1, 0, 1, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("2026-02", budget.snapshot().month)
    }

    @Test fun `degraded budget permits only one new cloud session per Shanghai day even after settlement`() {
        val budget = service(17_500)
        val first = budget.reserve("first", 100, 60_000)
        budget.settle(first.reservationId)
        assertFailsWith<BudgetExceededException> { budget.reserve("second", 100, 60_000) }
    }

    @Test fun `normal budget permits multiple new cloud sessions per day`() {
        val budget = service(0)
        budget.reserve("first", 1, 60_000)
        budget.reserve("second", 1, 60_000)
    }

    @Test fun `Shanghai midnight permits the next degraded day and applies fixed cost first`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val clock = MutableEpochClock(ZonedDateTime.of(2026, 1, 31, 23, 59, 0, 0, zone).toInstant().toEpochMilli())
        val budget = service(17_500, clock)
        assertEquals(17_500, budget.snapshot().projectedFen)
        budget.reserve("jan", 100, 60_000)
        clock.epochMs = ZonedDateTime.of(2026, 2, 1, 0, 0, 0, 0, zone).toInstant().toEpochMilli()
        assertEquals("2026-02", budget.snapshot().month)
        assertEquals(17_500, budget.snapshot().projectedFen)
        budget.reserve("feb", 100, 60_000)
    }

    @Test fun `degraded day limit survives process restart`() {
        val path = tempDir.resolve("durable-degraded.db")
        val clock = MutableEpochClock()
        val ids = DeterministicIdGenerator()
        service(17_500, clock, path, ids).reserve("first", 100, 60_000)
        val restarted = service(17_500, clock, path, ids)
        assertFailsWith<BudgetExceededException> { restarted.reserve("second", 100, 60_000) }
    }

    @Test fun `reserve is idempotent for concurrent retries of the same session`() {
        val budget = service(0)
        val workers = Executors.newFixedThreadPool(4)
        val ready = CountDownLatch(4)
        val go = CountDownLatch(1)
        try {
            val futures = (1..4).map {
                workers.submit<BudgetReservation> {
                    ready.countDown()
                    check(go.await(5, TimeUnit.SECONDS))
                    budget.reserve("same-session", 100, 60_000)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            val reservations = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, reservations.map { it.reservationId }.toSet().size)
            assertEquals(100, budget.snapshot().reservedFen)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun `concurrent turn charges remain exactly once`() {
        val budget = service(0)
        val reservation = budget.reserve("session", 100, 60_000)
        val workers = Executors.newFixedThreadPool(4)
        val ready = CountDownLatch(4)
        val go = CountDownLatch(1)
        try {
            val futures = (1..4).map {
                workers.submit<TurnCharge> {
                    ready.countDown()
                    check(go.await(5, TimeUnit.SECONDS))
                    budget.chargeTurn(reservation.reservationId, "session", "turn", 10)
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS))
            go.countDown()
            val charges = futures.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(1, charges.count { !it.duplicate })
            assertEquals(10, budget.snapshot().committedFen)
        } finally {
            workers.shutdownNow()
        }
    }

    @Test fun `budget database failure fails closed`() {
        val path = tempDir.resolve("broken-ledger.db")
        val database = SqliteDatabase(path)
        val budget = BudgetService(database, MutableEpochClock(), DeterministicIdGenerator(), 20_000, 0)
        database.read { connection -> connection.createStatement().use { it.execute("ALTER TABLE monthly_budgets RENAME TO unavailable_monthly_budgets") } }
        assertFailsWith<BudgetUnavailableException> { budget.reserve("session", 1, 60_000) }
    }

    @Test fun `configuration cannot exceed hard ceiling`() { assertFailsWith<IllegalArgumentException> { AppConfig(monthlyBudgetLimitFen = 20_001) } }
    @Test fun `configuration allows fixed cost to enter degrade and stop states`() {
        assertEquals(17_500, AppConfig(fixedMonthlyCostFen = 17_500).fixedMonthlyCostFen)
        assertEquals(19_000, AppConfig(fixedMonthlyCostFen = 19_000).fixedMonthlyCostFen)
    }

    @Test fun `configured monthly ceiling also stops new sessions`() {
        val snapshot = BudgetService(
            SqliteDatabase(tempDir.resolve("configured-ceiling.db")),
            MutableEpochClock(),
            DeterministicIdGenerator(),
            configuredLimitFen = 18_000,
            fixedMonthlyCostFen = 18_000,
        ).snapshot()
        assertFalse(snapshot.newCloudSessionsAllowed)
    }
}
