package com.fireprogram.speakloop.server

import com.fireprogram.speakloop.contract.v1.ApiError
import com.fireprogram.speakloop.server.auth.InvalidPairingException
import com.fireprogram.speakloop.server.auth.PairingWindowUnavailableException
import com.fireprogram.speakloop.server.budget.BudgetExceededException
import com.fireprogram.speakloop.server.budget.BudgetUnavailableException
import com.fireprogram.speakloop.server.provider.ProviderUnavailableException
import com.fireprogram.speakloop.server.routes.apiRoutes
import com.fireprogram.speakloop.server.session.SessionNotFoundException
import com.fireprogram.speakloop.server.session.SessionOwnershipException
import com.fireprogram.speakloop.server.session.SessionReservationExhaustedException
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpHeaders
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.request.path
import io.ktor.server.request.httpMethod
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.UserIdPrincipal
import io.ktor.server.auth.bearer
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.seconds

val ContractJson: Json = Json {
    classDiscriminator = "type"
    encodeDefaults = true
    explicitNulls = false
    ignoreUnknownKeys = true
}

fun Application.speakLoopModule(dependencies: AppDependencies) {
    install(CallLogging) {
        // Deliberately log only method, path and status: no headers, query, body,
        // transcript, audio or bearer credential enters the structured log.
        format { call -> "${call.request.httpMethod.value} ${call.request.path()} ${call.response.status()}" }
    }
    install(ContentNegotiation) { json(ContractJson) }
    install(WebSockets) {
        pingPeriodMillis = 15_000
        timeoutMillis = 45_000
        maxFrameSize = 65_536L
        masking = false
    }
    install(Authentication) {
        bearer("device-bearer") {
            authenticate { credential ->
                dependencies.auth.authenticate(credential.token)?.let { UserIdPrincipal(it.deviceId) }
            }
        }
    }
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ApiError(code = "INVALID_REQUEST", message = cause.message ?: "Invalid request"))
        }
        exception<InvalidPairingException> { call, cause ->
            call.respond(HttpStatusCode.Unauthorized, ApiError(code = "PAIRING_REJECTED", message = cause.message ?: "Pairing rejected"))
        }
        exception<PairingWindowUnavailableException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, ApiError(code = "PAIRING_UNAVAILABLE", message = cause.message ?: "Pairing unavailable"))
        }
        exception<BudgetExceededException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, ApiError(code = "BUDGET_EXHAUSTED", message = cause.message ?: "Budget exhausted"))
        }
        exception<BudgetUnavailableException> { call, cause ->
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ApiError(code = "BUDGET_UNAVAILABLE", message = cause.message ?: "Budget unavailable", retryable = true),
            )
        }
        exception<ProviderUnavailableException> { call, cause ->
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                ApiError(code = "PROVIDER_UNAVAILABLE", message = cause.message ?: "Provider unavailable", retryable = false),
            )
        }
        exception<SessionNotFoundException> { call, cause ->
            call.respond(HttpStatusCode.NotFound, ApiError(code = "SESSION_NOT_FOUND", message = cause.message ?: "Session not found"))
        }
        exception<SessionOwnershipException> { call, cause ->
            call.respond(HttpStatusCode.Forbidden, ApiError(code = "SESSION_FORBIDDEN", message = cause.message ?: "Session forbidden"))
        }
        exception<SessionReservationExhaustedException> { call, cause ->
            call.respond(HttpStatusCode.Conflict, ApiError(code = "SESSION_RESERVATION_EXHAUSTED", message = cause.message ?: "Reservation exhausted"))
        }
        exception<Throwable> { call, cause ->
            call.application.environment.log.error("Unhandled request failure", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ApiError(code = "INTERNAL_ERROR", message = "Internal server error", retryable = false),
            )
        }
    }

    routing { apiRoutes(dependencies) }
}
