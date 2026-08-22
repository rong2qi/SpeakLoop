package com.fireprogram.speakloop.server

import com.fireprogram.speakloop.server.config.AppConfig
import com.fireprogram.speakloop.server.cli.DbProcessLock
import com.fireprogram.speakloop.server.cli.DatabaseIdentity
import com.fireprogram.speakloop.server.cli.LiabilityCli
import com.fireprogram.speakloop.server.cli.DatabaseBootstrapLock
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import java.nio.file.Files
import java.nio.file.Path

fun main(args: Array<String>) {
    if (args.firstOrNull() == "liability") {
        val exit = LiabilityCli.run(args)
        if (exit != 0) kotlin.system.exitProcess(exit)
        return
    }
    val config = AppConfig.fromEnvironment()
    if (args.firstOrNull() == "pairing-window") {
        val dependencies = createDependencies(config)
        val window = dependencies.auth.openPairingWindow(replaceExisting = args.drop(1).singleOrNull() == "--replace")
        println("SpeakLoop pairing code: ${window.pairingCode} (expires ${window.expiresAtEpochMs})")
        return
    }
    require(args.isEmpty()) { "Usage: server [pairing-window [--replace]]" }
    withServerDatabaseLock(
        target = config.databasePath.toAbsolutePath().normalize(),
        initialize = { createDependencies(config) },
        serve = { dependencies -> startServer(config, dependencies) },
    )
}

/**
 * Serializes the path-to-file-identity handoff. Every normal server start takes
 * the bootstrap lock, including starts that already see the database file.
 */
internal fun <T : Any> withServerDatabaseLock(
    target: Path,
    initialize: () -> T,
    serve: (T) -> Unit,
) {
    require(!Files.isSymbolicLink(target)) { "database symlink is not allowed" }
    DatabaseBootstrapLock(target, createParent = true).use {
        val existed = Files.isRegularFile(target)
        val initialized = if (existed) null else initialize()
        val identity = DatabaseIdentity.of(target)
        DbProcessLock(identity).use {
            require(identity.stillMatches()) { "database identity changed while acquiring lock" }
            // Existing databases are opened/migrated only after the identity lock.
            serve(initialized ?: initialize())
        }
    }
}


private fun startServer(config:AppConfig, dependencies:AppDependencies=createDependencies(config)) {
    embeddedServer(
        factory = CIO,
        host = config.host,
        port = config.port,
    ) {
        speakLoopModule(dependencies)
    }.start(wait = true)
}
