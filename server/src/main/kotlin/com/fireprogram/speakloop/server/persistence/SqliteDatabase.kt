package com.fireprogram.speakloop.server.persistence

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import com.fireprogram.speakloop.server.cli.DatabaseIdentity

enum class SqliteOpenMode { CREATE_OR_MIGRATE, REQUIRE_EXISTING_READ_ONLY, REQUIRE_EXISTING_READ_WRITE }

class SqliteDatabase(
    databasePath: Path,
    requireExistingSchema: Boolean = false,
    openMode: SqliteOpenMode = if (requireExistingSchema) SqliteOpenMode.REQUIRE_EXISTING_READ_WRITE else SqliteOpenMode.CREATE_OR_MIGRATE,
    private val expectedIdentity: DatabaseIdentity? = null,
    /** Test seam: runs after JDBC opened but before configure/any SQL. */
    private val afterDriverOpen: (() -> Unit)? = null,
) {
    private val mode = openMode
    private val jdbcUrl: String = when (openMode) {
        SqliteOpenMode.CREATE_OR_MIGRATE -> "jdbc:sqlite:${databasePath.toAbsolutePath()}"
        SqliteOpenMode.REQUIRE_EXISTING_READ_ONLY -> "jdbc:sqlite:${databasePath.toAbsolutePath().toUri()}?mode=ro"
        SqliteOpenMode.REQUIRE_EXISTING_READ_WRITE -> "jdbc:sqlite:${databasePath.toAbsolutePath().toUri()}?mode=rw"
    }

    init {
        if (mode != SqliteOpenMode.CREATE_OR_MIGRATE) {
            require(databasePath.isAbsolute && Files.isRegularFile(databasePath) && !Files.isSymbolicLink(databasePath)) { "existing regular database required" }
            requireNotNull(expectedIdentity) { "existing database identity required" }
            require(expectedIdentity.realPath == databasePath.toRealPath()) { "database path does not match expected identity" }
        } else databasePath.toAbsolutePath().parent?.let(Files::createDirectories)
        Class.forName("org.sqlite.JDBC")
        if (mode == SqliteOpenMode.CREATE_OR_MIGRATE) migrate() else verifySchema()
    }

    fun isReady(): Boolean = runCatching {
        read { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT 1").use { result -> result.next() && result.getInt(1) == 1 }
            }
        }
    }.getOrDefault(false)

    fun <T> read(block: (Connection) -> T): T = connection().use(block)

    fun <T> immediateTransaction(block: (Connection) -> T): T {
        connection().use { connection ->
            connection.createStatement().use { it.execute("BEGIN IMMEDIATE") }
            return try {
                val value = block(connection)
                connection.createStatement().use { it.execute("COMMIT") }
                value
            } catch (throwable: Throwable) {
                runCatching { connection.createStatement().use { it.execute("ROLLBACK") } }
                throw throwable
            }
        }
    }

    private fun connection(): Connection {
        val connection=DriverManager.getConnection(jdbcUrl)
        try {
            afterDriverOpen?.invoke()
            require(expectedIdentity?.stillMatches() != false) { "database identity changed" }
            configure(connection)
            return connection
        } catch (failure:Throwable) {
            runCatching { connection.close() }
            throw failure
        }
    }

    private fun configure(connection: Connection) {
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA foreign_keys = ON")
            statement.execute("PRAGMA busy_timeout = 5000")
        }
    }

    private fun migrate() {
        connection().use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA journal_mode = WAL")
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS pairing_challenges (
                        pairing_id TEXT PRIMARY KEY,
                        device_id TEXT NOT NULL,
                        display_name TEXT NOT NULL,
                        code_hash TEXT NOT NULL,
                        replace_existing INTEGER NOT NULL DEFAULT 0,
                        expires_at_ms INTEGER NOT NULL,
                        consumed_at_ms INTEGER,
                        closed_reason TEXT
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS auth_tokens (
                        token_hash TEXT PRIMARY KEY,
                        device_id TEXT NOT NULL,
                        created_at_ms INTEGER NOT NULL,
                        expires_at_ms INTEGER NOT NULL,
                        revoked_at_ms INTEGER
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS monthly_budgets (
                        month_key TEXT PRIMARY KEY,
                        limit_fen INTEGER NOT NULL,
                        committed_fen INTEGER NOT NULL DEFAULT 0,
                        CHECK(limit_fen > 0),
                        CHECK(committed_fen >= 0),
                        CHECK(committed_fen <= limit_fen)
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS budget_reservations (
                        reservation_id TEXT PRIMARY KEY,
                        session_id TEXT NOT NULL UNIQUE,
                        month_key TEXT NOT NULL,
                        reserved_fen INTEGER NOT NULL,
                        charged_fen INTEGER NOT NULL DEFAULT 0,
                        status TEXT NOT NULL,
                        created_at_ms INTEGER NOT NULL,
                        expires_at_ms INTEGER NOT NULL,
                        settled_at_ms INTEGER,
                        FOREIGN KEY(month_key) REFERENCES monthly_budgets(month_key),
                        CHECK(reserved_fen > 0),
                        CHECK(charged_fen >= 0),
                        CHECK(charged_fen <= reserved_fen)
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "CREATE INDEX IF NOT EXISTS idx_budget_reservations_active ON budget_reservations(month_key, status, expires_at_ms)",
                )
                // Used by the degraded-budget, one-new-cloud-session-per-Shanghai-day
                // guard.  It is an additive migration and therefore safe for existing DBs.
                statement.execute(
                    "CREATE INDEX IF NOT EXISTS idx_budget_reservations_created_at ON budget_reservations(created_at_ms)",
                )
                statement.execute(
                    """
                    CREATE TABLE IF NOT EXISTS turn_charges (
                        session_id TEXT NOT NULL,
                        turn_id TEXT NOT NULL,
                        reservation_id TEXT NOT NULL,
                        charged_fen INTEGER NOT NULL,
                        charged_at_ms INTEGER NOT NULL,
                        PRIMARY KEY(session_id, turn_id),
                        FOREIGN KEY(reservation_id) REFERENCES budget_reservations(reservation_id),
                        CHECK(charged_fen >= 0)
                    )
                    """.trimIndent(),
                )
                // Existing Milestone-1 databases predate replace_existing.
                runCatching { statement.execute("ALTER TABLE pairing_challenges ADD COLUMN replace_existing INTEGER NOT NULL DEFAULT 0") }
                runCatching { statement.execute("ALTER TABLE pairing_challenges ADD COLUMN closed_reason TEXT") }
                statement.execute(
                    """CREATE TABLE IF NOT EXISTS provider_dispatches (
                        session_id TEXT NOT NULL,
                        turn_id TEXT NOT NULL,
                        turn_kind TEXT,
                        card_id TEXT,
                        attempt_number INTEGER,
                        state TEXT NOT NULL,
                        lease_until_ms INTEGER NOT NULL,
                        updated_at_ms INTEGER NOT NULL,
                        PRIMARY KEY(session_id, turn_id),
                        CHECK(state IN ('CLAIMED', 'RESPONDED', 'CHARGED', 'FAILED_RETRYABLE'))
                    )""",
                )
                // Additive, content-free migration for databases created before retry cards.
                runCatching { statement.execute("ALTER TABLE provider_dispatches ADD COLUMN turn_kind TEXT") }
                runCatching { statement.execute("ALTER TABLE provider_dispatches ADD COLUMN card_id TEXT") }
                runCatching { statement.execute("ALTER TABLE provider_dispatches ADD COLUMN attempt_number INTEGER") }
                statement.execute("CREATE INDEX IF NOT EXISTS idx_provider_dispatches_card ON provider_dispatches(session_id, card_id, turn_kind)")
                // A content-free liability is written before a billable provider call.  It
                // survives a websocket/session close so a response followed by a local
                // ledger failure can never make projected spend look smaller than reality.
                statement.execute("""CREATE TABLE IF NOT EXISTS provider_cost_liabilities (
                    session_id TEXT NOT NULL,
                    request_id TEXT NOT NULL,
                    provider_id TEXT NOT NULL,
                    operation TEXT NOT NULL,
                    fixed_fen INTEGER NOT NULL,
                    month_key TEXT NOT NULL,
                    state TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    PRIMARY KEY(session_id, request_id, provider_id, operation),
                    CHECK(fixed_fen > 0),
                    CHECK(state IN ('IN_FLIGHT', 'RESPONDED', 'SETTLED', 'RELEASED', 'UNCERTAIN'))
                )""")
                statement.execute("CREATE INDEX IF NOT EXISTS idx_provider_cost_liabilities_month ON provider_cost_liabilities(month_key, state)")
                // A client request can have only one billable outbound identity.  This is
                // deliberately a unique migration (rather than silently choosing one)
                // so a legacy database containing ambiguous liabilities fails closed.
                statement.execute("CREATE UNIQUE INDEX IF NOT EXISTS uq_provider_cost_liability_request ON provider_cost_liabilities(session_id, request_id)")
                statement.execute("""CREATE TABLE IF NOT EXISTS provider_liability_reconciliations (
                    session_id TEXT NOT NULL,
                    request_id TEXT NOT NULL,
                    action TEXT NOT NULL,
                    approval_id TEXT NOT NULL,
                    reconciled_at_ms INTEGER NOT NULL,
                    PRIMARY KEY(session_id, request_id),
                    CHECK(action IN ('CONFIRMED_BILLED', 'CONFIRMED_NOT_BILLED'))
                )""")
            }
        }
    }

    private fun verifySchema() {
        connection().use { c ->
            c.createStatement().use { s ->
                s.executeQuery("PRAGMA quick_check").use { r -> check(r.next() && r.getString(1) == "ok") { "sqlite quick_check failed" } }
                s.executeQuery("PRAGMA foreign_key_check").use { r -> check(!r.next()) { "sqlite foreign_key_check failed" } }
            }
            val tables = c.createStatement().use { s -> s.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { r -> generateSequence { if (r.next()) r.getString(1) else null }.toSet() } }
            val required = mapOf(
                "monthly_budgets" to setOf("month_key","limit_fen","committed_fen"),
                "budget_reservations" to setOf("reservation_id","session_id","month_key","reserved_fen","charged_fen","status","expires_at_ms"),
                "turn_charges" to setOf("session_id","turn_id","reservation_id","charged_fen"),
                "provider_cost_liabilities" to setOf("session_id","request_id","provider_id","operation","fixed_fen","month_key","state","updated_at_ms"),
                "provider_liability_reconciliations" to setOf("session_id","request_id","action","approval_id","reconciled_at_ms"),
            )
            check(required.keys.all(tables::contains)) { "required schema missing" }
            required.forEach { (table, columns) ->
                val actual = c.createStatement().use { s -> s.executeQuery("PRAGMA table_info($table)").use { r -> generateSequence { if (r.next()) r.getString("name") else null }.toSet() } }
                check(actual.containsAll(columns)) { "required schema columns missing" }
            }
            val index="uq_provider_cost_liability_request"
            val unique = c.createStatement().use { s -> s.executeQuery("PRAGMA index_list(provider_cost_liabilities)").use { r -> generateSequence { if(r.next()) Pair(r.getString("name"),r.getInt("unique")) else null }.any { it.first==index && it.second==1 } } }
            check(unique) { "required unique index missing or non-unique" }
            val columns=c.createStatement().use { s -> s.executeQuery("PRAGMA index_info($index)").use { r -> generateSequence { if(r.next()) r.getString("name") else null }.toList() } }
            check(columns==listOf("session_id","request_id")) { "required unique index columns invalid" }
        }
    }
}
