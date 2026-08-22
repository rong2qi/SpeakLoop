package com.fireprogram.speakloop.server.session

import com.fireprogram.speakloop.contract.v1.AudioTurnKind
import com.fireprogram.speakloop.contract.v1.ScriptedRetryPolicy
import com.fireprogram.speakloop.server.budget.BudgetService
import com.fireprogram.speakloop.server.persistence.SqliteDatabase
import com.fireprogram.speakloop.server.provider.ProviderOperation
import com.fireprogram.speakloop.server.util.EpochClock
import java.sql.Connection
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

sealed interface ProviderDispatchClaim {
    data object Owner : ProviderDispatchClaim
    data object InFlight : ProviderDispatchClaim
    data object ResultUnavailable : ProviderDispatchClaim
    data class Rejected(val code: String, val policy: ScriptedRetryPolicy) : ProviderDispatchClaim
}
enum class LiabilityReconciliationAction { CONFIRMED_BILLED, CONFIRMED_NOT_BILLED }
enum class LiabilityReconciliationOutcome { APPLIED, ALREADY_APPLIED, REFUSED_ACTIVE_RESERVATION, REFUSED_NOT_ELIGIBLE, REFUSED_CONFLICT }

/** Durable, content-free provider fence and per-card scripted retry allocator. */
class ProviderDispatchLedger(private val database: SqliteDatabase, private val clock: EpochClock, private val budget: BudgetService? = null, private val leaseMs: Long = 30_000) {
    /**
     * Must run immediately before the outbound boundary.  The key intentionally contains
     * no PCM, reference, transcript, URL, credentials, or provider payload.
     */
    fun beginLiability(sessionId: String, requestId: String, providerId: String, operation: ProviderOperation, fixedFen: Long): Boolean {
        if (fixedFen <= 0) return false
        val now = clock.nowEpochMs()
        return database.immediateTransaction { c ->
            val month = monthKey(now)
            val reservation = c.prepareStatement("SELECT month_key, reserved_fen, charged_fen, status, expires_at_ms FROM budget_reservations WHERE session_id = ?").use { s ->
                s.setString(1, sessionId); s.executeQuery().use { r -> if (!r.next()) null else Reservation(r.getString(1), r.getLong(2), r.getLong(3), r.getString(4), r.getLong(5)) }
            } ?: return@immediateTransaction false
            if (reservation.month != month || reservation.status != "RESERVED" || reservation.expiresAtMs <= now) return@immediateTransaction false
            // This is the authorization boundary: one IMMEDIATE transaction observes both
            // reservation headroom and all prior unresolved outbound liabilities.
            val outstanding = c.prepareStatement("SELECT COALESCE(SUM(l.fixed_fen),0) FROM provider_cost_liabilities l WHERE l.session_id=? AND l.state IN ('IN_FLIGHT','RESPONDED','UNCERTAIN') AND NOT EXISTS (SELECT 1 FROM turn_charges t WHERE t.session_id=l.session_id AND t.turn_id=l.request_id)").use { s -> s.setString(1, sessionId); s.executeQuery().use { r -> r.next(); r.getLong(1) } }
            // A turn has one immutable outbound identity.  Permitting a retry to change
            // provider, operation, or fixed price would create two possible billable
            // calls for the same client request and make the durable fence ambiguous.
            val identity = c.prepareStatement("SELECT provider_id, operation, fixed_fen FROM provider_cost_liabilities WHERE session_id=? AND request_id=? LIMIT 1").use { s ->
                s.setString(1, sessionId); s.setString(2, requestId)
                s.executeQuery().use { r -> if (!r.next()) null else LiabilityIdentity(r.getString(1), r.getString(2), r.getLong(3)) }
            }
            if (identity != null && (identity.providerId != providerId || identity.operation != operation.name || identity.fixedFen != fixedFen)) return@immediateTransaction false
            val existing = c.prepareStatement("SELECT fixed_fen, month_key, state FROM provider_cost_liabilities WHERE session_id=? AND request_id=? AND provider_id=? AND operation=?").use { s ->
                s.setString(1,sessionId);s.setString(2,requestId);s.setString(3,providerId);s.setString(4,operation.name);s.executeQuery().use { r -> if(!r.next()) null else Existing(r.getLong(1),r.getString(2),r.getString(3)) }
            }
            if (existing != null) {
                // Any unresolved outbound state is a permanent same-request fence.
                // Only an explicit pre-dispatch RELEASED record may be re-opened;
                // finance reconciliation writes its own durable decision and never
                // authorizes replay of that original request.
                if (existing.fixedFen != fixedFen || existing.month != month || existing.state != "RELEASED") return@immediateTransaction false
                val reconciled = c.prepareStatement("SELECT EXISTS(SELECT 1 FROM provider_liability_reconciliations WHERE session_id=? AND request_id=?)").use { s ->
                    s.setString(1, sessionId); s.setString(2, requestId)
                    s.executeQuery().use { r -> r.next(); r.getInt(1) != 0 }
                }
                if (reconciled || reservation.chargedFen + outstanding + fixedFen > reservation.reservedFen) return@immediateTransaction false
                return@immediateTransaction c.prepareStatement("UPDATE provider_cost_liabilities SET state='IN_FLIGHT',updated_at_ms=? WHERE session_id=? AND request_id=? AND provider_id=? AND operation=?").use { s -> s.setLong(1,now);s.setString(2,sessionId);s.setString(3,requestId);s.setString(4,providerId);s.setString(5,operation.name);s.executeUpdate()==1 }
            }
            if (reservation.chargedFen + outstanding + fixedFen > reservation.reservedFen) return@immediateTransaction false
            val inserted = c.prepareStatement("INSERT OR IGNORE INTO provider_cost_liabilities(session_id, request_id, provider_id, operation, fixed_fen, month_key, state, created_at_ms, updated_at_ms) VALUES (?, ?, ?, ?, ?, ?, 'IN_FLIGHT', ?, ?)").use { s ->
                s.setString(1, sessionId); s.setString(2, requestId); s.setString(3, providerId); s.setString(4, operation.name); s.setLong(5, fixedFen); s.setString(6, month); s.setLong(7, now); s.setLong(8, now); s.executeUpdate()
            }
            inserted == 1
        }
    }
    fun markLiabilityResponded(sessionId: String, requestId: String, providerId: String, operation: ProviderOperation) = liabilityState(sessionId, requestId, providerId, operation, "RESPONDED")
    fun settleLiability(sessionId: String, requestId: String, providerId: String, operation: ProviderOperation) = liabilityState(sessionId, requestId, providerId, operation, "SETTLED")
    /** Provider raised before a response, so its fixed price is known not to be owed. */
    fun releaseLiability(sessionId: String, requestId: String, providerId: String, operation: ProviderOperation) = liabilityState(sessionId, requestId, providerId, operation, "RELEASED")
    fun markLiabilityUncertain(sessionId: String, requestId: String, providerId: String, operation: ProviderOperation) = liabilityState(sessionId, requestId, providerId, operation, "UNCERTAIN")
    /** Internal-only finance reconciliation; no HTTP/CLI route exposes this operation. */
    fun reconcile(sessionId: String, requestId: String, approvalId: String, action: LiabilityReconciliationAction): Boolean =
        reconcileOutcome(sessionId, requestId, approvalId, action) in setOf(LiabilityReconciliationOutcome.APPLIED, LiabilityReconciliationOutcome.ALREADY_APPLIED)
    fun reconcileOutcome(sessionId: String, requestId: String, approvalId: String, action: LiabilityReconciliationAction): LiabilityReconciliationOutcome {
        require(approvalId.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{7,127}"))) { "Invalid reconciliation approval id" }
        val now = clock.nowEpochMs()
        return database.immediateTransaction { c ->
            // Validate the entire immutable identity before *any* expiry/update write.
            // This protects manually repaired/corrupt databases from being mutated by a
            // refused finance request.
            val rows=c.prepareStatement("SELECT provider_id,operation,fixed_fen,month_key,state FROM provider_cost_liabilities WHERE session_id=? AND request_id=?").use { s ->
                s.setString(1,sessionId);s.setString(2,requestId);s.executeQuery().use { r -> buildList { while(r.next()) add(ReconcileRow(r.getString(1),r.getString(2),r.getLong(3),r.getString(4),r.getString(5))) } }
            }
            if(rows.size!=1)return@immediateTransaction LiabilityReconciliationOutcome.REFUSED_NOT_ELIGIBLE
            val liability=rows.single()
            val prior = c.prepareStatement("SELECT action, approval_id FROM provider_liability_reconciliations WHERE session_id=? AND request_id=?").use { s -> s.setString(1,sessionId);s.setString(2,requestId);s.executeQuery().use { r -> if(!r.next()) null else Pair(r.getString(1),r.getString(2)) } }
            if (prior != null) return@immediateTransaction if (prior.first == action.name && prior.second == approvalId) LiabilityReconciliationOutcome.ALREADY_APPLIED else LiabilityReconciliationOutcome.REFUSED_CONFLICT
            val validProvider=liability.provider.matches(Regex("[A-Za-z0-9._-]{1,128}"))
            val validOperation=runCatching { ProviderOperation.valueOf(liability.operation) }.isSuccess
            val validMonth=runCatching { val month=YearMonth.parse(liability.month); month.toString()==liability.month }.getOrDefault(false)
            if(!validProvider || !validOperation || liability.fixedFen !in 1..20_000 || !validMonth || liability.state !in setOf("IN_FLIGHT","RESPONDED","UNCERTAIN")) return@immediateTransaction LiabilityReconciliationOutcome.REFUSED_NOT_ELIGIBLE
            // Reconcile and expiry share one BEGIN IMMEDIATE boundary, after identity
            // validation, preventing an expired reservation from racing a valid decision.
            c.prepareStatement("UPDATE budget_reservations SET status='EXPIRED', settled_at_ms=? WHERE session_id=? AND status='RESERVED' AND expires_at_ms<=?").use { s -> s.setLong(1,now);s.setString(2,sessionId);s.setLong(3,now);s.executeUpdate() }
            // Reconciliation resolves only an unresolved outbound bill.  A normal
            // charged/settled turn is never eligible for a later NOT_BILLED rewrite.
            if (liability.state !in setOf("IN_FLIGHT", "RESPONDED", "UNCERTAIN")) return@immediateTransaction LiabilityReconciliationOutcome.REFUSED_NOT_ELIGIBLE
            val alreadyCharged = c.prepareStatement("SELECT EXISTS(SELECT 1 FROM turn_charges WHERE session_id=? AND turn_id=?)").use { s ->s.setString(1,sessionId);s.setString(2,requestId);s.executeQuery().use{r->r.next();r.getInt(1)!=0} }
            if (alreadyCharged) return@immediateTransaction LiabilityReconciliationOutcome.REFUSED_NOT_ELIGIBLE
            val active = c.prepareStatement("SELECT EXISTS(SELECT 1 FROM budget_reservations WHERE session_id=? AND status='RESERVED' AND expires_at_ms>?)").use { s -> s.setString(1,sessionId);s.setLong(2,now);s.executeQuery().use { r -> r.next();r.getInt(1)!=0 } }
            if (active) return@immediateTransaction LiabilityReconciliationOutcome.REFUSED_ACTIVE_RESERVATION
            if (action == LiabilityReconciliationAction.CONFIRMED_BILLED) {
                c.prepareStatement("INSERT OR IGNORE INTO monthly_budgets(month_key,limit_fen,committed_fen) VALUES (?,20000,0)").use { s ->s.setString(1,liability.month);s.executeUpdate() }
                c.prepareStatement("UPDATE monthly_budgets SET committed_fen=committed_fen+? WHERE month_key=?").use { s ->s.setLong(1,liability.fixedFen);s.setString(2,liability.month);s.executeUpdate() }
                c.prepareStatement("UPDATE provider_cost_liabilities SET state='SETTLED',updated_at_ms=? WHERE session_id=? AND request_id=?").use{s->s.setLong(1,now);s.setString(2,sessionId);s.setString(3,requestId);check(s.executeUpdate()==1)}
            } else c.prepareStatement("UPDATE provider_cost_liabilities SET state='RELEASED',updated_at_ms=? WHERE session_id=? AND request_id=?").use{s->s.setLong(1,now);s.setString(2,sessionId);s.setString(3,requestId);check(s.executeUpdate()==1)}
            c.prepareStatement("INSERT INTO provider_liability_reconciliations(session_id,request_id,action,approval_id,reconciled_at_ms) VALUES (?,?,?,?,?)").use{s->s.setString(1,sessionId);s.setString(2,requestId);s.setString(3,action.name);s.setString(4,approvalId);s.setLong(5,now);s.executeUpdate()}
            LiabilityReconciliationOutcome.APPLIED
        }
    }
    private fun liabilityState(sessionId: String, requestId: String, providerId: String, operation: ProviderOperation, state: String) = database.immediateTransaction { c ->
        c.prepareStatement("UPDATE provider_cost_liabilities SET state = ?, updated_at_ms = ? WHERE session_id = ? AND request_id = ? AND provider_id = ? AND operation = ?").use { s ->
            s.setString(1, state); s.setLong(2, clock.nowEpochMs()); s.setString(3, sessionId); s.setString(4, requestId); s.setString(5, providerId); s.setString(6, operation.name); check(s.executeUpdate() == 1)
        }
    }
    fun claim(sessionId: String, turnId: String, kind: AudioTurnKind? = null, cardId: String? = null): ProviderDispatchClaim {
        val now = clock.nowEpochMs()
        return database.immediateTransaction { c ->
            if (kind == AudioTurnKind.SCRIPTED) claimScripted(c, sessionId, turnId, requireNotNull(cardId), now)
            else claimOrdinary(c, sessionId, turnId, kind, now)
        }
    }

    fun policyForChargedCard(sessionId: String, cardId: String): ScriptedRetryPolicy? = database.immediateTransaction { c ->
        val source = row(c, sessionId, cardId) ?: return@immediateTransaction null
        if (source.state != "CHARGED" || source.kind != AudioTurnKind.CONVERSATION.name) null else policy(c, sessionId, cardId, null, clock.nowEpochMs())
    }
    /** A policy is returned even for an unknown card so clients can always fail closed without guessing quota. */
    fun policyForCard(sessionId: String, cardId: String, attemptId: String? = null): ScriptedRetryPolicy = database.immediateTransaction { c ->
        policy(c, sessionId, cardId, attemptId?.let { row(c, sessionId, it)?.attemptNumber }, clock.nowEpochMs())
    }

    private fun claimOrdinary(c: Connection, sessionId: String, turnId: String, kind: AudioTurnKind?, now: Long): ProviderDispatchClaim {
        val row = row(c, sessionId, turnId)
        if (row != null && row.kind == AudioTurnKind.SCRIPTED.name && kind != AudioTurnKind.SCRIPTED) {
            return ProviderDispatchClaim.Rejected("SCRIPTED_ATTEMPT_CONFLICT", policy(c, sessionId, requireNotNull(row.cardId), row.attemptNumber, now))
        }
        return when {
            row == null -> { insertClaim(c, sessionId, turnId, kind, null, null, now); ProviderDispatchClaim.Owner }
            row.state == "FAILED_RETRYABLE" || (row.state == "CLAIMED" && row.leaseUntilMs <= now) -> { reclaim(c, sessionId, turnId, now); ProviderDispatchClaim.Owner }
            row.state == "CLAIMED" -> ProviderDispatchClaim.InFlight
            else -> ProviderDispatchClaim.ResultUnavailable
        }
    }

    private fun claimScripted(c: Connection, sessionId: String, attemptId: String, cardId: String, now: Long): ProviderDispatchClaim {
        val existing = row(c, sessionId, attemptId)
        if (existing != null) {
            if (existing.kind != AudioTurnKind.SCRIPTED.name || existing.cardId != cardId) return ProviderDispatchClaim.Rejected("SCRIPTED_ATTEMPT_CONFLICT", policy(c, sessionId, cardId, null, now))
            val p = policy(c, sessionId, cardId, existing.attemptNumber, now)
            return when {
                existing.state == "FAILED_RETRYABLE" || (existing.state == "CLAIMED" && existing.leaseUntilMs <= now) -> { reclaim(c, sessionId, attemptId, now); ProviderDispatchClaim.Owner }
                existing.state == "CLAIMED" -> ProviderDispatchClaim.Rejected("SCRIPTED_ATTEMPT_IN_FLIGHT", p)
                else -> ProviderDispatchClaim.ResultUnavailable
            }
        }
        val source = row(c, sessionId, cardId)
        if (source == null || source.kind != AudioTurnKind.CONVERSATION.name || source.state != "CHARGED") return ProviderDispatchClaim.Rejected("SCRIPTED_CARD_INVALID", policy(c, sessionId, cardId, null, now))
        val before = policy(c, sessionId, cardId, null, now)
        if (!before.canRetry) return ProviderDispatchClaim.Rejected("SCRIPTED_ATTEMPT_LIMIT", before)
        insertClaim(c, sessionId, attemptId, AudioTurnKind.SCRIPTED, cardId, before.used + 1, now)
        return ProviderDispatchClaim.Owner
    }

    private fun policy(c: Connection, sessionId: String, cardId: String, attemptNumber: Int?, now: Long): ScriptedRetryPolicy {
        val budgetState = requireNotNull(budget) { "Scripted retry quota requires BudgetService" }.scriptedRetryBudget(c, now)
        val used = c.prepareStatement("SELECT COUNT(*) FROM provider_dispatches WHERE session_id = ? AND card_id = ? AND turn_kind = 'SCRIPTED'").use { s -> s.setString(1, sessionId); s.setString(2, cardId); s.executeQuery().use { r -> r.next(); r.getInt(1) } }
        val remaining = (budgetState.limit - used).coerceAtLeast(0)
        return ScriptedRetryPolicy(cardId, budgetState.mode, budgetState.limit, used, remaining, attemptNumber, budgetState.limit > 0 && remaining > 0)
    }

    fun markResponded(sessionId: String, turnId: String) = updateState(sessionId, turnId, "RESPONDED")
    fun markCharged(sessionId: String, turnId: String) = updateState(sessionId, turnId, "CHARGED")
    fun markRetryableFailure(sessionId: String, turnId: String) = updateState(sessionId, turnId, "FAILED_RETRYABLE")

    private fun row(c: Connection, sessionId: String, turnId: String): Row? = c.prepareStatement("SELECT state, lease_until_ms, turn_kind, card_id, attempt_number FROM provider_dispatches WHERE session_id = ? AND turn_id = ?").use { s -> s.setString(1, sessionId); s.setString(2, turnId); s.executeQuery().use { r -> if (!r.next()) null else Row(r.getString(1), r.getLong(2), r.getString(3), r.getString(4), r.getObject(5)?.let { r.getInt(5) }) } }
    private fun insertClaim(c: Connection, sessionId: String, turnId: String, kind: AudioTurnKind?, cardId: String?, attempt: Int?, now: Long) { c.prepareStatement("INSERT INTO provider_dispatches(session_id, turn_id, turn_kind, card_id, attempt_number, state, lease_until_ms, updated_at_ms) VALUES (?, ?, ?, ?, ?, 'CLAIMED', ?, ?)").use { s -> s.setString(1, sessionId); s.setString(2, turnId); s.setString(3, kind?.name); s.setString(4, cardId); if (attempt == null) s.setNull(5, java.sql.Types.INTEGER) else s.setInt(5, attempt); s.setLong(6, now + leaseMs); s.setLong(7, now); s.executeUpdate() } }
    private fun reclaim(c: Connection, sessionId: String, turnId: String, now: Long) { c.prepareStatement("UPDATE provider_dispatches SET state = 'CLAIMED', lease_until_ms = ?, updated_at_ms = ? WHERE session_id = ? AND turn_id = ?").use { s -> s.setLong(1, now + leaseMs); s.setLong(2, now); s.setString(3, sessionId); s.setString(4, turnId); s.executeUpdate() } }
    private fun updateState(sessionId: String, turnId: String, state: String) { database.immediateTransaction { c -> c.prepareStatement("UPDATE provider_dispatches SET state = ?, lease_until_ms = 0, updated_at_ms = ? WHERE session_id = ? AND turn_id = ?").use { s -> s.setString(1, state); s.setLong(2, clock.nowEpochMs()); s.setString(3, sessionId); s.setString(4, turnId); check(s.executeUpdate() == 1) } } }
    private data class Row(val state: String, val leaseUntilMs: Long, val kind: String?, val cardId: String?, val attemptNumber: Int?)
    private data class Reservation(val month:String,val reservedFen:Long,val chargedFen:Long,val status:String,val expiresAtMs:Long)
    private data class Existing(val fixedFen:Long,val month:String,val state:String)
    private data class LiabilityIdentity(val providerId:String,val operation:String,val fixedFen:Long)
    private data class ReconcileRow(val provider:String,val operation:String,val fixedFen:Long,val month:String,val state:String)
    private fun monthKey(now: Long): String = YearMonth.from(Instant.ofEpochMilli(now).atZone(ZoneId.of("Asia/Shanghai"))).toString()
}
