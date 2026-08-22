package com.fireprogram.speakloop.server.budget

import com.fireprogram.speakloop.contract.v1.BudgetResponse
import com.fireprogram.speakloop.contract.v1.BudgetWarningLevel
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.util.EpochClock
import com.fireprogram.speakloop.server.util.IdGenerator
import java.sql.Connection
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import com.fireprogram.speakloop.contract.v1.ScriptedRetryBudgetMode

private const val DEGRADE_FEN = 17_500L
private const val STOP_NEW_SESSION_FEN = 19_000L
private const val HARD_LIMIT_FEN = 20_000L
private val BILLING_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

class BudgetExceededException : RuntimeException("The monthly budget cannot fund this operation")
class BudgetUnavailableException(cause: Throwable) : RuntimeException("The budget ledger is unavailable", cause)
class ReservationNotFoundException : RuntimeException("The budget reservation does not exist")

data class BudgetReservation(val reservationId: String, val sessionId: String, val reservedFen: Long, val expiresAtEpochMs: Long)
data class BudgetSettlement(val chargedFen: Long, val releasedFen: Long)
data class TurnCharge(val chargedFen: Long, val duplicate: Boolean)
data class ScriptedRetryBudget(val mode: ScriptedRetryBudgetMode, val limit: Int)

/** SQLite is the source of truth: each provider turn is committed exactly once before its result is emitted. */
class BudgetService(
    private val database: SqliteDatabase,
    private val clock: EpochClock,
    private val ids: IdGenerator,
    private val configuredLimitFen: Long,
    private val fixedMonthlyCostFen: Long,
) {
    /** Must be called by a caller already holding this SQLite connection's IMMEDIATE transaction. */
    internal fun scriptedRetryBudget(connection: Connection, now: Long = clock.nowEpochMs()): ScriptedRetryBudget {
        val month = monthKey(now)
        releaseExpired(connection, month, now)
        val projected = response(connection, month, now).projectedFen
        return when {
            projected >= HARD_LIMIT_FEN -> ScriptedRetryBudget(ScriptedRetryBudgetMode.BLOCKED, 0)
            projected >= DEGRADE_FEN -> ScriptedRetryBudget(ScriptedRetryBudgetMode.DEGRADED, 1)
            else -> ScriptedRetryBudget(ScriptedRetryBudgetMode.NORMAL, 3)
        }
    }
    fun snapshot(): BudgetResponse = guarded {
        val now = clock.nowEpochMs(); val month = monthKey(now)
        database.immediateTransaction { c -> releaseExpired(c, month, now); response(c, month, now) }
    }

    fun reserve(sessionId: String, amountFen: Long, ttlMs: Long): BudgetReservation = guarded {
        require(amountFen > 0) { "Reservation amount must be positive" }
        val now = clock.nowEpochMs(); val month = monthKey(now); val id = ids.id("reserve")
        val reservation = database.immediateTransaction { c ->
            // A retry for the same server session must not reserve more budget or consume
            // another degraded-day slot.  The UNIQUE(session_id) constraint makes this
            // property durable across process restarts as well as concurrent requests.
            findReservationForSession(c, sessionId)?.let { return@immediateTransaction it }
            releaseExpired(c, month, now)
            val before = response(c, month, now)
            // 190 yuan is a stop threshold, not spendable headroom.
            if (before.projectedFen + amountFen >= STOP_NEW_SESSION_FEN ||
                before.projectedFen + amountFen > minOf(before.limitFen, HARD_LIMIT_FEN)
            ) {
                throw BudgetExceededException()
            }
            // Between 175 and 190 yuan, creation of cloud sessions is deliberately
            // throttled to one per Asia/Shanghai civil day.  Count every reservation,
            // including settled, cancelled/expired sessions, so closing a session cannot
            // be used to bypass the degraded-mode limit.
            if (before.projectedFen >= DEGRADE_FEN && hasReservationOnShanghaiDate(c, now)) {
                throw BudgetExceededException()
            }
            c.prepareStatement("""INSERT INTO budget_reservations(
                reservation_id, session_id, month_key, reserved_fen, status, created_at_ms, expires_at_ms
            ) VALUES (?, ?, ?, ?, 'RESERVED', ?, ?)""").use {
                it.setString(1, id); it.setString(2, sessionId); it.setString(3, month); it.setLong(4, amountFen)
                it.setLong(5, now); it.setLong(6, now + ttlMs); it.executeUpdate()
            }
            BudgetReservation(id, sessionId, amountFen, now + ttlMs)
        }
        reservation
    }

    fun chargeTurn(reservationId: String, sessionId: String, turnId: String, amountFen: Long): TurnCharge = guarded {
        require(amountFen >= 0) { "Charge must not be negative" }
        val now = clock.nowEpochMs()
        database.immediateTransaction { c ->
            c.prepareStatement("SELECT charged_fen FROM turn_charges WHERE session_id = ? AND turn_id = ?").use {
                it.setString(1, sessionId); it.setString(2, turnId)
                it.executeQuery().use { r -> if (r.next()) return@immediateTransaction TurnCharge(r.getLong(1), true) }
            }
            val reservation = c.prepareStatement(
                "SELECT month_key, reserved_fen, charged_fen, status, expires_at_ms FROM budget_reservations WHERE reservation_id = ? AND session_id = ?",
            ).use {
                it.setString(1, reservationId); it.setString(2, sessionId)
                it.executeQuery().use { r -> if (!r.next()) null else ReservationRow(r.getString(1), r.getLong(2), r.getLong(3), r.getString(4), r.getLong(5)) }
            } ?: throw ReservationNotFoundException()
            if (reservation.status != "RESERVED" || reservation.expiresAtMs <= now || reservation.chargedFen + amountFen > reservation.reservedFen) throw BudgetExceededException()
            val budget = ensureBudgetRow(c, reservation.month)
            if (fixedMonthlyCostFen + budget.committedFen + amountFen > minOf(budget.limitFen, configuredLimitFen)) throw BudgetExceededException()
            c.prepareStatement("UPDATE budget_reservations SET charged_fen = charged_fen + ? WHERE reservation_id = ?").use {
                it.setLong(1, amountFen); it.setString(2, reservationId); it.executeUpdate()
            }
            c.prepareStatement("UPDATE monthly_budgets SET committed_fen = committed_fen + ? WHERE month_key = ?").use {
                it.setLong(1, amountFen); it.setString(2, reservation.month); it.executeUpdate()
            }
            c.prepareStatement("INSERT INTO turn_charges(session_id, turn_id, reservation_id, charged_fen, charged_at_ms) VALUES (?, ?, ?, ?, ?)").use {
                it.setString(1, sessionId); it.setString(2, turnId); it.setString(3, reservationId); it.setLong(4, amountFen); it.setLong(5, now); it.executeUpdate()
            }
            TurnCharge(amountFen, false)
        }
    }

    fun settle(reservationId: String): BudgetSettlement = guarded {
        val now = clock.nowEpochMs()
        database.immediateTransaction { c ->
            val row = c.prepareStatement("SELECT reserved_fen, charged_fen, status FROM budget_reservations WHERE reservation_id = ?").use {
                it.setString(1, reservationId); it.executeQuery().use { r -> if (!r.next()) null else Triple(r.getLong(1), r.getLong(2), r.getString(3)) }
            } ?: throw ReservationNotFoundException()
            if (row.third == "SETTLED") return@immediateTransaction BudgetSettlement(row.second, row.first - row.second)
            if (row.third != "RESERVED") throw IllegalStateException("The reservation cannot be settled")
            c.prepareStatement("UPDATE budget_reservations SET status = 'SETTLED', settled_at_ms = ? WHERE reservation_id = ?").use {
                it.setLong(1, now); it.setString(2, reservationId); it.executeUpdate()
            }
            BudgetSettlement(row.second, row.first - row.second)
        }
    }

    private fun response(c: Connection, month: String, now: Long): BudgetResponse {
        val row = ensureBudgetRow(c, month); val reserved = activeReserved(c, month, now)
        // An unresolved provider call is covered by its active reservation.  Once that
        // reservation closes or expires, the durable liability takes over exactly once.
        val liabilities = outstandingLiabilities(c, month)
        val limit = minOf(row.limitFen, configuredLimitFen); val projected = fixedMonthlyCostFen + row.committedFen + reserved + liabilities
        val warning = when {
            projected >= HARD_LIMIT_FEN -> BudgetWarningLevel.BLOCKED
            projected >= STOP_NEW_SESSION_FEN -> BudgetWarningLevel.CRITICAL
            projected >= DEGRADE_FEN -> BudgetWarningLevel.WARNING
            else -> BudgetWarningLevel.NORMAL
        }
        return BudgetResponse(month = month, limitFen = limit, fixedFen = fixedMonthlyCostFen, committedFen = row.committedFen,
            reservedFen = reserved, projectedFen = projected, availableFen = (limit - projected).coerceAtLeast(0),
            warningLevel = warning, newCloudSessionsAllowed = projected < STOP_NEW_SESSION_FEN && projected < minOf(limit, HARD_LIMIT_FEN))
    }

    private fun ensureBudgetRow(c: Connection, month: String): BudgetRow {
        c.prepareStatement("INSERT OR IGNORE INTO monthly_budgets(month_key, limit_fen, committed_fen) VALUES (?, ?, 0)").use {
            it.setString(1, month); it.setLong(2, configuredLimitFen); it.executeUpdate()
        }
        return c.prepareStatement("SELECT limit_fen, committed_fen FROM monthly_budgets WHERE month_key = ?").use {
            it.setString(1, month); it.executeQuery().use { r -> check(r.next()); BudgetRow(r.getLong(1), r.getLong(2)) }
        }
    }

    private fun activeReserved(c: Connection, month: String, now: Long): Long = c.prepareStatement(
        "SELECT COALESCE(SUM(reserved_fen - charged_fen), 0) FROM budget_reservations WHERE month_key = ? AND status = 'RESERVED' AND expires_at_ms > ?",
    ).use { it.setString(1, month); it.setLong(2, now); it.executeQuery().use { r -> r.next(); r.getLong(1) } }

    private fun outstandingLiabilities(c: Connection, month: String): Long = c.prepareStatement(
        """SELECT COALESCE(SUM(l.fixed_fen), 0) FROM provider_cost_liabilities l
           WHERE l.month_key = ? AND l.state IN ('IN_FLIGHT', 'RESPONDED', 'UNCERTAIN')
             AND NOT EXISTS (SELECT 1 FROM turn_charges t WHERE t.session_id=l.session_id AND t.turn_id=l.request_id)
             AND NOT EXISTS (SELECT 1 FROM budget_reservations r WHERE r.session_id=l.session_id AND r.month_key=l.month_key AND r.status='RESERVED' AND r.expires_at_ms > ?)""",
    ).use { it.setString(1, month); it.setLong(2, clock.nowEpochMs()); it.executeQuery().use { r -> r.next(); r.getLong(1) } }

    private fun findReservationForSession(c: Connection, sessionId: String): BudgetReservation? = c.prepareStatement(
        "SELECT reservation_id, reserved_fen, expires_at_ms FROM budget_reservations WHERE session_id = ?",
    ).use {
        it.setString(1, sessionId)
        it.executeQuery().use { r ->
            if (!r.next()) null else BudgetReservation(r.getString(1), sessionId, r.getLong(2), r.getLong(3))
        }
    }

    private fun hasReservationOnShanghaiDate(c: Connection, now: Long): Boolean {
        val date = Instant.ofEpochMilli(now).atZone(BILLING_ZONE).toLocalDate()
        val start = date.atStartOfDay(BILLING_ZONE).toInstant().toEpochMilli()
        val end = date.plusDays(1).atStartOfDay(BILLING_ZONE).toInstant().toEpochMilli()
        return c.prepareStatement(
            "SELECT EXISTS(SELECT 1 FROM budget_reservations WHERE created_at_ms >= ? AND created_at_ms < ?)",
        ).use {
            it.setLong(1, start); it.setLong(2, end)
            it.executeQuery().use { r -> r.next(); r.getInt(1) != 0 }
        }
    }

    private fun releaseExpired(c: Connection, month: String, now: Long) {
        c.prepareStatement("UPDATE budget_reservations SET status = 'EXPIRED', settled_at_ms = ? WHERE month_key = ? AND status = 'RESERVED' AND expires_at_ms <= ?").use {
            it.setLong(1, now); it.setString(2, month); it.setLong(3, now); it.executeUpdate()
        }
    }

    private fun monthKey(epochMs: Long): String = YearMonth.from(Instant.ofEpochMilli(epochMs).atZone(BILLING_ZONE)).toString()
    private inline fun <T> guarded(block: () -> T): T = try { block() } catch (e: BudgetExceededException) { throw e
    } catch (e: ReservationNotFoundException) { throw e } catch (e: IllegalArgumentException) { throw e
    } catch (e: IllegalStateException) { throw e } catch (t: Throwable) { throw BudgetUnavailableException(t) }
    private data class BudgetRow(val limitFen: Long, val committedFen: Long)
    private data class ReservationRow(val month: String, val reservedFen: Long, val chargedFen: Long, val status: String, val expiresAtMs: Long)
}
